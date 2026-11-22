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
import org.json.JSONObject
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * 伪造 ServiceState / SignalStrength / CellIdentity。
 */

/**
 * operator 数值串统一构造（F5 同源化）：getNetworkOperator / getNetworkOperatorName /
 * buildFakeServiceState 一律由 cell_json 首小区的 mcc/mnc 经同一格式生成，杜绝三处各写一份。
 */
internal fun LocationHooker.operatorNumericFor(cell: org.json.JSONObject): String {
    val mcc = positiveJsonInt(cell, "mcc", default = 460)
    val mnc = positiveJsonInt(cell, "mnc", "net", default = 0)
    return String.format(java.util.Locale.US, "%d%02d", mcc, mnc)
}

/**
 * 运营商名映射统一入口（F5 同源化）：按 operator 数值串末两位派生，与
 * getNetworkOperator / getNetworkOperatorName / ServiceState.operatorName 三处共用。
 * mnc≥100 时（如 460101→"01"）三个 API 得出同一个名称，不再互相矛盾。
 */
internal fun LocationHooker.operatorNameFor(operator: String): String =
    when (operator.takeLast(2).toIntOrNull() ?: 0) {
        1, 6, 9 -> "中国联通"
        3, 5, 11 -> "中国电信"
        else -> "中国移动"
    }

internal fun LocationHooker.buildFakeServiceState(
    classLoader: ClassLoader,
    cellArray: org.json.JSONArray?
): Any? {
    XposedBridge.logOpenCellIdEvery(
        "buildFakeServiceState:called:${cellArray?.length() ?: 0}",
        "buildFakeServiceState called cellJsonCount=${cellArray?.length() ?: 0}"
    )
    return try {
        val clazz = XposedHelpers.findClass("android.telephony.ServiceState", classLoader)
        val state = XposedHelpers.newInstance(clazz)
        val cell =
            if (cellArray != null && cellArray.length() > 0) cellArray.optJSONObject(0) else null
        val operator = if (cell != null) {
            operatorNumericFor(cell)
        } else {
            "46000"
        }
        val operatorName = operatorNameFor(operator)

        try {
            XposedHelpers.callMethod(state, "setState", 0)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.callMethod(state, "setVoiceRegState", 0)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.callMethod(state, "setDataRegState", 0)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.callMethod(
                state,
                "setOperatorName",
                operatorName,
                operatorName,
                operator
            )
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(state, "mVoiceRegState", 0)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(state, "mDataRegState", 0)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(state, "mVoiceOperatorAlphaLong", operatorName)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(state, "mVoiceOperatorAlphaShort", operatorName)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(state, "mVoiceOperatorNumeric", operator)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(state, "mDataOperatorAlphaLong", operatorName)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(state, "mDataOperatorAlphaShort", operatorName)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(state, "mDataOperatorNumeric", operator)
        } catch (_: Throwable) {
        }
        XposedBridge.logOpenCellIdEvery(
            "buildFakeServiceState:success:$operator:$operatorName",
            "buildFakeServiceState success operator=$operator operatorName=$operatorName"
        )
        state
    } catch (e: Throwable) {
        XposedBridge.logOpenCellId("buildFakeServiceState failed", e)
        null
    }
}

internal fun LocationHooker.buildFakeSignalStrength(
    classLoader: ClassLoader,
    config: org.json.JSONObject?
): Any? {
    val cellCount = config?.optJSONArray("cell_json")?.length() ?: 0
    XposedBridge.logOpenCellIdEvery(
        "buildFakeSignalStrength:called:$cellCount",
        "buildFakeSignalStrength called cellJsonCount=$cellCount"
    )
    return try {
        val clazz = XposedHelpers.findClass("android.telephony.SignalStrength", classLoader)
        val signalStrength = XposedHelpers.newInstance(clazz)
        val dbm = signalDbm(firstCell(config) ?: org.json.JSONObject(), 0)
        val lteSignalClass =
            XposedHelpers.findClass("android.telephony.CellSignalStrengthLte", classLoader)
        val lteSignal = XposedHelpers.newInstance(lteSignalClass)
        try {
            XposedHelpers.setIntField(lteSignal, "mRsrp", dbm)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(lteSignal, "mRsrq", -10)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(lteSignal, "mRssnr", 300)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(lteSignal, "mSignalStrength", dbm + 113)
        } catch (_: Throwable) {
        }
        // mLte 的 mLevel：getLevel() 委托给 primary CellSignalStrengthLte，
        // 不写 mLevel 时恒返回 0（无信号），与 getDbm() 自相矛盾（B42-F1）；
        // 阈值走共用 levelFor（单点，AOSP RSRP 默认表）
        try {
            XposedHelpers.callMethod(lteSignal, "updateLevel")
        } catch (_: Throwable) {
            try {
                XposedHelpers.setIntField(lteSignal, "mLevel", levelFor("LTE", dbm))
            } catch (_: Throwable) {
            }
        }
        try {
            XposedHelpers.setObjectField(signalStrength, "mLte", lteSignal)
        } catch (_: Throwable) {
        }
        // pre-Q（API<29）扁平字段：老版本 getLevel/getDbm 直接读这些而不是 mLte（B42-F2）
        try {
            XposedHelpers.setIntField(signalStrength, "mLteRsrp", dbm)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(signalStrength, "mLteRsrq", -10)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(signalStrength, "mLteRssnr", 300)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(signalStrength, "mGsmSignalStrength", ((dbm + 113) / 2).coerceIn(0, 31))
        } catch (_: Throwable) {
        }
        // O 及以下（API<28）：isGsm 决定走 GSM 还是 CDMA 分支
        try {
            XposedHelpers.setBooleanField(signalStrength, "mIsGsm", true)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setBooleanField(signalStrength, "isGsm", true)
        } catch (_: Throwable) {
        }
        // mCellSignalStrengths 死写入已删除（B42-F14）：Q+ 用 mPrime/primary 派生，
        // 写这个列表对任何公开 API 都不可达，反而可能在 OEM ROM 上因字段不存在抛异常
        try {
            XposedHelpers.setBooleanField(signalStrength, "mLteAsPrimaryInNrNsa", true)
        } catch (_: Throwable) {
        }
        XposedBridge.logOpenCellIdEvery(
            "buildFakeSignalStrength:success:$dbm",
            "buildFakeSignalStrength success dbm=$dbm"
        )
        signalStrength
    } catch (e: Throwable) {
        XposedBridge.logOpenCellId("buildFakeSignalStrength failed", e)
        null
    }
}

/**
 * 构造 CellIdentity 派生类，完整兼容 Android 9 ~ Android 14+。
 * 按以下优先级尝试：
 *   1. 各 Android 版本已知的有参构造器（最优，字段由构造器写入；构造器元数取自 cellTypeInfo 共享表）
 *   2. sun.misc.Unsafe.allocateInstance + 反射写字段
 *      （字段初始值为 0 而非 MAX_VALUE，避免 JIT 内联问题；字段名/kind/slot 取自共享表）
 *   3. 最小参数构造器 + 默认值填充（最后手段；字段写入同上，取自共享表）
 *
 * 制式映射单点收口（B42-F10）：typeInt、per-RAT identity 字段名与各版本构造器元数全部来自
 * CellInfoListBuilder.cellTypeInfo / cellIdentityFieldSpecs，本文件不再维护本地 when(type) 表，
 * 新增 radio 类型时两文件必然同步。未知 type 记日志（logOpenCellId）并按 LTE 行兜底，绝不静默。
 */
internal fun LocationHooker.constructCellIdentityByType(
    type: String,
    clazz: Class<*>,
    mcc: Int, mccStr: String,
    mnc: Int, mncStr: String,
    tacOrLac: Int, ciOrCid: Int, pci: Int,
    /** NR 身份：cell_json 的 nci（>0 时用作 NCI）；fallback 才用 ciOrCid（B10-X1） */
    nciValue: Long = 0L,
    /** CDMA 身份（B10-X2）：networkId/systemId/basestationId 来自 cell_json，非 CDMA 类型不使用 */
    networkId: Int = 0,
    systemId: Int = 0,
    basestationId: Int = 0
): Any {
    // NR 的 NCI：优先 nci 字段（Long），否则回退 ciOrCid
    val effectiveNci = if (nciValue > 0) nciValue else ciOrCid.toLong()
    val ctors = clazz.declaredConstructors.onEach { it.isAccessible = true }

    // 按参数个数匹配构造器，调用失败则返回 null
    fun tryNewInstance(vararg args: Any?): Any? = ctors
        .firstOrNull { it.parameterCount == args.size }
        ?.runCatching { newInstance(*args) }
        ?.getOrNull()

    // 阶段一：按各版本有参构造器的参数个数尝试（元数取自 cellTypeInfo 共享表，B42-F10）。
    // 具体实参顺序与 AOSP 各版本构造器一一对应（见下方 stageOneArgsFor 的实参表），
    // 匹配失败（版本没有该元数的构造器）时返回 null 落到下一元数。
    if (cellTypeInfoOrNull(type) == null) {
        XposedBridge.logOpenCellId(
            "[LocationSpoofer][CellMock] constructCellIdentityByType: unknown cell type '$type'," +
                " falling back to LTE mapping (known: GSM/WCDMA/UMTS/NR/CDMA/LTE)"
        )
    }
    val effectiveType = if (cellTypeInfoOrNull(type) != null) type else "LTE"
    val arities = cellTypeInfo(effectiveType).ctorArityCandidates

    fun stageOneArgsFor(arity: Int): Array<Any?>? {
        return when (effectiveType) {
            "LTE" -> when (arity) {
                // API 28: (mcc, mnc, ci, pci, tac)
                5 -> arrayOf(mcc, mnc, ciOrCid, pci, tacOrLac)
                // API 29: (ci, pci, tac, earfcn, bandwidth, mccStr, mncStr, alphaLong, alphaShort)
                9 -> arrayOf(ciOrCid, pci, tacOrLac, 0, 0, mccStr, mncStr, "", "")
                // API 30+: (ci, pci, tac, earfcn, bands, bandwidth, mccStr, mncStr, alphaLong, alphaShort, plmns, csg)
                12 -> arrayOf(
                    ciOrCid, pci, tacOrLac, 0, IntArray(0), 0,
                    mccStr, mncStr, "", "", emptyList<Any>(), null
                )
                else -> null
            }
            "GSM" -> when (arity) {
                // API 28: (mcc, mnc, lac, cid)
                4 -> arrayOf(mcc, mnc, tacOrLac, ciOrCid)
                // API 28 变体: (mcc, mnc, lac, cid, arfcn, bsic)
                6 -> arrayOf(mcc, mnc, tacOrLac, ciOrCid, 0, 0)
                // API 29: (lac, cid, arfcn, bsic, mccStr, mncStr, alphaLong, alphaShort)
                8 -> arrayOf(tacOrLac, ciOrCid, 0, 0, mccStr, mncStr, "", "")
                // API 30+: (lac, cid, arfcn, bsic, mccStr, mncStr, alphaLong, alphaShort, plmns, csg)
                10 -> arrayOf(
                    tacOrLac, ciOrCid, 0, 0, mccStr, mncStr, "", "",
                    emptyList<Any>(), null
                )
                else -> null
            }
            "WCDMA", "UMTS" -> when (arity) {
                // API 28: (mcc, mnc, lac, cid, psc, uarfcn)
                6 -> arrayOf(mcc, mnc, tacOrLac, ciOrCid, pci, 0)
                // API 29: (lac, cid, psc, uarfcn, mccStr, mncStr, alphaLong, alphaShort)
                8 -> arrayOf(tacOrLac, ciOrCid, pci, 0, mccStr, mncStr, "", "")
                // API 30+: (lac, cid, psc, uarfcn, mccStr, mncStr, alphaLong, alphaShort, plmns, csg)
                10 -> arrayOf(
                    tacOrLac, ciOrCid, pci, 0, mccStr, mncStr, "", "",
                    emptyList<Any>(), null
                )
                else -> null
            }
            "NR" -> when (arity) {
                // API 29: (pci, tac, nrArfcn, mccStr, mncStr, nci, alphaLong, alphaShort)
                8 -> arrayOf(pci, tacOrLac, 0, mccStr, mncStr, effectiveNci, "", "")
                // API 30+: (pci, tac, nrArfcn, bands, mccStr, mncStr, nci, alphaLong, alphaShort, plmns)
                10 -> arrayOf(
                    pci, tacOrLac, 0, IntArray(0), mccStr, mncStr, effectiveNci,
                    "", "", emptyList<Any>()
                )
                else -> null
            }
            "CDMA" -> when (arity) {
                // API 26-27: (networkId, systemId, basestationId)
                3 -> arrayOf(networkId, systemId, basestationId)
                // API 28: (networkId, systemId, basestationId, pci)
                4 -> arrayOf(networkId, systemId, basestationId, pci)
                // API 28~Q: (nid, sid, bid, pci, mccStr, mncStr, alphaLong, alphaShort)
                8 -> arrayOf(networkId, systemId, basestationId, pci, mccStr, mncStr, "", "")
                // API 30+: (nid, sid, bid, pci, mccStr, mncStr, alphaLong, alphaShort, plmns)
                9 -> arrayOf(
                    networkId, systemId, basestationId, pci, mccStr, mncStr, "", "",
                    emptyList<Any>()
                )
                else -> null
            }
            else -> null
        }
    }

    val identity: Any? = arities.firstNotNullOfOrNull { arity ->
        stageOneArgsFor(arity)?.let { args -> tryNewInstance(*args) }
    }
    if (identity == null) {
        XposedBridge.logOpenCellId(
            "[LocationSpoofer][CellMock] stage-1 ctor match failed for $effectiveType" +
                " (arities=$arities on ${clazz.name}); falling back to field-write stages"
        )
    }

    val arraySetClass = XposedHelpers.findClassIfExists("android.util.ArraySet", clazz.classLoader)
    val emptyPlmnSet: Any = if (arraySetClass != null) {
        try {
            XposedHelpers.newInstance(arraySetClass)
        } catch (_: Throwable) {
            java.util.Collections.emptySet<String>()
        }
    } else {
        java.util.Collections.emptySet<String>()
    }

    fun sanitizeCellIdentity(target: Any) {
        try {
            val plmns = XposedHelpers.getObjectField(target, "mAdditionalPlmns")
            if (plmns == null) {
                XposedHelpers.setObjectField(target, "mAdditionalPlmns", emptyPlmnSet)
            }
        } catch (_: Throwable) {
            try {
                XposedHelpers.setObjectField(target, "mAdditionalPlmns", emptyPlmnSet)
            } catch (_: Throwable) {}
        }
        try {
            if (XposedHelpers.getObjectField(target, "mAlphaLong") == null) {
                XposedHelpers.setObjectField(target, "mAlphaLong", "")
            }
        } catch (_: Throwable) {}
        try {
            if (XposedHelpers.getObjectField(target, "mAlphaShort") == null) {
                XposedHelpers.setObjectField(target, "mAlphaShort", "")
            }
        } catch (_: Throwable) {}
    }

    if (identity != null) {
        sanitizeCellIdentity(identity)
        return identity
    }

    // 阶段二：Unsafe.allocateInstance + 反射写字段
    // 字段初始值为 0（非 MAX_VALUE），避免 JIT 内联问题
    try {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val obj = allocate.invoke(unsafe, clazz) as Any

        // 设置类型标识（CellIdentity.mType；typeInt 取自 cellTypeInfo 共享表，B42-F10）
        val typeInt = cellTypeInfo(effectiveType).typeInt
        try {
            XposedHelpers.setIntField(obj, "mType", typeInt)
        } catch (_: Throwable) {
        }
        // MCC/MNC（Int 版 Android 9，String 版 Android 10+）
        try {
            XposedHelpers.setIntField(obj, "mMcc", mcc)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setIntField(obj, "mMnc", mnc)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(obj, "mMccStr", mccStr)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(obj, "mMncStr", mncStr)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(obj, "mAlphaLong", "")
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.setObjectField(obj, "mAlphaShort", "")
        } catch (_: Throwable) {
        }

        // per-RAT 字段写入（B42-F10）：全部从 cellTypeInfo 共享表取字段名/kind/slot，
        // 本文件不再维护本地 when(type) 表——新增 radio 类型只改 CellInfoListBuilder。
        for (spec in cellTypeInfo(effectiveType).identityWrites) {
            val value: Any? = when (spec.slot) {
                CellIdentityValueSlot.PRIMARY -> ciOrCid
                CellIdentityValueSlot.AREA -> tacOrLac
                CellIdentityValueSlot.PCI -> pci
                CellIdentityValueSlot.NCI_LONG -> effectiveNci
                CellIdentityValueSlot.CDMA_NID -> networkId
                CellIdentityValueSlot.CDMA_SID -> systemId
                CellIdentityValueSlot.CDMA_BID -> basestationId
                null -> IntArray(0) // mBands：空数组占位，避免 bands 为 null 触发框架 NPE
            }
            try {
                when (spec.kind) {
                    CellIdentityWriteKind.INT -> XposedHelpers.setIntField(obj, spec.name, value as Int)
                    CellIdentityWriteKind.LONG -> XposedHelpers.setLongField(obj, spec.name, value as Long)
                    CellIdentityWriteKind.OBJECT -> XposedHelpers.setObjectField(obj, spec.name, value)
                }
            } catch (_: Throwable) {
                // 单字段缺失（如 CellIdentityLte 无 mNci）：版本差异，跳过该字段
            }
        }
        XposedBridge.log("[LocationSpoofer][CellMock] Unsafe.allocateInstance succeeded for $type: CI=$ciOrCid, TAC=$tacOrLac")
        sanitizeCellIdentity(obj)
        return obj
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer][CellMock] Unsafe failed for $type: $e")
    }

    /** 缺省参数兜底（阶段三 0 元缺省构造器用）：与原 minCtor safeArgs 逻辑一致 */
    fun defaultCtorArgFor(t: Class<*>): Any? = when {
        t == Int::class.javaPrimitiveType -> 0
        t == Long::class.javaPrimitiveType -> 0L
        t == Boolean::class.javaPrimitiveType -> false
        t == Float::class.javaPrimitiveType -> 0f
        t == Double::class.javaPrimitiveType -> 0.0
        t == IntArray::class.java -> IntArray(0)
        t == Collection::class.java || t.isAssignableFrom(java.util.ArrayList::class.java) -> emptyList<Any>()
        else -> null
    }
    // 阶段三：最小参数构造器 + 安全默认值填充（绝对保底）
    // 保底元数也取自共享表（B42-F10）：先按本制式已知构造器元数找最小者（与阶段一同一套
    // 实参——构造器校验不会拒绝全 0），无命中才退 0 元缺省构造器，避免误配任意小元数 ctor。
    val knownArity = cellTypeInfo(effectiveType).ctorArityCandidates.minOrNull()
    val minCtor = knownArity?.let { want ->
        ctors.firstOrNull { it.parameterCount == want }
    } ?: ctors.minByOrNull { it.parameterCount }
        ?: throw IllegalStateException("No constructors for ${clazz.name}")
    val defaultArgs: Array<Any?> =
        minCtor.parameterTypes.map { t -> defaultCtorArgFor(t) }.toTypedArray()
    val safeArgs: Array<Any?> =
        if (knownArity != null && minCtor.parameterCount == knownArity) {
            stageOneArgsFor(knownArity) ?: defaultArgs
        } else {
            defaultArgs
        }
    val fallbackObj = try {
        minCtor.newInstance(*safeArgs)
    } catch (e: Throwable) {
        throw IllegalStateException("Cannot construct ${clazz.name}: $e")
    }
    // 写字段（B42-F10）：per-RAT 字段从 cellTypeInfo 共享表取，本文件无本地 when(type) 表
    try {
        XposedHelpers.setIntField(fallbackObj, "mMcc", mcc)
    } catch (_: Throwable) {
    }
    try {
        XposedHelpers.setIntField(fallbackObj, "mMnc", mnc)
    } catch (_: Throwable) {
    }
    try {
        XposedHelpers.setObjectField(fallbackObj, "mMccStr", mccStr)
    } catch (_: Throwable) {
    }
    try {
        XposedHelpers.setObjectField(fallbackObj, "mMncStr", mncStr)
    } catch (_: Throwable) {
    }
    for (spec in cellTypeInfo(effectiveType).identityWrites) {
        val value: Any? = when (spec.slot) {
            CellIdentityValueSlot.PRIMARY -> ciOrCid
            CellIdentityValueSlot.AREA -> tacOrLac
            CellIdentityValueSlot.PCI -> pci
            CellIdentityValueSlot.NCI_LONG -> effectiveNci
            CellIdentityValueSlot.CDMA_NID -> networkId
            CellIdentityValueSlot.CDMA_SID -> systemId
            CellIdentityValueSlot.CDMA_BID -> basestationId
            null -> IntArray(0) // mBands：空数组占位
        }
        try {
            when (spec.kind) {
                CellIdentityWriteKind.INT -> XposedHelpers.setIntField(fallbackObj, spec.name, value as Int)
                CellIdentityWriteKind.LONG -> XposedHelpers.setLongField(fallbackObj, spec.name, value as Long)
                CellIdentityWriteKind.OBJECT -> XposedHelpers.setObjectField(fallbackObj, spec.name, value)
            }
        } catch (_: Throwable) {
            // 单字段缺失：版本差异，跳过
        }
    }
    XposedBridge.log("[LocationSpoofer][CellMock] MinCtor fallback used for $type identity")
    sanitizeCellIdentity(fallbackObj)
    return fallbackObj
}
