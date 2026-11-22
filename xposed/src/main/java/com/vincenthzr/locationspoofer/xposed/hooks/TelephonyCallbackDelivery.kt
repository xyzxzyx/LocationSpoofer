package com.vincenthzr.locationspoofer.xposed.hooks

import android.os.Bundle
import android.os.IInterface
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.hooks.network.buildFakeCellInfoList
import com.vincenthzr.locationspoofer.xposed.hooks.network.constructCellIdentityByType
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/** Transform only the recipient's final callback, after TelephonyRegistry's permission checks. */
internal class TelephonyCallbackDelivery(
    private val module: LocationHooker,
    private val loader: ClassLoader
) : AutoCloseable {
    private val registries = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val callbackClasses = mutableSetOf<Class<*>>()
    private val handles = mutableListOf<XposedInterface.HookHandle>()
    @Volatile private var live = true

    fun install(registry: Class<*>) {
        try {
            registry.getDeclaredField("mRecords") // Probe before changing any delivery.
        } catch (error: Throwable) {
            close()
            HookStatus.error("TelephonyRegistry/recipient-delivery", error)
            return
        }
        // R1-35：逐方法 runCatching + 失败清单，单点失败不推翻安装——此前任何一步抛出
        // 都会走 catch(close()) 把整条交付链卸载，且 hookSystemTelephonyRegistry 不会重试。
        val failures = mutableListOf<String>()
        for (name in registry.declaredMethods.filter { it.name.startsWith("listen") }.map { it.name }.distinct()) {
            runCatching {
                handles += XposedHelpers.hookAllMethods(registry, name) { chain, _ ->
                    if (live) {
                        chain.thisObject?.let { registries[it] = true }
                        chain.args.filterNotNull().firstOrNull {
                            LocationHooker.hasTypeByName(it.javaClass, "com.android.internal.telephony.IPhoneStateListener")
                        }?.let { callback ->
                            runCatching { hookCallback(callback.javaClass) }.onFailure {
                                HookStatus.error("TelephonyRegistry/callback", it)
                            }
                        }
                    }
                    chain.proceed(chain.args.toTypedArray())
                }
            }.onFailure {
                failures += "listen-hook:$name"
                HookStatus.error("TelephonyRegistry/listen:$name", it)
            }
        }
        // This includes notifyNow, subscriber updates, and cached user/subscription updates.
        // Keep callback calls from being inlined past the recipient-level hook.
        // R1-35：不再用 check 一票否决——单个方法 deoptimize 失败只记入失败清单，
        // 其余方法照常去优化，recipient 级改写链保持有效；清单经 HookStatus.errors
        // 落盘到状态页（system_server 已 HookStatus.begin）。
        registry.declaredMethods.filter { !Modifier.isAbstract(it.modifiers) && !Modifier.isNative(it.modifiers) }
            .forEach { method ->
                val ok = runCatching { module.deoptimize(method) }.getOrDefault(false)
                if (!ok) failures += "deoptimize:${method.name}"
            }
        if (failures.isNotEmpty()) {
            HookStatus.error(
                "TelephonyRegistry/recipient-delivery",
                IllegalStateException("Partial install failures: ${failures.joinToString("; ")}")
            )
        }
    }

    @Synchronized private fun hookCallback(type: Class<*>) {
        if (!live || !callbackClasses.add(type)) return
        for (name in listOf("onCellInfoChanged", "onCellLocationChanged")) {
            handles += XposedHelpers.hookAllMethods(type, name) { chain, method ->
                val args = chain.args.toTypedArray()
                if (live) {
                    try {
                        val recipient = recipient(chain.thisObject)
                        val config = module.readConfig()
                        if (recipient != null && config != null && SystemHookUtils.isTargetCaller(
                                recipient.registry, recipient.pkg, config, recipient.uid)) {
                            val mockCell = config.optBoolean("mock_cell", true)
                            val cells = if (mockCell) {
                                module.buildFakeCellInfoList(loader, config.optDouble("lat"), config.optDouble("lng"), config)
                            } else arrayListOf()
                            if (name == "onCellInfoChanged") args[0] = cells
                            else {
                                val identity = cells.firstOrNull()?.let { XposedHelpers.callMethod(it, "getCellIdentity") }
                                val parameter = method.parameterTypes[0]
                                args[0] = when {
                                    // mock_cell=false（B41-F1 fail-closed）：不透传真实基站，也不能给
                                    // null/空 Bundle——"GPS 有效却查无基站"本身可被风控检测。对齐
                                    // SystemTelephonyServiceHooker.getCellLocation 的 -1 哨兵语义
                                    // （"未知/无基站"），真实基站矛盾由系统侧按 isTarget 门控抑制。
                                    parameter == Bundle::class.java -> Bundle().also { bundle ->
                                        if (identity != null) {
                                            identity.let { XposedHelpers.callMethod(it, "asCellLocation") }?.let {
                                                XposedHelpers.callMethod(it, "fillInNotifierBundle", bundle)
                                            }
                                        } else {
                                            bundle.putInt("lac", -1)
                                            bundle.putInt("cid", -1)
                                            bundle.putInt("psc", -1)
                                        }
                                    }
                                    parameter.name == "android.telephony.CellLocation" -> identity?.let {
                                        XposedHelpers.callMethod(it, "asCellLocation")
                                    } ?: cellLocationSentinel()
                                    // CellIdentity 形参（API 30+ 直传身份对象）：同样用 -1 哨兵而非 null
                                    else -> identity ?: cellIdentitySentinel()
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        XposedBridge.logOpenCellIdEvery("cell-recipient", "Cell callback transform failed: $error", 10000L)
                    }
                }
                chain.proceed(args)
            }
        }
    }

    private data class Recipient(val registry: Any, val uid: Int, val pkg: String?)

    /**
     * mock_cell=false 且无法从伪造列表取身份时的哨兵（R1-35）：
     * 对齐 SystemTelephonyServiceHooker.getCellLocation 的 fail-closed 语义——
     * GsmCellLocation lac/cid=-1（Android 约定的"未知/无基站信息"），绝不放行真实基站，
     * 也不返回 null 让 recipient 收到"GPS 在伪造城市、却查无基站"的可检测异常。
     */
    private fun cellLocationSentinel(): Any? = runCatching {
        val gsm = XposedHelpers.newInstance(
            XposedHelpers.findClass("android.telephony.gsm.GsmCellLocation", loader)
        )
        XposedHelpers.callMethod(gsm, "setLacAndCid", -1, -1)
        gsm
    }.getOrNull()

    /** CellIdentity 形参（API 30+）的 -1 哨兵：优先 CellIdentityGsm(lac=-1, cid=-1)，构造失败退 null。 */
    private fun cellIdentitySentinel(): Any? {
        val gsmIdentityClass = XposedHelpers.findClassIfExists("android.telephony.CellIdentityGsm", loader)
            ?: XposedHelpers.findClassIfExists("android.telephony.CellIdentityGsm", null) ?: return null
        return runCatching {
            // 与 SystemTelephonyServiceHooker.getCellLocation 的 CellIdentity 分支同款：
            // 460/"460"/0/"00" + lac/cid=-1（构造器校验会映射为 CellInfo.UNAVAILABLE）
            module.constructCellIdentityByType(
                "GSM", gsmIdentityClass,
                mcc = 460, mccStr = "460", mnc = 0, mncStr = "00",
                tacOrLac = -1, ciOrCid = -1, pci = 0
            )
        }.getOrNull()
    }

    private fun recipient(callback: Any?): Recipient? {
        val binder = (callback as? IInterface)?.asBinder() ?: return null
        val snapshot = synchronized(registries) { registries.keys.toList() }
        for (registry in snapshot) {
            val records = XposedHelpers.getObjectField(registry, "mRecords") as? Collection<*> ?: continue
            synchronized(records) {
                for (record in records.filterNotNull()) {
                    val registered = XposedHelpers.getObjectField(record, "callback") as? IInterface ?: continue
                    if (registered.asBinder() == binder) {
                        return Recipient(registry, XposedHelpers.getIntField(record, "callerUid"),
                            XposedHelpers.getObjectField(record, "callingPackage") as? String)
                    }
                }
            }
        }
        // Deregistration and binder death are owned by the framework; no stale local target cache.
        return null
    }

    @Synchronized override fun close() {
        live = false
        handles.asReversed().forEach { runCatching { it.unhook() } }
        handles.clear()
        callbackClasses.clear()
        registries.clear()
    }
}
