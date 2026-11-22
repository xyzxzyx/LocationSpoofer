@file:Suppress(
    "UNUSED_PARAMETER",
    "UNUSED_VARIABLE",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "DEPRECATION",
    "NAME_SHADOWING",
    "FunctionName",
    "PrivatePropertyName",
    "SpellCheckingInspection",
    "RedundantUnitReturnType",
    "RemoveRedundantQualifierName",
    "OPT_IN_USAGE",
    "unused",
    "UnusedImport"
)

package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.xposed.hooks.*
import java.lang.reflect.*
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * NMEA $GPGGA/$GPRMC/$GPGSA/$GPGSV 语句动态拼装与劫持
 */
internal fun LocationHooker.createOnNmeaMessageListenerProxy(
    original: Any,
    classLoader: ClassLoader
): Any {
    val interfaceClass = classLoader.loadClass("android.location.OnNmeaMessageListener")
    val proxy = Proxy.newProxyInstance(
        classLoader,
        arrayOf(interfaceClass),
        object : InvocationHandler {
            override fun invoke(
                proxy: Any,
                method: Method,
                args: Array<out Any>?
            ): Any? {
                if (method.name == "onNmeaMessage" && args != null && args.size >= 1) {
                    val originalMsg = args[0] as? String
                    if (originalMsg != null) {
                        val spoofedMsg = spoofNmeaMessage(originalMsg)
                        if (spoofedMsg == null) return null // 允许丢弃消息
                        val newArgs = arrayOfNulls<Any>(args.size)
                        for (i in args.indices) {
                            newArgs[i] = if (i == 0) spoofedMsg else args[i]
                        }
                        return method.invoke(original, *newArgs)
                    }
                }
                val methodArgs =
                    if (args == null) emptyArray<Any>() else Array(args.size) { i -> args[i] }
                return method.invoke(original, *methodArgs)
            }
        }
    )
    // startNmeaGsvInjector(original, "onNmeaMessage", classLoader)
    return proxy
}

internal fun LocationHooker.createGpsStatusNmeaListenerProxy(
    original: Any,
    classLoader: ClassLoader
): Any {
    val interfaceClass = classLoader.loadClass("android.location.GpsStatus\$NmeaListener")
    val proxy = Proxy.newProxyInstance(
        classLoader,
        arrayOf(interfaceClass),
        object : InvocationHandler {
            override fun invoke(
                proxy: Any,
                method: Method,
                args: Array<out Any>?
            ): Any? {
                if (method.name == "onNmeaReceived" && args != null && args.size >= 2) {
                    val originalMsg = args[1] as? String
                    if (originalMsg != null) {
                        val spoofedMsg = spoofNmeaMessage(originalMsg)
                        if (spoofedMsg == null) return null // 允许丢弃消息
                        val newArgs = arrayOfNulls<Any>(args.size)
                        for (i in args.indices) {
                            newArgs[i] = if (i == 1) spoofedMsg else args[i]
                        }
                        return method.invoke(original, *newArgs)
                    }
                }
                val methodArgs =
                    if (args == null) emptyArray<Any>() else Array(args.size) { i -> args[i] }
                return method.invoke(original, *methodArgs)
            }
        }
    )
    // startNmeaGsvInjector(original, "onNmeaReceived", classLoader)
    return proxy
}

internal fun LocationHooker.spoofNmeaMessage(sentence: String, failClosed: Boolean = false): String? {
    try {
        val config = readConfig() ?: return sentence
        if (!config.optBoolean("active", false)) return sentence

        // 帧来源（B38-X2/B39-F3/B39-F5）：与 Location 通道（BaseLocationHooker.getCurrentSpoofedMotion）
        // 完全同帧——该函数已内含 getAppTargetCoordinate + getJitteredLocation（enable_jitter 缺省
        // true，偏移是绝对时间的确定性函数），不传 packageName，与系统心跳 NMEA（心跳取帧）及
        // 合成兜底 syntheticNmeaFallback 完全同帧；确定性抖动保证同刻同值、不会双重抖动。
        // 此前这里用裸 RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config)) +
        // 无抖 getAppTargetCoordinate 取帧：enable_jitter=true 时 App 解析 NMEA 与
        // Location.getLatitude 同秒相差可达米级，且系统心跳已抖报文经本代理二次改写会剥掉抖动。
        // null 条件与上方 readConfig/active 早检相同——failClosed 返回 null 由系统派发链走
        // 既有清空/合成兜底，failOpen 原样放行。bearing/speed 取自 rawMotion 不含抖动
        // （getCurrentSpoofedMotion 内部），RMC 速度/航向字段继续沿用。
        val motion = getCurrentSpoofedMotion("WGS-84") ?: return if (failClosed) null else sentence
        val targetLat = motion.lat
        val targetLng = motion.lng

        // 按 CRLF/LF 拆句逐句改写再拼接（B47-X2）：多句缓冲（$GPGGA,...\r\n$GPRMC,...）不再
        // 原样带出真实报文——此前整串 split('*') 只改第一句，后面的真实句子被原样放行。
        // 拆句/拼接/丢弃策略收敛在纯函数 NmeaSentenceSpoof.rewriteBuffer（JVM 可测）
        return NmeaSentenceSpoof.rewriteBuffer(sentence, { one ->
            rewriteSingleNmeaSentence(one, config, targetLat, targetLng, motion, failClosed)
        }, failClosed)
    } catch (e: Exception) {
        XposedBridge.log(e)
        return if (failClosed) null else sentence
    }
}

/** 单句 NMEA 改写（Hook 层包装）：可解析并改写时返回改写结果；不可改写时 failClosed 返回 null、
 *  否则原样返回。纯字符串逻辑收敛在 [NmeaSentenceSpoof.rewriteSingle]（JVM 可测），
 *  这里只注入 Xposed 日志与 GGA 海拔的会话时间基（effectiveSessionNow，与海拔字段同一时间基）。 */
private fun LocationHooker.rewriteSingleNmeaSentence(
    sentence: String,
    config: org.json.JSONObject,
    targetLat: Double,
    targetLng: Double,
    motion: com.vincenthzr.locationspoofer.utils.SpoofedMotion,
    failClosed: Boolean
): String? = NmeaSentenceSpoof.rewriteSingle(
    sentence,
    config,
    targetLat,
    targetLng,
    motion,
    failClosed,
    altitudeProvider = { RouteEngine.realisticAltitude(config, effectiveSessionNow(config)) },
    log = { XposedBridge.log(it) }
)

/**
 * NMEA 拆句/单句改写/坐标字段格式化/校验和的纯 Kotlin 核心（无 Android、无 Xposed 依赖），
 * 由 NmeaSentenceSpoofTest 直接覆盖（B47-X2 测试缺口）。Hook 层 spoofNmeaMessage /
 * rewriteSingleNmeaSentence / convertToNmeaLatitude / convertToNmeaLongitude /
 * calculateNmeaChecksum 全部委托到这里——测试对象与运行对象是同一份逻辑。
 */
internal object NmeaSentenceSpoof {

    /** 分钟段统一 %08.5f（8 字符）：进位分支与正常分支复用同一格式。此前进位分支硬编码
     *  "00.00000000"（11 字符分钟段），进位句比正常句宽 3 字符，固定宽度解析端错位（B39-F6 残留） */
    private const val MINUTES_FORMAT = "%08.5f"
    private const val MINUTES_CARRY = "60.00000"

    /** 按 CRLF / 裸 LF 拆句并过滤空行 */
    fun splitSentences(raw: String): List<String> =
        raw.split("\r\n", "\n").filter { it.isNotBlank() }

    /**
     * 多句缓冲逐句改写再拼接（B47-X2）：多句缓冲不再原样带出真实报文——此前整串
     * split('*') 只改第一句，后面的真实句子被原样放行。
     * 不可改写句（rewriteOne 返回 null）：failClosed 整串丢弃（返回 null，由调用方走
     * 清空/合成兜底）；failOpen 原样跳过该句不输出（调用方在 rewriteOne 里对不可改写句
     * 返回原句实现透传）；全部句不可改写且无输出时返回 null。
     */
    fun rewriteBuffer(
        raw: String,
        rewriteOne: (String) -> String?,
        failClosed: Boolean
    ): String? {
        val rawSentences = splitSentences(raw)
        if (rawSentences.isEmpty()) return raw
        val out = StringBuilder()
        for (one in rawSentences) {
            val rewritten = rewriteOne(one)
            if (rewritten != null) {
                if (out.isNotEmpty()) out.append("\r\n")
                out.append(rewritten)
            } else if (failClosed) {
                return null
            }
        }
        return if (out.isEmpty()) null else out.toString()
    }

    /**
     * 单句 NMEA 改写：可解析并改写时返回改写结果；不可改写时 failClosed 返回 null、
     * 否则原样返回。[altitudeProvider] 供 GGA 海拔字段取值（Hook 层传
     * realisticAltitude(config, effectiveSessionNow(config))，与海拔字段同一时间基）；
     * [log] 供异常上报（Hook 层传 XposedBridge.log）。
     */
    fun rewriteSingle(
        sentence: String,
        config: org.json.JSONObject,
        targetLat: Double,
        targetLng: Double,
        motion: com.vincenthzr.locationspoofer.utils.SpoofedMotion,
        failClosed: Boolean,
        altitudeProvider: () -> Double,
        log: (Throwable) -> Unit = {}
    ): String? {
        try {
            val parts = sentence.split("*")
            val mainPart = parts[0]
            val fields = mainPart.split(",").toMutableList()
            if (fields.isEmpty()) return if (failClosed) null else sentence

            val type = fields[0]
            var modified = false

            if (type.endsWith("RMC") && fields.size >= 7) {
                val (latStr, latDir) = latitudeField(targetLat)
                val (lngStr, lngDir) = longitudeField(targetLng)
                fields[2] = "A" // Status Active / Valid
                fields[3] = latStr
                fields[4] = latDir
                fields[5] = lngStr
                fields[6] = lngDir
                if (fields.size > 7) {
                    val knots = motion.speed * 1.943844f
                    fields[7] = String.format(java.util.Locale.US, "%.2f", knots)
                }
                if (fields.size > 8) {
                    fields[8] = String.format(java.util.Locale.US, "%.1f", motion.bearing)
                }
                modified = true
            } else if (type.endsWith("GGA") && fields.size >= 6) {
                val (latStr, latDir) = latitudeField(targetLat)
                val (lngStr, lngDir) = longitudeField(targetLng)
                fields[2] = latStr
                fields[3] = latDir
                fields[4] = lngStr
                fields[5] = lngDir
                if (fields.size > 6) fields[6] = "1" // GPS Fix (Quality indicator)
                // 卫星数与 GnssStatus/GSA/GSV 同口径（coerce 到 4~32）：
                // satellite_count=0 时 GGA 报 0 颗却带有效定位，自相矛盾
                if (fields.size > 7) fields[7] = config.optInt("satellite_count", 20).coerceIn(4, 32).toString() // Number of satellites
                if (fields.size > 8) fields[8] = "0.8" // HDOP (High accuracy)
                if (fields.size > 9) fields[9] = String.format(java.util.Locale.US, "%.1f", altitudeProvider())
                modified = true
            } else if (type.endsWith("GLL") && fields.size >= 5) {
                val (latStr, latDir) = latitudeField(targetLat)
                val (lngStr, lngDir) = longitudeField(targetLng)
                fields[1] = latStr
                fields[2] = latDir
                fields[3] = lngStr
                fields[4] = lngDir
                if (fields.size > 6) fields[6] = "A"
                modified = true
            } else if (type.endsWith("GSA")) {
                // GSA（PRN 列表 + DOP）此前原样透传真实芯片数据，与伪造的 GGA/GnssStatus 口径矛盾，
                // 且真实星历可反推真实位置；统一改写成模拟星座口径（见 NmeaRewrite / GnssConstellationTable）。
                // rewriteGsa 永不返回 false：非模拟星座 talker 也保留句结构、清空卫星槽并写模拟 DOP，
                // 避免 fail-open 路径（modified=false 原样返回）把真实星历带有效校验和放行（B47-X1）
                modified = NmeaRewrite.rewriteGsa(fields, config.optInt("satellite_count", 20))
            } else if (type.endsWith("GSV")) {
                // GSV（可见卫星仰角/方位/载噪比）同上；句序超出模拟星历或非模拟星座时整句丢弃。
                // enable_jitter 与 GnssStatus/GpsSatellite 通道同口径（B38-F2）
                modified = NmeaRewrite.rewriteGsv(
                    type,
                    fields,
                    config.optInt("satellite_count", 20),
                    System.currentTimeMillis() / 1000L,
                    config.optBoolean("enable_jitter", true)
                )
                if (!modified) return null // 允许丢弃消息
            }

            if (!modified) {
                // failClosed（system_server 派发链）下，未识别的句型（如 $GNGNS、$PMTK 专有句）
                // 也不能原样透传真实内容——返回 null 让调用方走清空 / 合成句兜底；
                // App 进程代理保持 failOpen 原样返回（进程级输入已被系统派发改写过）
                return if (failClosed) null else sentence
            }

            val newMainPart = fields.joinToString(",")
            val newChecksum = checksum(newMainPart)

            val tail = if (parts.size > 1) {
                val rawTail = parts[1]
                val lineEnding = rawTail.substring(Math.min(2, rawTail.length))
                "*$newChecksum$lineEnding"
            } else {
                "*$newChecksum"
            }
            return newMainPart + tail
        } catch (e: Exception) {
            log(e)
            return if (failClosed) null else sentence
        }
    }

    /** 纬度坐标字段 ddmm.mmmmm（%02d + 分钟段 %08.5f，恒 10 字符）+ 半球字母 */
    fun latitudeField(lat: Double): Pair<String, String> {
        val absLat = Math.abs(lat)
        val degrees = absLat.toInt()
        val minutes = (absLat - degrees) * 60.0
        // 格式化后分钟可能进位到 60.00000（如 0.999999... 度）：向度进位（B39-F6），
        // 否则 NMEA 分值 60 越界（合法区间 00~59.99999）。进位分支 minutes 置 0 后复用同一
        // %08.5f 格式化（得 "00.00000"，8 字符），进位前后字段宽度恒定——此前硬编码
        // "00.00000000" 使进位句字段变宽 3 字符，固定宽度解析端错位
        val rounded = String.format(java.util.Locale.US, MINUTES_FORMAT, minutes)
        val carried = if (rounded >= MINUTES_CARRY) {
            Pair(degrees + 1, String.format(java.util.Locale.US, MINUTES_FORMAT, 0.0))
        } else {
            Pair(degrees, rounded)
        }
        val latStr = String.format(java.util.Locale.US, "%02d%s", carried.first, carried.second)
        val dir = if (lat >= 0) "N" else "S"
        return Pair(latStr, dir)
    }

    /** 经度坐标字段 dddmm.mmmmm（%03d + 分钟段 %08.5f，恒 11 字符）+ 半球字母；进位处理同纬度（B39-F6） */
    fun longitudeField(lng: Double): Pair<String, String> {
        val absLng = Math.abs(lng)
        val degrees = absLng.toInt()
        val minutes = (absLng - degrees) * 60.0
        val rounded = String.format(java.util.Locale.US, MINUTES_FORMAT, minutes)
        val carried = if (rounded >= MINUTES_CARRY) {
            Pair(degrees + 1, String.format(java.util.Locale.US, MINUTES_FORMAT, 0.0))
        } else {
            Pair(degrees, rounded)
        }
        val lngStr = String.format(java.util.Locale.US, "%03d%s", carried.first, carried.second)
        val dir = if (lng >= 0) "E" else "W"
        return Pair(lngStr, dir)
    }

    /** NMEA 校验和：'$' 之后、'*' 之前逐字符异或（与 NmeaRewrite.checksum 同算法，容错入参） */
    fun checksum(mainPart: String): String {
        var checksum = 0
        val startIndex = if (mainPart.startsWith("$")) 1 else 0
        val endIndex = mainPart.indexOf('*')
        val limit = if (endIndex != -1) endIndex else mainPart.length
        for (i in startIndex until limit) {
            checksum = checksum xor mainPart[i].code
        }
        return String.format(java.util.Locale.US, "%02X", checksum)
    }
}

// 坐标字段 / 校验和的 Hook 层包装：纯逻辑收敛在 NmeaSentenceSpoof（JVM 可测），签名保持不变
internal fun LocationHooker.convertToNmeaLatitude(lat: Double): Pair<String, String> =
    NmeaSentenceSpoof.latitudeField(lat)

internal fun LocationHooker.convertToNmeaLongitude(lng: Double): Pair<String, String> =
    NmeaSentenceSpoof.longitudeField(lng)

internal fun LocationHooker.calculateNmeaChecksum(sentence: String): String =
    NmeaSentenceSpoof.checksum(sentence)
