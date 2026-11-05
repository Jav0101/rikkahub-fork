package me.rerere.rikkahub.data.ai

import java.time.LocalDate
import kotlin.math.roundToInt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.android.Logging
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import okhttp3.Request

private const val TAG = "ProactiveWeather"

/** 两条天气之间至少隔这么久：晚上也能收到，但一天里的次数靠 [WEATHER_DAILY_CAP] 兜住 */
internal const val WEATHER_MIN_INTERVAL_MINUTES = 360L

/** 每天最多附带几次天气 */
internal const val WEATHER_DAILY_CAP = 3

/** 单次请求的超时：主动消息是后台触发的，宁可这次不带，也不要卡住整条链路 */
private const val WEATHER_TIMEOUT_SECONDS = 3L

/** 同一个地点的天气缓存：一个小时内多次触发不必反复握手（新建连接光 TLS 就要一秒多） */
private const val WEATHER_CACHE_MINUTES = 30L

/**
 * 天气地点。
 *
 * 只认两种：内置城市表里的 key，或者「纬度,经度」。后者给表里没有的地方用。
 * 坐标**不参与提示词**：给模型的只有天气文字，地名和坐标都留在本机。
 */
data class WeatherPlace(val lat: Double, val lon: Double)

internal data class WeatherCity(val key: String, val name: String, val lat: Double, val lon: Double)

/**
 * 内置城市表。不调地理编码接口：那个接口实测要四秒，而这里只需要一个坐标，
 * 常用的几十个城市直接写死更稳，也省一次可能失败的网络请求。
 * 不在表里的地方走「手动输入纬度,经度」。
 */
internal val WEATHER_CITIES: List<WeatherCity> = listOf(
    WeatherCity("beijing", "北京", 39.90, 116.41),
    WeatherCity("shanghai", "上海", 31.23, 121.47),
    WeatherCity("guangzhou", "广州", 23.13, 113.26),
    WeatherCity("shenzhen", "深圳", 22.54, 114.06),
    WeatherCity("hangzhou", "杭州", 30.27, 120.15),
    WeatherCity("nanjing", "南京", 32.06, 118.80),
    WeatherCity("suzhou", "苏州", 31.30, 120.58),
    WeatherCity("chengdu", "成都", 30.57, 104.07),
    WeatherCity("chongqing", "重庆", 29.56, 106.55),
    WeatherCity("wuhan", "武汉", 30.59, 114.31),
    WeatherCity("xian", "西安", 34.34, 108.94),
    WeatherCity("tianjin", "天津", 39.13, 117.20),
    WeatherCity("changsha", "长沙", 28.23, 112.94),
    WeatherCity("zhengzhou", "郑州", 34.75, 113.63),
    WeatherCity("qingdao", "青岛", 36.07, 120.38),
    WeatherCity("jinan", "济南", 36.65, 117.12),
    WeatherCity("shenyang", "沈阳", 41.81, 123.43),
    WeatherCity("dalian", "大连", 38.91, 121.61),
    WeatherCity("harbin", "哈尔滨", 45.80, 126.53),
    WeatherCity("changchun", "长春", 43.82, 125.32),
    WeatherCity("kunming", "昆明", 24.88, 102.83),
    WeatherCity("guiyang", "贵阳", 26.65, 106.63),
    WeatherCity("nanning", "南宁", 22.82, 108.32),
    WeatherCity("fuzhou", "福州", 26.07, 119.30),
    WeatherCity("xiamen", "厦门", 24.48, 118.09),
    WeatherCity("hefei", "合肥", 31.82, 117.23),
    WeatherCity("nanchang", "南昌", 28.68, 115.86),
    WeatherCity("taiyuan", "太原", 37.87, 112.55),
    WeatherCity("shijiazhuang", "石家庄", 38.04, 114.51),
    WeatherCity("lanzhou", "兰州", 36.06, 103.83),
    WeatherCity("urumqi", "乌鲁木齐", 43.82, 87.62),
    WeatherCity("lhasa", "拉萨", 29.65, 91.14),
    WeatherCity("hohhot", "呼和浩特", 40.84, 111.75),
    WeatherCity("haikou", "海口", 20.04, 110.32),
    WeatherCity("sanya", "三亚", 18.25, 109.51),
)

/** 地点设置里存的值转成坐标；空串、认不出来的 key 都返回 null（当作没设） */
internal fun parseWeatherPlace(raw: String): WeatherPlace? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    WEATHER_CITIES.firstOrNull { it.key == value }?.let { return WeatherPlace(it.lat, it.lon) }
    val parts = value.split(',')
    if (parts.size != 2) return null
    val lat = parts[0].trim().toDoubleOrNull() ?: return null
    val lon = parts[1].trim().toDoubleOrNull() ?: return null
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    return WeatherPlace(lat, lon)
}

/** 地点在界面上怎么显示：城市名，或原样的坐标 */
internal fun weatherPlaceLabel(raw: String): String? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    WEATHER_CITIES.firstOrNull { it.key == value }?.let { return it.name }
    return value.takeIf { parseWeatherPlace(it) != null }
}

/**
 * 频率闸门：距上次够久了、当天还没用满。
 *
 * 跨天不需要额外状态：记着上次附带是哪天，日期一变次数就归零。
 */
internal fun weatherGateAllows(
    lastAt: Long,
    lastDay: String,
    count: Int,
    nowMillis: Long,
    today: LocalDate,
): Boolean {
    if (lastAt > 0 && nowMillis - lastAt < WEATHER_MIN_INTERVAL_MINUTES * 60_000L) return false
    return if (lastDay == today.toString()) count < WEATHER_DAILY_CAP else true
}

/** 附带成功后要写回的三个值：时间、当天、次数 */
internal data class WeatherGateState(val lastAt: Long, val day: String, val count: Int)

internal fun weatherGateAfterSend(lastDay: String, count: Int, nowMillis: Long, today: LocalDate): WeatherGateState {
    val day = today.toString()
    val used = if (lastDay == day) count + 1 else 1
    return WeatherGateState(lastAt = nowMillis, day = day, count = used)
}

/**
 * 取一次天气，返回给模型看的那段文字；拿不到就返回 null。
 *
 * Open-Meteo：免密钥、全球覆盖。实测大陆可直连，但新建连接光 TLS 就要一秒多，
 * 所以做了 30 分钟缓存 + 3 秒超时。任何一步失败都只返回 null——天气是锦上添花，
 * 不该因为拿不到就不说话。
 *
 * 返回的文字里**只有天气**：没有地名、没有坐标，也不含能反推出地点的细节。
 */
class ProactiveWeatherProvider(private val client: OkHttpClient) {
    private data class Cached(val at: Long, val text: String)

    private val cache = ConcurrentHashMap<String, Cached>()

    suspend fun load(place: WeatherPlace): String? {
        val key = "${place.lat},${place.lon}"
        val now = System.currentTimeMillis()
        cache[key]?.let { if (now - it.at < WEATHER_CACHE_MINUTES * 60_000L) return it.text }
        val text = runCatching { fetch(place) }.onFailure {
            Logging.log(TAG, "weather fetch failed: $it")
        }.getOrNull() ?: return null
        cache[key] = Cached(now, text)
        return text
    }

    private suspend fun fetch(place: WeatherPlace): String? = withContext(Dispatchers.IO) {
        val url = buildString {
            append("https://api.open-meteo.com/v1/forecast?latitude=")
            append(place.lat)
            append("&longitude=")
            append(place.lon)
            append("&current=temperature_2m,weather_code")
            append("&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max")
            append("&timezone=auto&forecast_days=2")
        }
        val request = Request.Builder().url(url).build()
        val call = client.newCall(request)
        call.timeout().timeout(WEATHER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            val body = response.body?.string() ?: return@withContext null
            composeWeatherText(JsonInstant.parseToJsonElement(body).jsonObject)
        }
    }
}

/**
 * 把接口返回拼成一句话。缺哪个字段就少说哪个，不猜。
 *
 * 例：`现在 19℃，多云；今天 12~21℃，降水概率 60%；明天 10~18℃，阴。`
 */
internal fun composeWeatherText(root: JsonObject): String? {
    val current = root["current"] as? JsonObject
    val daily = root["daily"] as? JsonObject
    val temp = current?.get("temperature_2m")?.jsonPrimitive?.doubleOrNullValue()
    val code = current?.get("weather_code")?.jsonPrimitive?.intOrNull
    if (temp == null && daily == null) return null

    val parts = mutableListOf<String>()
    if (temp != null) {
        val desc = code?.let { weatherCodeText(it) }
        parts += if (desc == null) "现在 ${temp.roundCelsius()}℃" else "现在 ${temp.roundCelsius()}℃，$desc"
    }
    daily?.let { d ->
        val maxs = d["temperature_2m_max"]?.jsonArrayOrNull()
        val mins = d["temperature_2m_min"]?.jsonArrayOrNull()
        val codes = d["weather_code"]?.jsonArrayOrNull()
        val pops = d["precipitation_probability_max"]?.jsonArrayOrNull()

        fun dayText(index: Int, prefix: String): String? {
            val max = maxs?.getOrNull(index)?.jsonPrimitive?.doubleOrNullValue()
            val min = mins?.getOrNull(index)?.jsonPrimitive?.doubleOrNullValue()
            if (max == null || min == null) return null
            val desc = codes?.getOrNull(index)?.jsonPrimitive?.intOrNull?.let { weatherCodeText(it) }
            val pop = pops?.getOrNull(index)?.jsonPrimitive?.intOrNull
            return buildString {
                append(prefix)
                append(" ${min.roundCelsius()}~${max.roundCelsius()}℃")
                if (desc != null) append("，$desc")
                // 降水概率只在有点意思的时候说，晴天报「0%」是噪音
                if (pop != null && pop >= 30) append("，降水概率 $pop%")
            }
        }
        dayText(0, "今天")?.let { parts += it }
        dayText(1, "明天")?.let { parts += it }
    }
    if (parts.isEmpty()) return null
    return parts.joinToString("；") + "。"
}

private fun Double.roundCelsius(): Int = roundToInt()

private fun kotlinx.serialization.json.JsonPrimitive.doubleOrNullValue(): Double? = content.toDoubleOrNull()

private fun kotlinx.serialization.json.JsonElement.jsonArrayOrNull() =
    runCatching { jsonArray }.getOrNull()

/**
 * WMO 天气代码转中文。只覆盖日常会遇到的那些，其余归到「多云」——
 * 说错一点比说「未知天气」强。
 */
internal fun weatherCodeText(code: Int): String? = when (code) {
    0 -> "晴"
    1 -> "晴间多云"
    2 -> "多云"
    3 -> "阴"
    45, 48 -> "有雾"
    51, 53, 55 -> "毛毛雨"
    56, 57 -> "冻毛毛雨"
    61 -> "小雨"
    63 -> "中雨"
    65 -> "大雨"
    66, 67 -> "冻雨"
    71 -> "小雪"
    73 -> "中雪"
    75 -> "大雪"
    77 -> "米雪"
    80 -> "阵雨"
    81 -> "较强阵雨"
    82 -> "强阵雨"
    85 -> "阵雪"
    86 -> "强阵雪"
    95 -> "雷阵雨"
    96, 99 -> "雷阵雨伴冰雹"
    else -> null
}
