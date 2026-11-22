package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 高性能零分配卫星模拟引擎 (High-Performance Zero-Allocation GNSS/GPS Simulation Engine)
 *
 * 核心优化特性:
 * 1. 单例反射预热与句柄缓存: 仅在首次使用时初始化 Method / Field 引用，彻底消除高频回调中的反射查找。
 * 2. 零 GC 预计算轨道矩阵: 预分配多星座结构体，基于时间戳步进计算平滑轨道与可信 C/N0，不再每秒创建数百个 Random 实例。
 * 3. 1Hz 原子快照缓存: 无论系统 GNSS 回调触发频率多高 (10Hz~20Hz)，均以纳秒级极速直接复用 1 秒内的预构建快照对象。
 * 4. 全版本覆盖: 深度兼容 Android 11+ (GnssStatus.Builder), Android 7~10 (GnssStatus 内部结构), 以及 Legacy GpsStatus。
 *
 * 失败语义（重要，针对小米 HyperOS 等 ROM 的字段/签名漂移）:
 * - Builder.addSatellite 先按标准 12 参签名解析，失败后按"方法名 + 参数个数"兜底（12/10 参），
 *   避免 ROM 改签名导致整套伪造静默失效（实测某 ROM 上抛 819 次异常）。
 * - 任何路径失败时返回 null，**绝不回退返回系统传入的真实 GnssStatus 对象**（真实星历会泄漏真实位置）；
 *   调用方拿到 null 后抑制本次回调，让 App 保持上一帧伪造状态。
 * - 就地写字段的方案 B 只允许发生在调用方显式传入可写目标的场景（Android 7~10 无 Builder 的老设备），
 *   新 ROM（Builder 可用）一律新建对象，禁止污染系统共享的真实对象。
 */
object GnssFastMockEngine {

    /**
     * GnssStatus 把每颗卫星的 svid、星座类型、标志位打包进一个 int，Android 11 起位宽变了：
     * Android 7~10：svid << 8 | 星座 << 4 | 标志（4 位）；Android 11+：svid << 12 | 星座 << 8 | 标志（8 位，多了 HAS_BASEBAND_CN0）。
     */
    fun packSvidWithFlags(svid: Int, constellationType: Int, flags: Int): Int =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            (svid shl 12) or ((constellationType and 0xF) shl 8) or (flags and 0xFF)
        } else {
            (svid shl 8) or ((constellationType and 0xF) shl 4) or (flags and 0xF)
        }

    /** 旧版 IGnssStatusListener.onSvStatusChanged 的数组参数（Android 7~10 六个，Android 11 多一个 basebandCn0） */
    class LegacySvArrays(
        val count: Int,
        val svidWithFlags: IntArray,
        val cn0DbHz: FloatArray,
        val elevations: FloatArray,
        val azimuths: FloatArray,
        val carrierFrequencies: FloatArray,
        val basebandCn0DbHz: FloatArray
    )

    fun buildLegacySvArrays(requestedCount: Int, enableJitter: Boolean): LegacySvArrays {
        val timeStep = System.currentTimeMillis() / 1000L
        val rows = GnssConstellationTable.svRows(requestedCount, timeStep, enableJitter)
        val count = rows.size
        val svidWithFlags = IntArray(count)
        val cn0s = FloatArray(count)
        val elevations = FloatArray(count)
        val azimuths = FloatArray(count)
        val carrierFreqs = FloatArray(count)
        val basebandCn0s = FloatArray(count)
        for ((i, row) in rows.withIndex()) {
            var flags = 1 or 2 or 8 // 有星历 | 有历书 | 有载波频率
            if (row.usedInFix) flags = flags or 4 // 参与定位
            if (android.os.Build.VERSION.SDK_INT >= 30) flags = flags or 16 // 有基带载噪比
            svidWithFlags[i] = packSvidWithFlags(row.svid, row.constellation, flags)
            cn0s[i] = row.cn0
            elevations[i] = row.elevation
            azimuths[i] = row.azimuth
            carrierFreqs[i] = when (row.constellation) {
                GnssConstellationTable.BDS -> 1561098000f
                GnssConstellationTable.GLONASS -> 1602000000f
                else -> 1575420000f
            }
            basebandCn0s[i] = row.cn0 - 2.5f
        }
        return LegacySvArrays(count, svidWithFlags, cn0s, elevations, azimuths, carrierFreqs, basebandCn0s)
    }

    // 缓存区 (零 GC 复用)
    @Volatile
    private var cachedGnssStatusObj: Any? = null
    @Volatile
    private var lastGnssStatusTimeMs: Long = 0L
    @Volatile
    private var cachedGnssCount: Int = 0

    @Volatile
    private var cachedGpsSatelliteList: List<Any>? = null
    @Volatile
    private var lastGpsSatellitesTimeMs: Long = 0L
    @Volatile
    private var cachedGpsSatCount: Int = 0

    // 反射句柄缓存
    private class ClassReflectionHolder(val classLoader: ClassLoader) {
        var isInitialized = false

        // Android 11+ GnssStatus.Builder
        var builderClass: Class<*>? = null
        var builderConstructor: Constructor<*>? = null
        var addSatelliteMethod: Method? = null
        var addSatelliteParamCount: Int = 12
        var buildMethod: Method? = null

        // Android 7-10 GnssStatus Direct Fields
        var gnssStatusClass: Class<*>? = null
        var countField: Field? = null
        var svidWithFlagsField: Field? = null
        var cn0DbHzField: Field? = null
        var elevationsField: Field? = null
        var azimuthsField: Field? = null
        var carrierFrequenciesField: Field? = null
        var basebandCn0DbHzsField: Field? = null

        // GpsSatellite
        var gpsSatelliteClass: Class<*>? = null
        var gpsSatelliteConstructor: Constructor<*>? = null
        var satValidField: Field? = null
        var satHasEphemerisField: Field? = null
        var satHasAlmanacField: Field? = null
        var satUsedInFixField: Field? = null
        var satSnrField: Field? = null
        var satElevationField: Field? = null
        var satAzimuthField: Field? = null

        fun init() {
            if (isInitialized) return
            synchronized(this) {
                if (isInitialized) return

                // 1. GnssStatus.Builder (Android 11+)
                try {
                    builderClass = XposedHelpers.findClassIfExists(
                        "android.location.GnssStatus\$Builder",
                        classLoader
                    )
                    if (builderClass != null) {
                        builderConstructor = builderClass!!.getDeclaredConstructor().apply { isAccessible = true }
                        buildMethod = builderClass!!.getDeclaredMethod("build").apply { isAccessible = true }
                        resolveAddSatellite()
                    }
                } catch (e: Throwable) {
                    // Ignored on older Android
                }

                // 2. GnssStatus Fields (Android 7-10)
                try {
                    gnssStatusClass = XposedHelpers.findClassIfExists("android.location.GnssStatus", classLoader)
                    if (gnssStatusClass != null) {
                        countField = gnssStatusClass!!.getDeclaredField("mSvCount").apply { isAccessible = true }
                        svidWithFlagsField = gnssStatusClass!!.getDeclaredField("mSvidWithFlags").apply { isAccessible = true }
                        cn0DbHzField = gnssStatusClass!!.getDeclaredField("mCn0DbHz").apply { isAccessible = true }
                        elevationsField = gnssStatusClass!!.getDeclaredField("mElevations").apply { isAccessible = true }
                        azimuthsField = gnssStatusClass!!.getDeclaredField("mAzimuths").apply { isAccessible = true }
                        try { carrierFrequenciesField = gnssStatusClass!!.getDeclaredField("mCarrierFrequencies").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { basebandCn0DbHzsField = gnssStatusClass!!.getDeclaredField("mBasebandCn0DbHzs").apply { isAccessible = true } } catch (_: Throwable) {}
                    }
                } catch (e: Throwable) {
                }

                // 3. GpsSatellite
                try {
                    gpsSatelliteClass = XposedHelpers.findClassIfExists("android.location.GpsSatellite", classLoader)
                    if (gpsSatelliteClass != null) {
                        gpsSatelliteConstructor = gpsSatelliteClass!!.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
                        try { satValidField = gpsSatelliteClass!!.getDeclaredField("mValid").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { satHasEphemerisField = gpsSatelliteClass!!.getDeclaredField("mHasEphemeris").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { satHasAlmanacField = gpsSatelliteClass!!.getDeclaredField("mHasAlmanac").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { satUsedInFixField = gpsSatelliteClass!!.getDeclaredField("mUsedInFix").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { satSnrField = gpsSatelliteClass!!.getDeclaredField("mSnr").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { satElevationField = gpsSatelliteClass!!.getDeclaredField("mElevation").apply { isAccessible = true } } catch (_: Throwable) {}
                        try { satAzimuthField = gpsSatelliteClass!!.getDeclaredField("mAzimuth").apply { isAccessible = true } } catch (_: Throwable) {}
                    }
                } catch (e: Throwable) {
                }

                isInitialized = true
            }
        }

        /**
         * 解析 Builder.addSatellite：先按标准 12 参签名（API 31+），
         * 失败后按"方法名 + 参数个数"兜底扫描（API 30 为 10 参；部分 ROM 会改签名/增删参数），
         * 避免 ROM 漂移导致整套 GnssStatus 伪造静默失效。
         */
        private fun resolveAddSatellite() {
            val clazz = builderClass ?: return
            try {
                addSatelliteMethod = clazz.getDeclaredMethod(
                    "addSatellite",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType
                ).apply { isAccessible = true }
                addSatelliteParamCount = 12
                return
            } catch (_: Throwable) {
            }
            val candidates = clazz.declaredMethods.filter { it.name == "addSatellite" }
            val picked = candidates.firstOrNull { it.parameterCount == 12 }
                ?: candidates.firstOrNull { it.parameterCount == 10 }
            if (picked != null) {
                picked.isAccessible = true
                addSatelliteMethod = picked
                addSatelliteParamCount = picked.parameterCount
            }
        }
    }

    private val reflectionHolders = ConcurrentHashMap<ClassLoader, ClassReflectionHolder>()

    private fun getReflectionHolder(classLoader: ClassLoader): ClassReflectionHolder {
        val holder = reflectionHolders.getOrPut(classLoader) { ClassReflectionHolder(classLoader) }
        if (!holder.isInitialized) {
            holder.init()
        }
        return holder
    }

    /**
     * 极速获取或创建 GnssStatus 快照对象
     * 有效期内直接返回原子缓存，耗时 < 0.01ms (纳秒级)
     *
     * 失败时返回 null（缓存里也没有历史伪造对象时）：调用方应当抑制本次回调，
     * 绝不把 [fallbackOriginalObj]（系统传入的真实状态）透传给 App。
     */
    fun getOrCreateSpoofedGnssStatus(
        classLoader: ClassLoader,
        targetCount: Int,
        enableJitter: Boolean,
        fallbackOriginalObj: Any?
    ): Any? {
        val now = System.currentTimeMillis()
        val count = targetCount.coerceIn(4, GnssConstellationTable.MAX_SATELLITES)

        // 1 秒内命中快照直接返回
        val cached = cachedGnssStatusObj
        if (cached != null && cachedGnssCount == count && now - lastGnssStatusTimeMs < 1000L) {
            return cached
        }

        synchronized(this) {
            // Double check
            if (cachedGnssStatusObj != null && cachedGnssCount == count && now - lastGnssStatusTimeMs < 1000L) {
                return cachedGnssStatusObj
            }

            val holder = getReflectionHolder(classLoader)
            val timeStep = (now / 1000L)
            val rows = GnssConstellationTable.svRows(count, timeStep, enableJitter)

            // 方案 A: Android 11+ Builder 极速构建 (全反射句柄已缓存，签名按参数个数自适应)
            if (holder.builderConstructor != null && holder.addSatelliteMethod != null && holder.buildMethod != null) {
                try {
                    val builder = holder.builderConstructor!!.newInstance()
                    val addMethod = holder.addSatelliteMethod!!

                    for (row in rows) {
                        val carrierFreq = when (row.constellation) {
                            GnssConstellationTable.BDS -> 1561098000f
                            GnssConstellationTable.GLONASS -> 1602000000f
                            GnssConstellationTable.GALILEO -> 1575420000f
                            else -> 1575420000f
                        }
                        val basebandCn0 = (row.cn0 - 2.5f).coerceAtLeast(26f)

                        val args: Array<Any?> = if (holder.addSatelliteParamCount >= 12) {
                            arrayOf(
                                row.constellation,
                                row.svid,
                                row.cn0,
                                row.elevation,
                                row.azimuth,
                                true,             // hasEphemeris
                                true,             // hasAlmanac
                                row.usedInFix,    // usedInFix
                                true,             // hasCarrierFrequency
                                carrierFreq,      // carrierFrequencyHz
                                true,             // hasBasebandCn0
                                basebandCn0       // basebandCn0DbHz
                            )
                        } else {
                            arrayOf(
                                row.constellation,
                                row.svid,
                                row.cn0,
                                row.elevation,
                                row.azimuth,
                                true,             // hasEphemeris
                                true,             // hasAlmanac
                                row.usedInFix,    // usedInFix
                                true,             // hasCarrierFrequency
                                carrierFreq       // carrierFrequencyHz
                            )
                        }
                        addMethod.invoke(builder, *args)
                    }

                    val newStatus = holder.buildMethod!!.invoke(builder)
                    cachedGnssStatusObj = newStatus
                    lastGnssStatusTimeMs = now
                    cachedGnssCount = count
                    return newStatus
                } catch (e: Throwable) {
                    logGnssStatusFailureThrottled("Builder build failed", e)
                }
            }

            // 方案 B: Android 7~10 字段直接写入（无 Builder 的老设备；写入目标由调用方显式提供，
            // 新 ROM 传 null 直接跳过——绝不改写系统共享的真实对象）。
            // 前置校验全部必需字段句柄解析成功：OEM ROM 字段名漂移时任一 null 整体放弃走抑制路径，
            // 防止 mSvCount 与数组长度不一致导致目标 App ArrayIndexOutOfBoundsException（B38-F4）
            if (fallbackOriginalObj != null &&
                holder.countField != null &&
                holder.svidWithFlagsField != null &&
                holder.cn0DbHzField != null &&
                holder.elevationsField != null &&
                holder.azimuthsField != null
            ) {
                try {
                    val cn0DbHzs = FloatArray(count)
                    val elevations = FloatArray(count)
                    val azimuths = FloatArray(count)
                    val svidWithFlags = IntArray(count)
                    val carrierFreqs = FloatArray(count)
                    val basebandCn0s = FloatArray(count)

                    for ((i, row) in rows.withIndex()) {
                        val carrierFreq = when (row.constellation) {
                            GnssConstellationTable.BDS -> 1561098000f
                            GnssConstellationTable.GLONASS -> 1602000000f
                            else -> 1575420000f
                        }

                        cn0DbHzs[i] = row.cn0
                        elevations[i] = row.elevation
                        azimuths[i] = row.azimuth
                        carrierFreqs[i] = carrierFreq
                        basebandCn0s[i] = row.cn0 - 2.5f

                        var flags = 1 or 2 // hasEphemeris | hasAlmanac
                        if (row.usedInFix) flags = flags or 4
                        if (android.os.Build.VERSION.SDK_INT >= 30) flags = flags or 16 // 有基带载噪比
                        svidWithFlags[i] = packSvidWithFlags(row.svid, row.constellation, flags)
                    }

                    // 写入前自检（B38-F4）：mSvCount 将写入的 count 必须与模板行数、全部数组严格同长，
                    // 任一不符即放弃写入走抑制路径（一个字段都不动）——防 ROM 字段漂移/模板缩水时
                    // 目标 App 按 mSvCount 读 getCn0DbHz/getElevation 等越界崩溃
                    if (rows.size != count ||
                        svidWithFlags.size != count ||
                        cn0DbHzs.size != count ||
                        elevations.size != count ||
                        azimuths.size != count ||
                        carrierFreqs.size != count ||
                        basebandCn0s.size != count
                    ) {
                        logGnssStatusFailureThrottled(
                            "Plan-B self-check failed: count=$count rows=${rows.size}, aborting field write"
                        )
                        return null
                    }

                    // 可选字段（carrierFreqs/basebandCn0s）按 API 决定写入与否，但 count 与各已写数组
                    // 必须同长：自检通过后先写全部数组、最后写 count（B38-F4）
                    holder.cn0DbHzField!!.set(fallbackOriginalObj, cn0DbHzs)
                    holder.elevationsField!!.set(fallbackOriginalObj, elevations)
                    holder.azimuthsField!!.set(fallbackOriginalObj, azimuths)
                    holder.svidWithFlagsField!!.set(fallbackOriginalObj, svidWithFlags)
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        holder.carrierFrequenciesField?.set(fallbackOriginalObj, carrierFreqs)
                        holder.basebandCn0DbHzsField?.set(fallbackOriginalObj, basebandCn0s)
                    }
                    // 自检已通过：count 与各数组严格同长，最后写 mSvCount（B38-F4）
                    holder.countField!!.setInt(fallbackOriginalObj, count)

                    cachedGnssStatusObj = fallbackOriginalObj
                    lastGnssStatusTimeMs = now
                    cachedGnssCount = count
                    return fallbackOriginalObj
                } catch (e: Throwable) {
                    logGnssStatusFailureThrottled("Fallback field injection failed", e)
                }
            }
        }

        // 全部失败：返回 null（调用方抑制回调），绝不回退系统传入的真实 GnssStatus
        return null
    }

    /** 极速获取或创建 GpsSatellite 列表 (适配旧版 GpsStatus.getSatellites() / DevCheck)；[enableJitter] 与 GnssStatus 路径同口径（B38-F2） */
    fun getOrCreateSpoofedGpsSatellites(classLoader: ClassLoader, targetCount: Int, enableJitter: Boolean = true): Iterable<Any> {
        val now = System.currentTimeMillis()
        val count = targetCount.coerceIn(4, GnssConstellationTable.MAX_SATELLITES)

        val cached = cachedGpsSatelliteList
        if (cached != null && cachedGpsSatCount == count && now - lastGpsSatellitesTimeMs < 1000L) {
            return cached
        }

        synchronized(this) {
            if (cachedGpsSatelliteList != null && cachedGpsSatCount == count && now - lastGpsSatellitesTimeMs < 1000L) {
                return cachedGpsSatelliteList!!
            }

            val holder = getReflectionHolder(classLoader)
            if (holder.gpsSatelliteConstructor == null) {
                return emptyList()
            }

            val timeStep = (now / 1000L)
            val rows = GnssConstellationTable.svRows(count, timeStep, enableJitter)
            val list = ArrayList<Any>(rows.size)

            try {
                for (row in rows) {
                    val prn = if (row.constellation == GnssConstellationTable.GLONASS) row.svid + 64 else row.svid
                    val sat = holder.gpsSatelliteConstructor!!.newInstance(prn)
                    holder.satValidField?.setBoolean(sat, true)
                    holder.satHasEphemerisField?.setBoolean(sat, true)
                    holder.satHasAlmanacField?.setBoolean(sat, true)
                    holder.satUsedInFixField?.setBoolean(sat, row.usedInFix)
                    holder.satSnrField?.set(sat, row.cn0)
                    holder.satElevationField?.set(sat, row.elevation)
                    holder.satAzimuthField?.set(sat, row.azimuth)
                    list.add(sat)
                }

                cachedGpsSatelliteList = list
                lastGpsSatellitesTimeMs = now
                cachedGpsSatCount = count
                return list
            } catch (e: Throwable) {
                logGpsSatellitesFailureOnce(e)
                return emptyList()
            }
        }
    }

    /** 失败日志一次性标记：连续失败只打第一条，避免每秒刷屏 system log（B38-F5） */
    @Volatile private var lastGpsSatellitesFailureLogAt = 0L
    private fun logGpsSatellitesFailureOnce(e: Throwable) {
        val now = System.currentTimeMillis()
        if (now - lastGpsSatellitesFailureLogAt >= 5_000L) {
            lastGpsSatellitesFailureLogAt = now
            XposedBridge.log("[GnssFastMockEngine] createSpoofedGpsSatellites failed: $e")
        }
    }

    /**
     * GnssStatus 构造失败日志节流（FIXES 2026-11-16）：候选全失败机型上每秒回调都会触发
     * Builder build / Plan-B / Fallback 注入失败，原样逐条打印会把 system log 刷满——
     * 同一口径 5 秒最多输出一条，与 [logGpsSatellitesFailureOnce] 共用独立时间戳。
     */
    @Volatile private var lastGnssStatusFailureLogAt = 0L
    private fun logGnssStatusFailureThrottled(what: String, e: Throwable? = null) {
        val now = System.currentTimeMillis()
        if (now - lastGnssStatusFailureLogAt >= 5_000L) {
            lastGnssStatusFailureLogAt = now
            if (e != null) {
                XposedBridge.log("[GnssFastMockEngine] $what: $e")
            } else {
                XposedBridge.log("[GnssFastMockEngine] $what")
            }
        }
    }
}
