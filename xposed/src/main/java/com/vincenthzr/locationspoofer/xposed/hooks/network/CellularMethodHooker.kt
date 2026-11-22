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

package com.vincenthzr.locationspoofer.xposed.hooks.network

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.xposed.hooks.*
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * 蜂窝网络环境伪造模块 (Cellular Environment Hooker - 基站数据)
 * 
 * 上下文:
 * 现代手机定位是 "融合定位"。如果我们在北京，但手机连着的 4G/5G 手机基站显示在上海，
 * 地图 SDK 会立刻判定定位异常 (坐标在北京和上海之间横跳)。
 * 
 * 作用:
 * 把设备的基站 (CellInfo, CellLocation, ServiceState) 强制篡改为与伪造位置相符的数据。
 * 关键部分解释:
 * 1. hookCellEnvironment: 拦截 `TelephonyManager.getAllCellInfo()` 和各种电话状态回调。
 *    对于 ColorOS 等定制系统，采取了 "就地修改" (in-place mutation) 策略，直接修改原有的 CellInfo 对象属性，
 *    以防止抛出 ClassCastException 导致系统崩溃。
 * 2. buildFakeCellInfoList 等辅助方法: 根据纬度、经度计算伪基站数据 (MCC, MNC, LAC, CID, PCI)，
 *    构造出与真实网络无异的蜂窝塔信息。
 */

internal fun LocationHooker.hookCellEnvironment(
    classLoader: ClassLoader,
    isCoreSystemProcess: Boolean = false
) {
    XposedBridge.logOpenCellId("Installing cell hooks classLoader=$classLoader")

    // 1. 基站信息伪造（CellLocation / AllCellInfo / NeighboringCellInfo）
    fun handleCellMethod(chain: XposedInterface.Chain, method: java.lang.reflect.Executable): Any? {
        val methodName = method.name
        val config = readConfig()
        if (config == null) {
            XposedBridge.logOpenCellIdEvery(
                "$methodName:config-null",
                "$methodName skipped: config=null",
                30_000L
            )
            return chain.proceed(chain.args.toTypedArray())
        }
        if (!config.optBoolean("active", false)) {
            XposedBridge.logOpenCellIdEvery(
                "$methodName:inactive",
                "$methodName skipped: active=false",
                30_000L
            )
            return chain.proceed(chain.args.toTypedArray())
        }
        val lat = config.optDouble("lat", 0.0)
        val lng = config.optDouble("lng", 0.0)
        val mockCellForLog = config.optBoolean("mock_cell", true)
        val cellCountForLog = config.optJSONArray("cell_json")?.length() ?: 0
        XposedBridge.logOpenCellIdEvery(
            "$methodName:called:$mockCellForLog:$cellCountForLog",
            "$methodName called active=true mockCell=$mockCellForLog cellJsonCount=$cellCountForLog lat=$lat lng=$lng"
        )

        when (methodName) {
            "getCellLocation" -> {
                try {
                    val mockCell = config.optBoolean("mock_cell", true)
                    if (mockCell) {
                        val gsmCellLocationClass = XposedHelpers.findClass(
                            "android.telephony.gsm.GsmCellLocation", classLoader
                        )
                        val fakeLocation = XposedHelpers.newInstance(gsmCellLocationClass)
                        val cellArray = config.optJSONArray("cell_json")
                        val lac: Int
                        val cid: Int
                        if (cellArray != null && cellArray.length() > 0) {
                            val cell = cellArray.getJSONObject(0)
                            lac = cellAreaCode(cell, fallbackAreaCode(lat, lng))
                            cid = cellIdentityCode(cell, fallbackCellIdentity(lat, lng))
                        } else {
                            lac = fallbackAreaCode(lat, lng)
                            cid = fallbackCellIdentity(lat, lng)
                        }
                        XposedHelpers.callMethod(fakeLocation, "setLacAndCid", lac, cid)
                        XposedBridge.logOpenCellId("getCellLocation returning GsmCellLocation lac=$lac cid=$cid")
                        return fakeLocation
                    } else {
                        // mock_cell=false 透传真实基站：真手机永远有基站，返回 null/空列表
                        // 本身就是可检测的异常（"GPS 在校园、却查不到任何基站"）。真实基站
                        // 坐标与伪造 GPS 的矛盾由系统侧 SystemTelephonyServiceHooker 按
                        // isTarget 门控抑制——App 进程内不再重复清空。
                        return chain.proceed(chain.args.toTypedArray())
                    }
                } catch (e: Throwable) {
                    XposedBridge.logOpenCellId("getCellLocation failed: $e")
                    return null
                }
            }

            "getAllCellInfo" -> {
                try {
                    if (config.optBoolean("mock_cell", true)) {
                        val fakeCells = buildFakeCellInfoList(classLoader, lat, lng, config)
                        XposedBridge.logOpenCellIdEvery(
                            "getAllCellInfo:return:${fakeCells.size}",
                            "getAllCellInfo returning fakeCells=${fakeCells.size}"
                        )
                        return fakeCells
                    } else {
                        // mock_cell=false 透传真实基站（理由同 getCellLocation：空列表本身
                        // 是"手机没基站"的可检测异常；系统侧已按 isTarget 门控抑制真实基站）
                        return chain.proceed(chain.args.toTypedArray())
                    }
                } catch (e: Throwable) {
                    XposedBridge.logOpenCellId("getAllCellInfo build failed: $e")
                    return java.util.ArrayList<Any>()
                }
            }

            "getNeighboringCellInfo" -> {
                // mock_cell=false 时透传真实邻区（B42-X2），其余保持伪空列表
                if (!config.optBoolean("mock_cell", true)) {
                    return chain.proceed(chain.args.toTypedArray())
                }
                XposedBridge.logOpenCellId("getNeighboringCellInfo returning empty list")
                return java.util.ArrayList<Any>()
            }
        }
        return chain.proceed(chain.args.toTypedArray())
    }

    try {
        XposedHelpers.hookMethod(
            "android.telephony.TelephonyManager",
            classLoader,
            "getAllCellInfo"
        ) { chain, method -> return@hookMethod handleCellMethod(chain, method) }

        XposedHelpers.hookMethod(
            "android.telephony.TelephonyManager",
            classLoader,
            "getCellLocation"
        ) { chain, method -> return@hookMethod handleCellMethod(chain, method) }

        XposedHelpers.hookMethod(
            "android.telephony.TelephonyManager",
            classLoader,
            "getNeighboringCellInfo"
        ) { chain, method -> return@hookMethod handleCellMethod(chain, method) }
        XposedBridge.logOpenCellId("Installed TelephonyManager getAllCellInfo/getCellLocation/getNeighboringCellInfo hooks")
    } catch (e: Throwable) {
        XposedBridge.logOpenCellId("Install basic TelephonyManager cell hooks failed: $e")
    }

    // 2. TelephonyManager 元数据 Hook
    // 防止 MCC/MNC/运营商名称/网络类型泄漏真实地理位置
    // 高德用 getNetworkOperator() 验证基站数据是否与 GPS 位置地理一致
    fun handleTelephonyMeta(
        chain: XposedInterface.Chain,
        method: java.lang.reflect.Executable
    ): Any? {
        val methodName = method.name
        val config = readConfig()
        if (config == null) {
            XposedBridge.logOpenCellIdEvery(
                "$methodName:config-null",
                "$methodName skipped: config=null",
                30_000L
            )
            return chain.proceed(chain.args.toTypedArray())
        }
        if (!config.optBoolean("active", false)) {
            XposedBridge.logOpenCellIdEvery(
                "$methodName:inactive",
                "$methodName skipped: active=false",
                30_000L
            )
            return chain.proceed(chain.args.toTypedArray())
        }
        val mockCell = config.optBoolean("mock_cell", true)
        val cellArray = if (mockCell) config.optJSONArray("cell_json") else null
        XposedBridge.logOpenCellIdEvery(
            "$methodName:called:$mockCell:${cellArray?.length() ?: 0}",
            "$methodName called mockCell=$mockCell cellJsonCount=${cellArray?.length() ?: 0}"
        )
        when (methodName) {
            // mock_cell=false 时 getNetworkOperator/Name/getNetworkType/getNeighboringCellInfo 全部透传（B42-X2）：
            // 返回 ""/0/空列表同样是"没有运营商"的可检测异常
            "getNetworkOperator" -> {
                if (cellArray != null && cellArray.length() > 0) {
                    // F5 同源化：operator 数值串统一由 operatorNumericFor 构造，与
                    // getNetworkOperatorName / buildFakeServiceState 共用同一来源
                    val operator = operatorNumericFor(cellArray.getJSONObject(0))
                    XposedBridge.logOpenCellIdEvery(
                        "getNetworkOperator:return:$operator",
                        "getNetworkOperator returning $operator"
                    )
                    return operator
                } else {
                    return chain.proceed(chain.args.toTypedArray())
                }
            }

            "getNetworkOperatorName" -> {
                if (cellArray != null && cellArray.length() > 0) {
                    // F5 同源化：与 getNetworkOperator 用同一 operator 数值串，名称按末两位经
                    // operatorNameFor（与 CellStateAndSignalBuilder 的 ServiceState 映射一致）。
                    // 删除原先按 mnc 整数独立映射的 when(mnc)——mnc≥100 时两套映射会给出
                    // 矛盾的运营商名（如 mnc=101：'460101'→"01"→联通 vs else→移动）。
                    val operator = operatorNumericFor(cellArray.getJSONObject(0))
                    val result = operatorNameFor(operator)
                    XposedBridge.logOpenCellIdEvery(
                        "getNetworkOperatorName:return:${result}",
                        "getNetworkOperatorName returning ${result}"
                    )
                    return result
                } else {
                    return chain.proceed(chain.args.toTypedArray())
                }
            }

            "getSimOperator" -> { /* 保留真实值 */
            }

            "getSimOperatorName" -> { /* 保留真实值 */
            }

            // getNetworkType/getDataNetworkType 从 cell_json 的 type 推导（B42-F3）：
            // NR→NETWORK_TYPE_NR(20)、GSM→GSM(16)、WCDMA→TD_SCDMA/UMTS(3)、LTE→LTE(13)，不再常量 13
            "getNetworkType", "getDataNetworkType" -> {
                if (!mockCell) return chain.proceed(chain.args.toTypedArray())
                val firstType = cellArray?.optJSONObject(0)?.optString("type", "LTE")?.uppercase(java.util.Locale.US)
                val networkType = when (firstType) {
                    "NR" -> 20
                    "GSM" -> 16
                    "WCDMA", "UMTS" -> 3
                    else -> 13
                }
                return networkType
            }
            "getPhoneType" -> return 1      // GSM 电话类型
            "getServiceState", "getServiceStateForSlot" -> {
                if (mockCell) buildFakeServiceState(classLoader, cellArray)?.let {
                    XposedBridge.logOpenCellIdEvery(
                        "$methodName:return-service-state",
                        "$methodName returning fake ServiceState"
                    )
                    return it
                }
            }

            "getSignalStrength" -> {
                if (mockCell) buildFakeSignalStrength(classLoader, config)?.let {
                    XposedBridge.logOpenCellIdEvery(
                        "getSignalStrength:return-signal-strength",
                        "getSignalStrength returning fake SignalStrength"
                    )
                    return it
                }
            }
        }
        return chain.proceed(chain.args.toTypedArray())
    }

    val telephonyMetaMethods = listOf(
        "getNetworkOperator", "getNetworkOperatorName",
        "getNetworkType", "getDataNetworkType", "getPhoneType",
        "getServiceState", "getServiceStateForSlot", "getSignalStrength"
    )
    for (method in telephonyMetaMethods) {
        try {
            XposedHelpers.hookAllMethods(
                XposedHelpers.findClass("android.telephony.TelephonyManager", classLoader),
                method
            ) { chain, method -> return@hookAllMethods handleTelephonyMeta(chain, method) }
            XposedBridge.logOpenCellId("Installed TelephonyManager.$method hook")
        } catch (e: Throwable) {
            XposedBridge.logOpenCellId("Install TelephonyManager.$method hook failed: $e")
        }
    }

    // 3. PhoneStateListener 回调拦截
    // 防止应用通过 TelephonyManager.listen() 的 LISTEN_CELL_INFO 回调
    // 绕过 getAllCellInfo() 的 Hook 获取真实基站数据。
    // F4 方案二（与 registerTelephonyCallback 的持续改写模式对齐）：不再在注册瞬间手动
    // 派发一次性伪快照，而是对 listener 实例的类安装持久 hookAllMethods 改写——
    // onCellInfoChanged/onCellLocationChanged/onServiceStateChanged/onSignalStrengthsChanged
    // 按注册事件掩码选择性安装。系统在 listen 注册时会对带掩码的 listener 立即 notifyNow
    // 补发当前缓存值，经改写钩子转为伪数据；后续系统推送的真实事件流同样在派发路径上
    // 持续被替换，App 全程只看到伪基站环境。
    try {
        // 声明类 → 已安装改写钩子的回调方法名集合：同一回调方法只会被安装一次——
        // 不同 listener 子类可能沿父类解析到同一个声明处（如都落在 PhoneStateListener
        // 基类的空实现上），按声明类去重避免同一方法被叠加多层钩子；同一 listener 类
        // 多次注册（不同事件掩码）时新掩码涉及的方法仍会补装。热重载后模块实例重建，
        // 本集合随旧实例失效，新实例会对新回调类重新安装（旧 handle 由框架随旧模块卸载）。
        val listenHookedMethods = java.util.WeakHashMap<Class<*>, MutableSet<String>>()

        // 伪 CellLocation 构造：与 handleCellMethod 的 getCellLocation 分支同源——
        // cell_json 首小区的 lac/cid，缺失时按坐标派生 fallback
        fun buildFakeCellLocation(
            freshConfig: org.json.JSONObject,
            lat: Double,
            lng: Double
        ): Any? = try {
            val gsmCellLocationClass = XposedHelpers.findClass(
                "android.telephony.gsm.GsmCellLocation", classLoader
            )
            val fakeLocation = XposedHelpers.newInstance(gsmCellLocationClass)
            val cellArray = freshConfig.optJSONArray("cell_json")
            val lac: Int
            val cid: Int
            val cell = cellArray?.optJSONObject(0)
            if (cell != null) {
                lac = cellAreaCode(cell, fallbackAreaCode(lat, lng))
                cid = cellIdentityCode(cell, fallbackCellIdentity(lat, lng))
            } else {
                lac = fallbackAreaCode(lat, lng)
                cid = fallbackCellIdentity(lat, lng)
            }
            XposedHelpers.callMethod(fakeLocation, "setLacAndCid", lac, cid)
            fakeLocation
        } catch (e: Throwable) {
            XposedBridge.logOpenCellId("listen buildFakeCellLocation failed: $e")
            null
        }

        fun installListenCallbackHooks(
            listenerClass: Class<*>,
            needsCellInfo: Boolean,
            needsCellLocation: Boolean,
            needsServiceState: Boolean,
            needsSignalStrength: Boolean
        ) {
            val wants = arrayOf(
                "onCellInfoChanged" to needsCellInfo,
                "onCellLocationChanged" to needsCellLocation,
                "onServiceStateChanged" to needsServiceState,
                "onSignalStrengthsChanged" to needsSignalStrength
            )
            for ((methodName, needed) in wants) {
                if (!needed) continue
                // 子类未覆写回调方法时沿父类查找最近的非抽象声明（PhoneStateListener 基类的
                // 空实现兜底）；只挂最近声明处，避免基类钩子与子类钩子在 super 调用链上叠加
                var declaring: Class<*>? = listenerClass
                while (declaring != null) {
                    val found = declaring.declaredMethods.any {
                        it.name == methodName &&
                            !java.lang.reflect.Modifier.isAbstract(it.modifiers)
                    }
                    if (found) break
                    declaring = declaring.superclass
                }
                val targetClass = declaring ?: continue
                // 按解析后的声明类去重：两个 listener 子类都未覆写某回调时，它们会解析到
                // 同一个基类声明处——已装过就不再叠加钩子
                val installed = listenHookedMethods.getOrPut(targetClass) { mutableSetOf() }
                if (methodName in installed) continue
                try {
                    XposedHelpers.hookAllMethods(targetClass, methodName) { innerChain, _ ->
                        val freshConfig = readConfig() ?: return@hookAllMethods innerChain.proceed(
                            innerChain.args.toTypedArray()
                        )
                        if (!freshConfig.optBoolean("active", false)) {
                            return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                        }
                        // mock_cell=false 时透传真实回调值（B42-X2）：与 getAllCellInfo/
                        // getServiceState/registerTelephonyCallback 的透传语义一致，不注入伪数据。
                        // 钩子常驻 + freshConfig 门控：用户中途切换 mock_cell 时已注册 listener
                        // 的事件流即时跟随，无需应用重新 listen
                        if (!freshConfig.optBoolean("mock_cell", true)) {
                            return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                        }
                        val lat = freshConfig.optDouble("lat", 0.0)
                        val lng = freshConfig.optDouble("lng", 0.0)
                        val newArgs = innerChain.args.toTypedArray().clone()
                        if (newArgs.isNotEmpty()) {
                            val fake: Any? = when (methodName) {
                                "onCellInfoChanged" -> buildFakeCellInfoList(
                                    classLoader,
                                    lat,
                                    lng,
                                    freshConfig
                                )
                                "onCellLocationChanged" -> buildFakeCellLocation(
                                    freshConfig,
                                    lat,
                                    lng
                                )
                                "onServiceStateChanged" -> buildFakeServiceState(
                                    classLoader,
                                    freshConfig.optJSONArray("cell_json")
                                )
                                else -> buildFakeSignalStrength(classLoader, freshConfig)
                            }
                            if (fake != null) {
                                newArgs[0] = fake
                                XposedBridge.logOpenCellIdEvery(
                                    "listen:$methodName:injected",
                                    "listen $methodName injected fake (class=${targetClass.name})"
                                )
                            }
                        }
                        return@hookAllMethods innerChain.proceed(newArgs)
                    }
                    installed.add(methodName)
                    XposedBridge.logOpenCellId(
                        "listen installed persistent $methodName hook on ${targetClass.name}"
                    )
                } catch (e: Throwable) {
                    XposedBridge.logOpenCellId(
                        "listen install $methodName hook on ${targetClass.name} failed: $e"
                    )
                }
            }
        }
        XposedHelpers.hookMethod(
            "android.telephony.TelephonyManager", classLoader, "listen",
            "android.telephony.PhoneStateListener",
            Int::class.javaPrimitiveType!!
        ) { chain, method ->
            val config = readConfig()
            if (config == null) {
                XposedBridge.logOpenCellIdEvery(
                    "listen:config-null",
                    "TelephonyManager.listen skipped: config=null",
                    30_000L
                )
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            if (!config.optBoolean("active", false)) {
                XposedBridge.logOpenCellIdEvery(
                    "listen:inactive",
                    "TelephonyManager.listen skipped: active=false",
                    30_000L
                )
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            val listener =
                chain.args[0] ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            val originalEvents = chain.args[1] as Int
            val mockCell = config.optBoolean("mock_cell", true)
            val cellJsonCount = config.optJSONArray("cell_json")?.length() ?: 0
            val needsCellInfo = (originalEvents and 0x400) != 0
            val needsCellLocation = (originalEvents and 0x10) != 0
            val needsServiceState = (originalEvents and 0x1) != 0
            val needsSignalStrength = (originalEvents and 0x100) != 0
            if (!needsCellInfo && !needsCellLocation && !needsServiceState && !needsSignalStrength) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            XposedBridge.logOpenCellIdEvery(
                "listen:called:${listener.javaClass.name}:$originalEvents:$mockCell:$cellJsonCount",
                "TelephonyManager.listen called listener=${listener.javaClass.name} events=0x${
                    originalEvents.toString(
                        16
                    )
                } mockCell=$mockCell cellJsonCount=$cellJsonCount"
            )
            // F4 方案二：删除注册瞬间的一次性伪造派发（onCellLocationChanged/onCellInfoChanged/
            // onServiceStateChanged/onSignalStrengthsChanged）。系统在 listen 注册时对带掩码的
            // listener 立即 notifyNow 补发当前缓存值，经上面安装的持久改写钩子转为伪数据；
            // 手动派发会与 notifyNow 补发叠加成注册瞬间的双份初始回调（F2 残留），故不再保留。
            installListenCallbackHooks(
                listener.javaClass,
                needsCellInfo,
                needsCellLocation,
                needsServiceState,
                needsSignalStrength
            )
            // 事件掩码不再剥离（B42-F4）：与 registerTelephonyCallback 的持续改写模式对齐。
            // 剥离掩码会让系统端不再推送真实事件，但剥离后没有改写路径——应用注册的
            // LISTEN_CELL_INFO 等掩码被清后，后续基站变化一个都收不到，反而暴露异常。
            // 保留原始掩码让系统持续派发，派发路径上由上面的持久改写钩子替换成伪数据。
            return@hookMethod chain.proceed(chain.args.toTypedArray())
        }
        XposedBridge.logOpenCellId("Installed TelephonyManager.listen hook")
    } catch (e: Throwable) {
        XposedBridge.logOpenCellId("Install TelephonyManager.listen hook failed: $e")
    }

    // 4. TelephonyManager.requestCellInfoUpdate 异步刷新拦截 (Android 10+)
    try {
        XposedHelpers.hookAllMethods(
            XposedHelpers.findClass("android.telephony.TelephonyManager", classLoader),
            "requestCellInfoUpdate"
        ) { chain, method ->
            val config = readConfig()
            if (config == null) {
                XposedBridge.logOpenCellIdEvery(
                    "requestCellInfoUpdate:config-null",
                    "requestCellInfoUpdate skipped: config=null",
                    30_000L
                )
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            if (!config.optBoolean("active", false)) {
                XposedBridge.logOpenCellIdEvery(
                    "requestCellInfoUpdate:inactive",
                    "requestCellInfoUpdate skipped: active=false",
                    30_000L
                )
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            // 按参数类型定位 executor/callback（filterIsInstance），GMS≥21 的三参重载不再返回 null 吞掉（B42-F1）
            val executor = chain.args.filterIsInstance<java.util.concurrent.Executor>().firstOrNull()
                ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            val callback = chain.args.firstOrNull { arg ->
                arg != null && LocationHooker.hasTypeByName(arg.javaClass, "android.telephony.CellInfoCallback")
            } ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            XposedBridge.logOpenCellIdEvery(
                "requestCellInfoUpdate:called:${callback.javaClass.name}",
                "requestCellInfoUpdate called callback=${callback.javaClass.name} args=${chain.args.size}"
            )

            val mockCell = config.optBoolean("mock_cell", true)
            if (!mockCell) {
                // mock_cell=false 直接透传系统真实列表：与 :123-125 声明语义一致（B42-X1）
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            val lat = config.optDouble("lat", 0.0)
            val lng = config.optDouble("lng", 0.0)

            val fakeCells = buildFakeCellInfoList(classLoader, lat, lng, config)

            // 异步回调
            executor.execute {
                try {
                    XposedHelpers.callMethod(callback, "onCellInfo", fakeCells)
                    XposedBridge.logOpenCellId("requestCellInfoUpdate dispatched onCellInfo fakeCells=${fakeCells.size}")
                } catch (e: Throwable) {
                    XposedBridge.logOpenCellId("requestCellInfoUpdate onCellInfo failed: $e")
                }
            }
            return@hookAllMethods null
        }
        XposedBridge.logOpenCellId("Installed TelephonyManager.requestCellInfoUpdate hook")
    } catch (e: Throwable) {
        XposedBridge.logOpenCellId("Install TelephonyManager.requestCellInfoUpdate hook failed: $e")
    }

    // 5. TelephonyCallback 拦截 (Android 12+ / API 31+)
    // registerTelephonyCallback 替代了旧版 listen()，
    // 通过 TelephonyCallback.CellInfoListener 接收基站变化。
    // 需要 hook 注册过程，对每个 callback 实例的 onCellInfoChanged 进行拦截。
    try {
        XposedHelpers.hookAllMethods(
            XposedHelpers.findClass("android.telephony.TelephonyManager", classLoader),
            "registerTelephonyCallback"
        ) { chain, method ->
            val config = readConfig()
            if (config == null) {
                XposedBridge.logOpenCellIdEvery(
                    "registerTelephonyCallback:config-null",
                    "registerTelephonyCallback skipped: config=null",
                    30_000L
                )
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            if (!config.optBoolean("active", false)) {
                XposedBridge.logOpenCellIdEvery(
                    "registerTelephonyCallback:inactive",
                    "registerTelephonyCallback skipped: active=false",
                    30_000L
                )
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            // 找到 TelephonyCallback 实例参数
            val callback = chain.args.firstOrNull { arg ->
                arg != null && (arg.javaClass.interfaces.any { iface ->
                    iface.name.contains("TelephonyCallback")
                } || LocationHooker.hasTypeByName(
                    arg.javaClass,
                    "android.telephony.TelephonyCallback"
                ))
            }
            if (callback == null) {
                XposedBridge.logOpenCellId("registerTelephonyCallback called but callback not found args=${chain.args.map { it?.javaClass?.name }}")
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val callbackClass = callback.javaClass
            XposedBridge.logOpenCellIdEvery(
                "registerTelephonyCallback:called:${callbackClass.name}",
                "registerTelephonyCallback called callback=${callbackClass.name} interfaces=${callbackClass.interfaces.joinToString { it.name }}"
            )

            if (isTelephonyCallbackListener(
                    classLoader,
                    callback,
                    "CellInfoListener"
                )
            ) {
                XposedBridge.logOpenCellIdEvery(
                    "registerTelephonyCallback:CellInfoListener:${callbackClass.name}",
                    "registerTelephonyCallback installing CellInfoListener hook on ${callbackClass.name}",
                    60_000L
                )
                XposedHelpers.hookAllMethods(
                    callbackClass,
                    "onCellInfoChanged"
                ) { innerChain, _ ->
                    val freshConfig = readConfig() ?: return@hookAllMethods innerChain.proceed(
                        innerChain.args.toTypedArray()
                    )
                    if (!freshConfig.optBoolean(
                            "active",
                            false
                        )
                    ) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    // mock_cell=false 时透传真实基站列表（B42-X2）：与 getAllCellInfo/listen 的
                    // 透传语义一致，不再无条件替换成伪基站
                    if (!freshConfig.optBoolean(
                            "mock_cell",
                            true
                        )
                    ) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    val lat = freshConfig.optDouble("lat", 0.0)
                    val lng = freshConfig.optDouble("lng", 0.0)
                    val fakeCells = buildFakeCellInfoList(
                        classLoader,
                        lat,
                        lng,
                        freshConfig
                    )
                    val newArgs = innerChain.args.toTypedArray().clone()
                    if (newArgs.isNotEmpty()) {
                        newArgs[0] = fakeCells
                    }
                    XposedBridge.logOpenCellId("TelephonyCallback.onCellInfoChanged injected fakeCells=${fakeCells.size}")
                    return@hookAllMethods innerChain.proceed(newArgs)
                }
            }

            if (isTelephonyCallbackListener(
                    classLoader,
                    callback,
                    "ServiceStateListener"
                )
            ) {
                XposedBridge.logOpenCellIdEvery(
                    "registerTelephonyCallback:ServiceStateListener:${callbackClass.name}",
                    "registerTelephonyCallback installing ServiceStateListener hook on ${callbackClass.name}",
                    60_000L
                )
                XposedHelpers.hookAllMethods(
                    callbackClass,
                    "onServiceStateChanged"
                ) { innerChain, _ ->
                    val freshConfig = readConfig() ?: return@hookAllMethods innerChain.proceed(
                        innerChain.args.toTypedArray()
                    )
                    if (!freshConfig.optBoolean(
                            "active",
                            false
                        )
                    ) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    // mock_cell=false 时透传真实 ServiceState（B42-X2）：不注入伪数据
                    if (!freshConfig.optBoolean(
                            "mock_cell",
                            true
                        )
                    ) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    val fakeState = buildFakeServiceState(
                        classLoader,
                        freshConfig.optJSONArray("cell_json")
                    )
                    val newArgs = innerChain.args.toTypedArray().clone()
                    if (fakeState != null && newArgs.isNotEmpty()) {
                        newArgs[0] = fakeState
                        XposedBridge.logOpenCellId("TelephonyCallback.onServiceStateChanged injected fake ServiceState")
                    }
                    return@hookAllMethods innerChain.proceed(newArgs)
                }
            }

            if (isTelephonyCallbackListener(
                    classLoader,
                    callback,
                    "SignalStrengthsListener"
                )
            ) {
                XposedBridge.logOpenCellIdEvery(
                    "registerTelephonyCallback:SignalStrengthsListener:${callbackClass.name}",
                    "registerTelephonyCallback installing SignalStrengthsListener hook on ${callbackClass.name}",
                    60_000L
                )
                XposedHelpers.hookAllMethods(
                    callbackClass,
                    "onSignalStrengthsChanged"
                ) { innerChain, _ ->
                    val freshConfig = readConfig() ?: return@hookAllMethods innerChain.proceed(
                        innerChain.args.toTypedArray()
                    )
                    if (!freshConfig.optBoolean(
                            "active",
                            false
                        )
                    ) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    // mock_cell=false 时透传真实信号强度（B42-X2）：不注入伪数据
                    if (!freshConfig.optBoolean(
                            "mock_cell",
                            true
                        )
                    ) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    val fakeSignal = buildFakeSignalStrength(classLoader, freshConfig)
                    val newArgs = innerChain.args.toTypedArray().clone()
                    if (fakeSignal != null && newArgs.isNotEmpty()) {
                        newArgs[0] = fakeSignal
                        XposedBridge.logOpenCellId("TelephonyCallback.onSignalStrengthsChanged injected fake SignalStrength")
                    }
                    return@hookAllMethods innerChain.proceed(newArgs)
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
        XposedBridge.logOpenCellId("Installed TelephonyManager.registerTelephonyCallback hook")
    } catch (e: Throwable) {
        XposedBridge.logOpenCellId("Install TelephonyManager.registerTelephonyCallback hook failed: $e")
    }

    XposedBridge.logOpenCellId("Cell environment hooks installed")
}
