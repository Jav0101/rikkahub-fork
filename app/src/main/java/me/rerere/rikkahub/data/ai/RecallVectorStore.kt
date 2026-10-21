package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64

/**
 * 检索端的向量能力接口：cosines 返回值与候选文本列表对齐，
 * NaN 表示该条目还没有向量（放行，不参与余弦底闸）。
 */
interface RecallVector {
    suspend fun cosines(memoryId: String, query: String, texts: List<String>): DoubleArray?
}

/**
 * /recall.md 的向量侧车索引，存 filesDir/recall_vec/<memoryId>.json：
 * `{v, backend, dim, items: {sha256(条目文本): base64(float32[512])}}`。
 * 向量已 L2 归一化，余弦 = 点积。键是条目文本的哈希，条目文本变了自然对不上，
 * 新文本由 sync 增量补嵌，旧文本随裁剪清理——索引无需迁移逻辑。
 */
class RecallVectorStore(
    context: Context,
    private val memoryRepository: MemoryRepository,
    private val embedder: OnnxEmbedder,
    private val appScope: CoroutineScope,
) : RecallVector {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    @Serializable
    private data class IndexFile(
        val v: Int = 1,
        val backend: String = BACKEND,
        val dim: Int = OnnxEmbedder.EMBED_DIM,
        val items: Map<String, String> = emptyMap(),
    )

    // 内存缓存：不可变 snapshot，写入时整体替换，读侧无锁
    private val caches = HashMap<String, Map<String, FloatArray>>()

    private fun indexFile(memoryId: String): File {
        val safe = memoryId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(File(appContext.filesDir, DIR_NAME), "$safe.json")
    }

    private fun fp(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(text.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun load(memoryId: String): Map<String, FloatArray> {
        synchronized(caches) { caches[memoryId]?.let { return it } }
        val file = indexFile(memoryId)
        val items = if (file.isFile) {
            try {
                val parsed = json.decodeFromString(IndexFile.serializer(), file.readText())
                parsed.items.mapNotNull { (key, b64) ->
                    decodeVec(b64)?.let { key to it }
                }.toMap()
            } catch (e: Exception) {
                Log.w(TAG, "parse recall vector index failed: ${file.name}", e)
                emptyMap()
            }
        } else {
            emptyMap()
        }
        synchronized(caches) { caches[memoryId] = items }
        return items
    }

    private fun decodeVec(b64: String): FloatArray? = try {
        val bytes = Base64.getDecoder().decode(b64)
        if (bytes.size % 4 != 0 || bytes.isEmpty()) null
        else {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(buf.remaining()) { buf.get() }
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun encodeVec(vec: FloatArray): String {
        val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vec) buf.putFloat(v)
        return Base64.getEncoder().encodeToString(buf.array())
    }

    override suspend fun cosines(memoryId: String, query: String, texts: List<String>): DoubleArray? =
        withContext(Dispatchers.IO) {
            if (!embedder.isReady) {
                // 开关在但嵌入器没就绪（刚重启/设置从备份恢复）：后台补准备（幂等），本轮先走词法
                appScope.launch { embedder.prepare() }
                return@withContext null
            }
            val qv = embedder.embedQuery(query) ?: return@withContext null
            val index = load(memoryId)
            if (index.isEmpty()) return@withContext DoubleArray(texts.size) { Double.NaN }
            DoubleArray(texts.size) { i ->
                val vec = index[fp(texts[i])]
                if (vec == null || vec.size != qv.size) {
                    Double.NaN
                } else {
                    var dot = 0.0
                    for (j in qv.indices) dot += qv[j] * vec[j]
                    dot
                }
            }
        }

    /** 把条目文本集合同步进向量索引：缺的补嵌，多余的裁掉，原子落盘。失败不影响调用方。 */
    suspend fun sync(memoryId: String, entries: List<RecallEntry>) {
        if (entries.isEmpty()) return
        if (!embedder.isReady) return
        mutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val index = load(memoryId).toMutableMap()
                    val currentFps = HashSet<String>(entries.size * 2)
                    val missing = LinkedHashMap<String, String>() // fp -> text（去重）
                    for (e in entries) {
                        val key = fp(e.text)
                        currentFps.add(key)
                        if (!index.containsKey(key)) missing[key] = e.text
                    }
                    if (missing.isNotEmpty()) {
                        val vecs = embedder.embedBatch(missing.values.toList())
                        if (vecs == null) {
                            Log.w(TAG, "sync recall vectors: embed failed")
                            return@withContext
                        }
                        for ((i, key) in missing.keys.withIndex()) index[key] = vecs[i]
                    }
                    // 只保留当前条目集合的向量（条目数上限由 MemoryRecall.trim 保证）
                    val pruned = HashMap<String, FloatArray>(currentFps.size)
                    for (key in currentFps) index[key]?.let { pruned[key] = it }
                    val file = indexFile(memoryId)
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.writeText(
                        json.encodeToString(
                            IndexFile.serializer(),
                            IndexFile(items = pruned.mapValues { encodeVec(it.value) }),
                        )
                    )
                    if (file.exists()) file.delete()
                    if (!tmp.renameTo(file)) {
                        Log.w(TAG, "rename failed: $file")
                        tmp.delete()
                        return@withContext
                    }
                    synchronized(caches) { caches[memoryId] = pruned }
                } catch (e: Exception) {
                    Log.w(TAG, "sync recall vectors failed", e)
                }
            }
        }
    }

    /** 整理器写完 /recall.md 后调用：读取最新条目并增量补嵌。 */
    suspend fun syncAfterConsolidation(memoryId: String) {
        val file = memoryRepository.getFile(memoryId, RECALL_PATH) ?: return
        sync(memoryId, MemoryRecall.parse(file.content))
    }

    companion object {
        const val TAG = "RecallVectorStore"
        const val DIR_NAME = "recall_vec"
        const val BACKEND = "bge-small-zh-v1.5/int8/cls"
    }
}
