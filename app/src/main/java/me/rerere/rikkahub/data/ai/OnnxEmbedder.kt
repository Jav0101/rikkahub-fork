package me.rerere.rikkahub.data.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.OrtSession.SessionOptions
import ai.onnxruntime.TensorInfo
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.LongBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * 端内 bge-small-zh-v1.5 (int8) 嵌入器。
 *
 * - 模型与词表首次使用时从 hf-mirror（主）/ hf.co（备）下载到 filesDir，sha256 校验；
 * - ORT CPU 推理，2 线程，批内动态 padding，CLS 池化 + L2 归一化，输出 512 维单位向量；
 * - 所有推理在单线程 dispatcher 上串行执行；查询向量带 LRU 缓存。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnnxEmbedder(context: Context) {
    sealed interface State {
        data object Idle : State

        data class Downloading(val progress: Float) : State

        data object Ready : State

        data class Failed(val message: String) : State
    }

    private val appContext = context.applicationContext
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val embedDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val prepareMutex = Mutex()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var tokenizer: WordPieceTokenizer? = null

    private val queryCache = object : LinkedHashMap<String, FloatArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>): Boolean =
            size > QUERY_CACHE_SIZE
    }

    val isReady: Boolean
        get() = session != null && tokenizer != null

    fun modelDir(): File = File(File(appContext.filesDir, "embedding"), MODEL_ID)

    /** 幂等：文件缺失/损坏则重新下载，然后加载会话。返回是否就绪。 */
    suspend fun prepare(): Boolean = prepareMutex.withLock {
        if (isReady) return true
        val dir = modelDir()
        val modelFile = File(dir, MODEL_FILE)
        val vocabFile = File(dir, VOCAB_FILE)
        try {
            if (!verify(modelFile, MODEL_SHA256)) download(modelFile, MODEL_SOURCES, MODEL_SHA256)
            if (!verify(vocabFile, VOCAB_SHA256)) download(vocabFile, VOCAB_SOURCES, VOCAB_SHA256)
            withContext(embedDispatcher) { loadSession(modelFile, vocabFile) }
            _state.value = State.Ready
            true
        } catch (e: Exception) {
            _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
            false
        }
    }

    private fun loadSession(modelFile: File, vocabFile: File) {
        val options = SessionOptions().apply {
            setIntraOpNumThreads(ORT_THREADS)
            runCatching { setInterOpNumThreads(1) }
        }
        session?.close()
        session = env.createSession(modelFile.absolutePath, options)
        tokenizer = WordPieceTokenizer.fromFile(vocabFile)
    }

    private suspend fun download(target: File, sources: List<String>, expectedSha256: String) {
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            var lastError: Exception? = null
            for (url in sources) {
                try {
                    _state.value = State.Downloading(0f)
                    tmp.outputStream().use { out ->
                        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} $url")
                            val body = resp.body ?: throw IllegalStateException("empty body $url")
                            val total = body.contentLength()
                            var read = 0L
                            val buf = ByteArray(64 * 1024)
                            body.byteStream().use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    read += n
                                    if (total > 0) _state.value = State.Downloading(read.toFloat() / total)
                                }
                            }
                        }
                    }
                    val got = sha256Hex(tmp)
                    if (!got.equals(expectedSha256, ignoreCase = true)) {
                        throw IllegalStateException("sha256 mismatch: $got")
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) throw IllegalStateException("rename failed: ${target.name}")
                    return@withContext
                } catch (e: Exception) {
                    lastError = e
                    tmp.delete()
                }
            }
            throw IllegalStateException("模型下载失败: ${lastError?.message}", lastError)
        }
    }

    /** 查询向量（带 LRU 缓存）；未就绪返回 null，调用方回退词法检索。 */
    suspend fun embedQuery(text: String): FloatArray? = withContext(embedDispatcher) {
        if (!isReady) return@withContext null
        val key = text.take(MAX_QUERY_CHARS)
        synchronized(queryCache) { queryCache[key] }?.let { return@withContext it }
        val vec = runOrNull(listOf(key))?.firstOrNull() ?: return@withContext null
        synchronized(queryCache) { queryCache[key] = vec }
        vec
    }

    /** 批量嵌入（32 条/批）；未就绪或失败返回 null。 */
    suspend fun embedBatch(texts: List<String>): List<FloatArray>? = withContext(embedDispatcher) {
        if (!isReady) return@withContext null
        val out = ArrayList<FloatArray>(texts.size)
        var i = 0
        while (i < texts.size) {
            val chunk = texts.subList(i, minOf(i + BATCH_SIZE, texts.size))
            val vecs = runOrNull(chunk) ?: return@withContext null
            out.addAll(vecs)
            i += BATCH_SIZE
        }
        out
    }

    /** 单批推理；任何异常吞掉返回 null（调用方回退词法）。 */
    private fun runOrNull(texts: List<String>): List<FloatArray>? {
        val sess = session ?: return null
        val tok = tokenizer ?: return null
        return try {
            val encoded = texts.map { tok.encode(it, MAX_SEQ_LEN) }
            val width = encoded.maxOf { it.first.size }
            val n = encoded.size
            val flat = LongArray(n * width)
            val mask = LongArray(n * width)
            for (r in 0 until n) {
                val (ids, m) = encoded[r]
                for (c in ids.indices) flat[r * width + c] = ids[c].toLong()
                for (c in m.indices) mask[r * width + c] = m[c].toLong()
            }
            val shape = longArrayOf(n.toLong(), width.toLong())
            val idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(flat), shape)
            val maskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape)
            val feed = HashMap<String, OnnxTensor>()
            try {
                for (name in sess.inputNames) {
                    when {
                        name.contains("input_ids") -> feed[name] = idsTensor
                        name.contains("attention_mask") -> feed[name] = maskTensor
                        name.contains("token_type") ->
                            feed[name] = OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n * width)), shape)

                        else -> throw IllegalArgumentException("unexpected model input: $name")
                    }
                }
                sess.run(feed).use { result ->
                    // 优先取 rank-3 的 last_hidden_state；没有再取第一个输出
                    var tensor: OnnxTensor? = null
                    for (v in result) {
                        val t = v as? OnnxTensor ?: continue
                        val info = t.info as? TensorInfo ?: continue
                        if (info.shape.size == 3) {
                            tensor = t
                            break
                        }
                    }
                    val target = tensor ?: (result[0] as OnnxTensor)
                    val buf = target.floatBuffer
                    val out = ArrayList<FloatArray>(n)
                    for (r in 0 until n) {
                        val vec = FloatArray(EMBED_DIM)
                        buf.position(r * width * EMBED_DIM)
                        buf.get(vec)
                        l2Normalize(vec)
                        out.add(vec)
                    }
                    out
                }
            } finally {
                feed.values.forEach { it.close() }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun l2Normalize(vec: FloatArray) {
        var sum = 0.0
        for (v in vec) sum += v * v
        val norm = sqrt(sum)
        if (norm > 0f) {
            val inv = (1.0 / norm).toFloat()
            for (i in vec.indices) vec[i] *= inv
        }
    }

    private fun verify(file: File, sha256: String): Boolean = file.isFile && file.length() > 0 &&
        runCatching { sha256Hex(file).equals(sha256, ignoreCase = true) }.getOrDefault(false)

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val EMBED_DIM = 512
        internal const val TAG = "OnnxEmbedder"
        private const val MODEL_ID = "bge-small-zh-v1.5"
        private const val MODEL_FILE = "model_quantized.onnx"
        private const val VOCAB_FILE = "vocab.txt"
        private const val MAX_SEQ_LEN = 256
        private const val MAX_QUERY_CHARS = 2000
        private const val BATCH_SIZE = 32
        private const val ORT_THREADS = 2
        private const val QUERY_CACHE_SIZE = 4
        private const val MODEL_SHA256 = "15b717c382bcb518ba457b93ea6850ede7f4f1cd8937454aa06972366cd19bcc"
        private const val VOCAB_SHA256 = "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c"
        private val MODEL_SOURCES = listOf(
            "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model_quantized.onnx",
            "https://huggingface.co/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model_quantized.onnx",
        )
        private val VOCAB_SOURCES = listOf(
            "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/vocab.txt",
            "https://huggingface.co/Xenova/bge-small-zh-v1.5/resolve/main/vocab.txt",
        )
    }
}
