package com.vincenthzr.locationspoofer.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class OpenCellIdClient {
    /**
     * OkHttp 4.12 默认已有 10s connect/read 超时（B28-F5 复核口径），这里显式固定并补充：
     * callTimeout 30s（整次调用上限）与请求级取消——cancel 只能作用于显式配置的 client（B28-F1/B28-F5）。
     */
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    private companion object {
        // OpenCellID 接口的错误码：1 找不到基站；2 / 4 Key 不存在或格式不对；7 今日次数已用完
        const val ERROR_NO_CELLS = 1
        val INVALID_KEY_CODES = setOf(2, 4)
        const val ERROR_RATE_LIMITED = 7
    }

    /** enqueue + suspendCancellableCoroutine：协程取消时 cancel 底层 Call */
    private suspend fun Call.awaitResponse(): okhttp3.Response? = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : okhttp3.Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                if (cont.isActive) cont.resume(response)
            }
        })
    }

    /** token 走 HttpUrl.Builder.addQueryParameter：URL 编码由 OkHttp 处理（B28-F6） */
    private fun inAreaUrl(token: String, bbox: String, limit: Int? = null): String {
        val builder = HttpUrl.Builder()
            .scheme("https")
            .host("opencellid.org")
            .addPathSegment("cell")
            .addPathSegment("getInArea")
            .addQueryParameter("key", token.trim())
            .addQueryParameter("BBOX", bbox)
            .addQueryParameter("format", "json")
        limit?.let { builder.addQueryParameter("limit", it.toString()) }
        return builder.build().toString()
    }

    /**
     * 检测 Token：查海上一个没有基站的小区域，Key 有效时回空列表，无效时回 401。BBOX 四个 0 会被当成错误请求（400）
     * 429/5xx 与网络异常区分开（B28-F2）：服务器可达但限流/出错时不再与"连不上服务器"混为一谈。
     */
    suspend fun validateToken(token: String): TokenCheck = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext TokenCheck.BAD_FORMAT
        try {
            val url = inAreaUrl(token, "0.0,0.0,0.001,0.001")
            val response = client.newCall(Request.Builder().url(url).build()).awaitResponse()
                ?: return@withContext TokenCheck.NETWORK_ERROR
            response.use { r ->
                when {
                    r.code == 401 || r.code == 403 -> TokenCheck.INVALID
                    r.code == 429 -> TokenCheck.RATE_LIMITED
                    r.code >= 500 -> TokenCheck.SERVER_ERROR
                    !r.isSuccessful -> TokenCheck.NETWORK_ERROR
                    else -> {
                        val json = JSONObject(r.body?.string().orEmpty())
                        when {
                            !json.has("error") -> TokenCheck.VALID
                            json.optInt("code") == ERROR_NO_CELLS || json.optInt("code") == ERROR_RATE_LIMITED -> TokenCheck.VALID
                            json.optInt("code") in INVALID_KEY_CODES -> TokenCheck.INVALID
                            else -> TokenCheck.NETWORK_ERROR
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // 结构化取消必须放行，否则协程取消被吞成 NETWORK_ERROR（B28-F1）
            throw e
        } catch (e: Exception) {
            TokenCheck.NETWORK_ERROR
        }
    }

    /** 查询 (lat, lng)（WGS-84）附近的基站，由近到远扩大范围，查到为止；查不到就是查不到，不编造数据 */
    suspend fun fetchCellData(lat: Double, lng: Double, token: String): OnlineLookup =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) return@withContext OnlineLookup.Unauthorized
            // 有限性闸门：NaN/Infinity 直接 NoData，不生成倒置 BBOX（B28-F1）
            if (!lat.isFinite() || !lng.isFinite()) return@withContext OnlineLookup.NoData
            // 越界输入不拒绝：纬度 clamp 到 [-90,90]、经度 wrap 到 [-180,180) 后再生成搜索框（B28-F1）
            val safeLat = lat.coerceIn(-90.0, 90.0)
            val safeLng = normalizeLongitude(lng)
            var lastFailure: OnlineLookup? = null
            try {
                for (box in buildSearchBoxes(safeLat, safeLng)) {
                    val bbox = "${box.latMin},${box.lonMin},${box.latMax},${box.lonMax}"
                    val url = inAreaUrl(token, bbox, limit = 20)
                    val response = client.newCall(Request.Builder().url(url).build()).awaitResponse()
                        ?: return@withContext OnlineLookup.Failed(OnlineLookup.FailReason.NETWORK)
                    val result = response.use { r ->
                        when {
                            r.code == 401 || r.code == 403 -> return@use OnlineLookup.Unauthorized
                            r.code == 429 -> return@use OnlineLookup.Failed(OnlineLookup.FailReason.RATE_LIMITED)
                            !r.isSuccessful -> return@use OnlineLookup.Failed(OnlineLookup.FailReason.SERVER_ERROR, r.code)
                        }
                        val json = JSONObject(r.body?.string().orEmpty())
                        if (json.has("error")) {
                            return@use when (json.optInt("code")) {
                                ERROR_NO_CELLS -> OnlineLookup.NoData
                                in INVALID_KEY_CODES -> OnlineLookup.Unauthorized
                                ERROR_RATE_LIMITED -> OnlineLookup.Failed(OnlineLookup.FailReason.RATE_LIMITED)
                                else -> OnlineLookup.Failed(OnlineLookup.FailReason.SERVER_ERROR)
                            }
                        }
                        val cells = normalizeOpenCellIdCells(json.optJSONArray("cells") ?: JSONArray())
                        if (cells.length() == 0) OnlineLookup.NoData else OnlineLookup.Found(cells.toString(), cells.length())
                    }
                    when (result) {
                        is OnlineLookup.Found, OnlineLookup.Unauthorized -> return@withContext result
                        is OnlineLookup.Failed -> {
                            // 次数用完再试更大范围也没用
                            if (result.reason == OnlineLookup.FailReason.RATE_LIMITED) return@withContext result
                            lastFailure = result
                        }
                        OnlineLookup.NoData -> Unit
                    }
                }
                lastFailure ?: OnlineLookup.NoData
            } catch (e: CancellationException) {
                // 结构化取消必须放行，否则协程取消被吞成 Failed(NETWORK)（B28-F1）
                throw e
            } catch (e: Exception) {
                OnlineLookup.Failed(OnlineLookup.FailReason.NETWORK)
            }
        }

    internal data class BBox(
        val latMin: Double,
        val lonMin: Double,
        val latMax: Double,
        val lonMax: Double
    )

    internal fun buildSearchBoxes(lat: Double, lng: Double): List<BBox> {
        val initialHalfSpan = 0.005
        val gridHalfSpan = 0.008
        val gridStep = gridHalfSpan * 2
        val boxes = mutableListOf<BBox>()
        bbox(lat, lng, initialHalfSpan)?.let(boxes::add)

        for (ring in 0..2) {
            for (x in -ring..ring) {
                for (y in -ring..ring) {
                    if (ring > 0 && kotlin.math.abs(x) != ring && kotlin.math.abs(y) != ring) continue
                    val centerLat = lat + y * gridStep
                    val centerLng = lng + x * gridStep
                    val box = bbox(centerLat, centerLng, gridHalfSpan) ?: continue
                    if (boxes.none { it == box }) boxes.add(box)
                }
            }
        }

        return boxes
    }

    /**
     * 规格化 BBOX：lat 侧 clamp 到 [-90,90]、lng 侧先归一化到 [-180,180) 再 clamp。
     * 环框越出极点或跨经线时，钳制会产生倒置（latMin>latMax / lonMin>lonMax）或塌缩成零面积的框——
     * 返回 null 丢弃该框，而不是送出无效 BBOX 让服务端 400、经 lastFailure 误报 SERVER_ERROR
     * 并浪费每日配额（B28-F1）。
     */
    private fun bbox(lat: Double, lng: Double, halfSpan: Double): BBox? {
        val latMin = (lat - halfSpan).coerceIn(-90.0, 90.0)
        val latMax = (lat + halfSpan).coerceIn(-90.0, 90.0)
        val lngMin = (normalizeLongitude(lng - halfSpan)).coerceIn(-180.0, 180.0)
        val lngMax = (normalizeLongitude(lng + halfSpan)).coerceIn(-180.0, 180.0)
        if (latMin >= latMax || lngMin >= lngMax) return null
        return BBox(latMin, lngMin, latMax, lngMax)
    }

    /** 经度归一化到 [-180, 180)：-185 -> 175，190 -> -170，180 -> -180 */
    internal fun normalizeLongitude(lng: Double): Double {
        var v = (lng + 180.0) % 360.0
        if (v < 0) v += 360.0
        return v - 180.0
    }

    private fun normalizeOpenCellIdCells(cells: JSONArray): JSONArray {
        val normalized = JSONArray()
        for (i in 0 until cells.length()) {
            val source = cells.optJSONObject(i) ?: continue
            val type =
                normalizeRadioType(source.optString("radio", source.optString("type", "LTE")))
            val mcc = positiveInt(source, "mcc", default = 460)
            val mnc = positiveInt(source, "mnc", "net", default = 0)
            val area = positiveInt(source, "tac", "lac", "area", default = 0)
            val cellId = positiveInt(source, "ci", "cid", "cellid", "cell", default = 0)
            if (area <= 0 || cellId <= 0) {
                continue
            }

            val dbm = signalDbm(source, i)
            val pci = positiveInt(source, "pci", default = (cellId % 504).coerceIn(0, 503))
            normalized.put(JSONObject().apply {
                put("type", type)
                put("radio", source.optString("radio", type))
                put("mcc", mcc)
                put("mnc", mnc)
                put("tac", area)
                put("lac", area)
                put("ci", cellId)
                put("cid", cellId)
                put("cellid", cellId)
                put("pci", pci)
                put("dbm", dbm)
                put("isRegistered", i == 0)
                if (source.has("lat")) put("lat", source.optDouble("lat"))
                if (source.has("lon")) put("lon", source.optDouble("lon"))
                if (source.has("range")) put("range", source.optInt("range"))
                if (source.has("samples")) put("samples", source.optInt("samples"))
            })
        }
        return normalized
    }

    private fun normalizeRadioType(radio: String): String {
        return when (radio.uppercase(Locale.US)) {
            "GSM" -> "GSM"
            "UMTS", "WCDMA" -> "WCDMA"
            "NR", "NR5G", "5G" -> "NR"
            "CDMA" -> "CDMA"
            else -> "LTE"
        }
    }

    private fun positiveInt(source: JSONObject, vararg keys: String, default: Int): Int {
        for (key in keys) {
            if (!source.has(key) || source.isNull(key)) continue
            val value = source.optInt(key, Int.MIN_VALUE)
            if (value > 0) return value
            val parsed = source.optString(key).toIntOrNull()
            if (parsed != null && parsed > 0) return parsed
        }
        return default
    }

    private fun signalDbm(source: JSONObject, index: Int): Int {
        val direct = source.optInt("dbm", Int.MIN_VALUE)
        if (direct in -140..-40) return direct

        val average = source.optInt("averageSignalStrength", Int.MIN_VALUE)
        if (average in -140..-40) return average

        val signal = source.optInt("signal", Int.MIN_VALUE)
        if (signal in -140..-40) return signal

        return (-70 - index * 3).coerceAtLeast(-110)
    }
}
