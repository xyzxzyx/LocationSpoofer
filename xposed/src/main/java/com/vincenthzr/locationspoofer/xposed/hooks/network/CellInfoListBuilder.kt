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
 * 根据经纬度构造伪基站列表（CellInfo），及相关辅助函数。
 */
internal fun LocationHooker.buildFakeCellInfoList(
    classLoader: ClassLoader, lat: Double, lng: Double, config: org.json.JSONObject?
): java.util.ArrayList<Any> {
    val result = java.util.ArrayList<Any>()

    val cellArray = config?.optJSONArray("cell_json")
    XposedBridge.logOpenCellIdEvery(
        "buildFakeCellInfoList:called:${cellArray?.length() ?: 0}",
        "buildFakeCellInfoList called cellJsonCount=${cellArray?.length() ?: 0}"
    )
    if (cellArray != null && cellArray.length() > 0) {
        var hasLteOrNr = false
        var gsmCount = 0
        var wcdmaCount = 0
        var lteCount = 0
        var nrCount = 0
        var firstSummary: String? = null
        for (i in 0 until cellArray.length()) {
            try {
                val obj = cellArray.getJSONObject(i)
                val type =
                    normalizeCellType(obj.optString("type", obj.optString("radio", "LTE")))
                val isRegistered = obj.optBoolean("isRegistered", i == 0)
                if (type == "LTE" || type == "NR") {
                    hasLteOrNr = true
                }
                when (type) {
                    "GSM" -> gsmCount++
                    "WCDMA" -> wcdmaCount++
                    "NR" -> nrCount++
                    else -> lteCount++
                }

                val mcc = positiveJsonInt(obj, "mcc", default = 460)
                val mnc = positiveJsonInt(obj, "mnc", "net", default = 0)
                val tacOrLac = cellAreaCode(obj, 10000)
                val ciOrCid = cellIdentityCode(obj, 100000)
                // NR 身份优先读 nci（>0 时作为 NR NCI，36 位 Long 才装得下）；fallback 才用 ciOrCid（B10-X1）
                val nciValue = obj.optLong("nci", 0L)
                val pci = positiveJsonInt(
                    obj,
                    "pci",
                    "psc",
                    default = (ciOrCid % 504).coerceIn(0, 503)
                )
                val dbm = signalDbm(obj, i)
                if (firstSummary == null) {
                    firstSummary =
                        "$type/$mcc-$mnc area=$tacOrLac identity=$ciOrCid dbm=$dbm registered=$isRegistered"
                }
                if (LocationHooker.VERBOSE_CELL_BUILD_LOGS) {
                    XposedBridge.logOpenCellId(
                        "buildFakeCellInfoList source[$i] radio=${
                            obj.optString(
                                "radio",
                                ""
                            )
                        } type=$type registered=$isRegistered mcc=$mcc mnc=$mnc area=$tacOrLac identity=$ciOrCid pci=$pci dbm=$dbm"
                    )
                }

                // 1. 寻找并构造具体的 CellInfo 派生类（单点映射，合并 B42-F9/B42-F10）
                // CDMA（B10-X2）：networkId/systemId/basestationId 是每小区独立身份，
                // 与采集入库（MainViewModelDataIO 保留三字段）及导出 cell_json 的键名对齐
                val info = cellTypeInfo(type).let {
                    if (type == "CDMA") it.copy(
                        networkId = positiveJsonInt(obj, "networkId", "sid", default = 0),
                        systemId = positiveJsonInt(obj, "systemId", default = 0),
                        basestationId = positiveJsonInt(obj, "basestationId", "cellid", "cell", default = 0)
                    ) else it
                }
                val cellInfoClass = try {
                    XposedHelpers.findClass(info.cellInfoClass, classLoader)
                } catch (e: Throwable) {
                    // NR 类缺失（API<29）时回退 LTE
                    XposedHelpers.findClass("android.telephony.CellInfoLte", classLoader)
                }
                val cellInfo = XposedHelpers.newInstance(cellInfoClass)

                // 设置注册标志（Android 9 及以下用 mRegistered；Android 10+ 用 mCellConnectionStatus）
                // 连接状态: 0=无连接, 1=主服务, 2=次服务
                val connectionStatus = if (isRegistered) 1 else 0
                try {
                    XposedHelpers.setBooleanField(cellInfo, "mRegistered", isRegistered)
                } catch (_: Throwable) {
                }
                try {
                    XposedHelpers.setIntField(
                        cellInfo,
                        "mCellConnectionStatus",
                        connectionStatus
                    )
                } catch (_: Throwable) {
                }
                try {
                    if (isRegistered) XposedHelpers.callMethod(cellInfo, "setRegistered", true)
                } catch (_: Throwable) {
                }

                try {
                    XposedHelpers.setLongField(
                        cellInfo,
                        "mTimeStamp",
                        android.os.SystemClock.elapsedRealtimeNanos()
                    )
                } catch (e: Throwable) {
                }

                // 2. 构造 CellIdentity（尝试多种有参构造器，避免 final 字段反射问题）
                val cellIdentityClass = try {
                    XposedHelpers.findClass(info.identityClass, classLoader)
                } catch (e: Throwable) {
                    XposedHelpers.findClass("android.telephony.CellIdentityLte", classLoader)
                }
                val mccStr = mcc.toString()
                val mncStr = if (mnc < 10) "0$mnc" else mnc.toString()
                val cellIdentity = constructCellIdentityByType(
                    type, cellIdentityClass, mcc, mccStr, mnc, mncStr, tacOrLac, ciOrCid, pci, nciValue,
                    info.networkId, info.systemId, info.basestationId
                )
                if (LocationHooker.VERBOSE_CELL_BUILD_LOGS) {
                    XposedBridge.logOpenCellId("Built $type identity: MCC=$mcc MNC=$mnc TAC/LAC=$tacOrLac CI/CID=$ciOrCid PCI=$pci -> ${cellIdentity.javaClass.simpleName}")
                }

                // 验证注入是否成功（如果 getCi()/getLac() 返回 Integer.MAX_VALUE 说明注入失败）
                try {
                    val verifyMethod = info.verifyGetter
                    val readBack = XposedHelpers.callMethod(cellIdentity, verifyMethod) as? Int
                    if (readBack == Int.MAX_VALUE || readBack == -1) {
                        XposedBridge.logOpenCellId("WARNING: $type.$verifyMethod()=$readBack, identity injection may have failed")
                    } else if (LocationHooker.VERBOSE_CELL_BUILD_LOGS) {
                        XposedBridge.logOpenCellId("VERIFY OK: $type.$verifyMethod()=$readBack")
                    }
                } catch (_: Throwable) {
                }

                // 将 CellIdentity 存入 CellInfo (兼容新老版本字段名)
                try {
                    XposedHelpers.setObjectField(cellInfo, info.identityField, cellIdentity)
                } catch (e: Throwable) {
                }
                try {
                    XposedHelpers.setObjectField(cellInfo, "mCellIdentity", cellIdentity)
                } catch (e: Throwable) {
                }

                // 3. 构造并配置对应的 CellSignalStrength
                val cssClass = try {
                    XposedHelpers.findClass(info.cssClass, classLoader)
                } catch (e: Throwable) {
                    XposedHelpers.findClass("android.telephony.CellSignalStrengthLte", classLoader)
                }
                val css = XposedHelpers.newInstance(cssClass)

                when (type) {
                    "GSM" -> {
                        val asu = ((dbm + 113) / 2).coerceIn(0, 31)
                        try {
                            XposedHelpers.setIntField(css, "mRssi", dbm)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mGsmSignalStrength", asu)
                        } catch (e: Throwable) {
                        }
                        try {
                            // API≤28 的 GSM：getLevel() 直接读 mSignalStrength（ASU 值域 0..31），
                            // 写 dBm 会让 getLevel 返回 -135、图标空格（B42-F2）
                            if (android.os.Build.VERSION.SDK_INT <= 28) {
                                XposedHelpers.setIntField(css, "mSignalStrength", asu)
                            } else {
                                XposedHelpers.setIntField(css, "mSignalStrength", dbm)
                            }
                        } catch (e: Throwable) {
                        }
                    }

                    "WCDMA" -> {
                        // Android 9 的 WCDMA getDbm()=-113+2*asu（无 mRscp/mRssi 字段，mSignalStrength 为 ASU），
                        // 与 GSM 同款公式；(dbm+116) 会往返出 2*dbm+119 且越出 TS 27.007 的 0..31 域（B42-F2）
                        val asu = ((dbm + 113) / 2).coerceIn(0, 31)
                        try {
                            XposedHelpers.setIntField(css, "mRscp", dbm)
                        } catch (e: Throwable) {
                        }
                        try {
                            // API≤28 的 WCDMA：mSignalStrength 同样按 ASU 口径写入（B42-F2）
                            if (android.os.Build.VERSION.SDK_INT <= 28) {
                                XposedHelpers.setIntField(css, "mSignalStrength", asu)
                            } else {
                                XposedHelpers.setIntField(css, "mSignalStrength", dbm)
                            }
                        } catch (e: Throwable) {
                        }
                    }

                    "NR" -> {
                        try {
                            XposedHelpers.setIntField(css, "mCsiRsrp", dbm)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mCsiRsrq", -10)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mCsiSinr", 15)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mSsRsrp", dbm)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mSsRsrq", -10)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mSsSinr", 15)
                        } catch (e: Throwable) {
                        }
                    }

                    "CDMA" -> {
                        // CDMA 强度（B10-X2）：1x RSSI 走 mCdmaDbm/mCdmaEcio/mCdmaSignalStrength；
                        // mEvdoDbm 同写 dbm——getDbm() 无论取 min(cdma,evdo) 还是优先 evdo 都得到 dbm
                        val cdmaAsu = (dbm + 116).coerceIn(1, 96)
                        try {
                            XposedHelpers.setIntField(css, "mCdmaDbm", dbm)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mCdmaEcio", 90)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mCdmaSignalStrength", cdmaAsu)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mEvdoDbm", dbm)
                        } catch (e: Throwable) {
                        }
                    }

                    else -> { // LTE
                        try {
                            XposedHelpers.setIntField(css, "mRsrp", dbm)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mRsrq", -10)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mRssnr", 300)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(css, "mSignalStrength", dbm + 113)
                        } catch (e: Throwable) {
                        }
                    }
                }

                // mLevel 回写（B42-F1）：getLevel() 读 mLevel，不写则恒 0。
                // 不调 updateLevel()：仓库 shim 的 callMethod 要求 parameterCount==args.size
                // （utils/XposedHelpers.kt:177），而 AOSP 10–14 的 updateLevel 是双参方法，0 参必抛
                // NoSuchMethodException；直接 setIntField 即可（findFieldInternal 会 setAccessible，
                // XposedHelpers.kt:71；Android 9 及以下无 mLevel 字段时异常被吞、无害）。
                // 按 AOSP 默认表映射（≥ 语义，低于最低档写 0=NONE），与制式实际依据的量一致：
                //   LTE→RSRP {-115,-105,-95,-85}（arb48_csslte14.java:216-221,364-380）
                //   GSM→RSSI {-107,-103,-97,-89}（arb48_cssgsm14.java:38-45）
                //   WCDMA→RSCP {-115,-105,-95,-85}（arb48_csswcdma14.java:51-59,186）
                //   NR→SSRSRP {-110,-90,-80,-65}（arb48_cssnr14.java:53-58）
                val level = levelFor(type, dbm)
                try {
                    XposedHelpers.setIntField(css, "mLevel", level)
                } catch (_: Throwable) {
                }

                // 将 CellSignalStrength 存入 CellInfo (兼容新老版本字段名)
                try {
                    XposedHelpers.setObjectField(cellInfo, info.cssField, css)
                } catch (e: Throwable) {
                }
                try {
                    XposedHelpers.setObjectField(cellInfo, "mCellSignalStrength", css)
                } catch (e: Throwable) {
                }

                result.add(cellInfo)
            } catch (e: Throwable) {
                XposedBridge.logOpenCellId(
                    "buildFakeCellInfoList failed to parse/build cell_json[$i]",
                    e
                )
            }
        }
        if (result.isNotEmpty() && !hasLteOrNr) {
            try {
                val seed = org.json.JSONObject(cellArray.getJSONObject(0).toString()).apply {
                    put("type", "LTE")
                    put("radio", "LTE")
                    put("isRegistered", true)
                }
                val syntheticConfig = org.json.JSONObject().put(
                    "cell_json",
                    org.json.JSONArray().put(seed)
                )
                val syntheticLte = buildFakeCellInfoList(classLoader, lat, lng, syntheticConfig)
                if (syntheticLte.isNotEmpty()) {
                    result.add(0, syntheticLte[0])
                    XposedBridge.logOpenCellIdEvery(
                        "buildFakeCellInfoList:synthetic-lte",
                        "OpenCellID data has no LTE/NR cells; prepended synthetic LTE primary cell for 4G-only readers",
                        60_000L
                    )
                }
            } catch (e: Throwable) {
                XposedBridge.logOpenCellId("Failed to prepend synthetic LTE primary cell", e)
            }
        }
        XposedBridge.logOpenCellIdEvery(
            "buildFakeCellInfoList:return:$lteCount:$nrCount:$wcdmaCount:$gsmCount:${result.size}:$firstSummary",
            "buildFakeCellInfoList returning ${result.size} cells from cell_json types=LTE:$lteCount NR:$nrCount WCDMA:$wcdmaCount GSM:$gsmCount first=$firstSummary"
        )
        return result
    }

    val coordSeed = ((lat * 1e5).toLong() xor (lng * 1e5).toLong())
    XposedBridge.logOpenCellIdEvery(
        "buildFakeCellInfoList:fallback:$coordSeed",
        "buildFakeCellInfoList has no cell_json; generating deterministic LTE fallback cells seed=$coordSeed",
        60_000L
    )

    // 中国运营商MCC/MNC组合
    val operators = listOf(
        Pair(460, 0),  // 中国移动
        Pair(460, 1),  // 中国联通
        Pair(460, 11)  // 中国电信
    )

    // 生成2-3个基站(1个服务小区+1-2个邻区)
    val cellCount = 2 + (coordSeed and 1).toInt()
    for (i in 0 until cellCount) {
        try {
            val mcc = operators[i % operators.size].first
            val mnc = operators[i % operators.size].second
            // 每个基站的TAC/CI基于坐标+索引偏移,确保同一位置的多个基站参数不同但确定
            val tac = (10000 + ((coordSeed + i * 7919) and 0xFFFF).toInt() % 50000)
                .coerceIn(1, 65534)
            val ci = (100000 + (((coordSeed shr 8) + i * 104729) and 0xFFFFFF).toInt() % 900000)
                .coerceIn(1, 268435455)
            val pci = (coordSeed + i * 31).toInt() and 0x1FF // 物理小区ID, 0-503

            // 方案A: 通过反射CellIdentityLte构造器(Android 9+有多参数版本)
            val cellIdentityLteClass = XposedHelpers.findClass(
                "android.telephony.CellIdentityLte", classLoader
            )
            val cellInfoLteClass = XposedHelpers.findClass(
                "android.telephony.CellInfoLte", classLoader
            )

            val cellInfo = XposedHelpers.newInstance(cellInfoLteClass)

            // 设置isRegistered: 第一个为服务小区
            try {
                XposedHelpers.setBooleanField(cellInfo, "mRegistered", i == 0)
            } catch (e: Throwable) {
                try {
                    XposedHelpers.callMethod(cellInfo, "setRegistered", i == 0)
                } catch (e2: Throwable) { /* 忽略 */
                }
            }

            // 设置时间戳
            try {
                XposedHelpers.setLongField(
                    cellInfo, "mTimeStamp",
                    android.os.SystemClock.elapsedRealtimeNanos()
                )
            } catch (e: Throwable) { /* 忽略 */
            }

            // 构造CellIdentityLte并注入字段（使用安全的 Unsafe/最小参数反射引擎）
            val mccStr = mcc.toString()
            val mncStr = if (mnc < 10) "0$mnc" else mnc.toString()
            val cellIdentity = constructCellIdentityByType(
                "LTE", cellIdentityLteClass, mcc, mccStr, mnc, mncStr, tac, ci, pci
            )

            // 将CellIdentityLte写入CellInfoLte
            try {
                XposedHelpers.setObjectField(cellInfo, "mCellIdentityLte", cellIdentity)
            } catch (e: Throwable) { /* 忽略 */
            }

            // 构造CellSignalStrengthLte
            try {
                val cssClass = XposedHelpers.findClass(
                    "android.telephony.CellSignalStrengthLte", classLoader
                )
                val css = XposedHelpers.newInstance(cssClass)
                // RSRP: -140~-44 dBm, 典型值-80~-100
                val rsrp = -80 - rng.nextInt(20)
                // RSRQ: -20~-3 dB
                val rsrq = -10 - rng.nextInt(7)
                // RSSI: -113~-51 dBm
                val rssi = -70 - rng.nextInt(20)
                try {
                    XposedHelpers.setIntField(css, "mRsrp", rsrp)
                } catch (e2: Throwable) {
                }
                try {
                    XposedHelpers.setIntField(css, "mRsrq", rsrq)
                } catch (e2: Throwable) {
                }
                try {
                    XposedHelpers.setIntField(css, "mSignalStrength", rssi)
                } catch (e2: Throwable) {
                }
                // mLevel 回写（B42-F1）：Android 10–14 的 CellSignalStrengthLte.getLevel() 读 mLevel，
                // 不写则恒 0；fallback 分支的 rsrp∈[-99,-80] 按 RSRP 表（{-115,-105,-95,-85}，≥ 语义）
                // 映射，与 cell_json 路径同款（updateLevel() 双参、0 参调用在本 shim 下不可达）
                try {
                    XposedHelpers.setIntField(css, "mLevel", levelFor("LTE", rsrp))
                } catch (e2: Throwable) {
                }
                XposedHelpers.setObjectField(cellInfo, "mCellSignalStrengthLte", css)
            } catch (e: Throwable) { /* 忽略 */
            }

            result.add(cellInfo)
            if (LocationHooker.VERBOSE_CELL_BUILD_LOGS) {
                XposedBridge.logOpenCellId("Fallback LTE cell[$i] built mcc=$mcc mnc=$mnc tac=$tac ci=$ci pci=$pci registered=${i == 0}")
            }
        } catch (e: Throwable) {
            XposedBridge.logOpenCellId("Fallback LTE cell[$i] build failed", e)
        }
    }
    XposedBridge.logOpenCellIdEvery(
        "buildFakeCellInfoList:fallback-return:${result.size}",
        "buildFakeCellInfoList returning ${result.size} fallback LTE cells",
        60_000L
    )
    return result
}

/**
 * 制式 → AOSP 默认 level 阈值表（≥ 语义：≥第4档→4 GREAT，否则逐级下降；低于最低档→0 NONE，
 * 与 AOSP updateLevelWithMeasure / while 递减逻辑一致，B42-F1）。
 * 单点收口：cell_json 路径、fallback LTE 路径与 buildFakeSignalStrength 共用。
 */
internal fun levelFor(type: String, dbm: Int): Int = when (type) {
    "GSM" -> when { // RSSI 表（arb48_cssgsm14.java:38-45）
        dbm >= -89 -> 4
        dbm >= -97 -> 3
        dbm >= -103 -> 2
        dbm >= -107 -> 1
        else -> 0
    }
    "WCDMA", "UMTS" -> when { // RSCP 表（arb48_csswcdma14.java:51-59）
        dbm >= -85 -> 4
        dbm >= -95 -> 3
        dbm >= -105 -> 2
        dbm >= -115 -> 1
        else -> 0
    }
    "NR" -> when { // SSRSRP 表（arb48_cssnr14.java:53-58）
        dbm >= -65 -> 4
        dbm >= -80 -> 3
        dbm >= -90 -> 2
        dbm >= -110 -> 1
        else -> 0
    }
    else -> when { // LTE：RSRP 表（arb48_csslte14.java:216-221）
        dbm >= -85 -> 4
        dbm >= -95 -> 3
        dbm >= -105 -> 2
        dbm >= -115 -> 1
        else -> 0
    }
}

/**
 * type → (CellInfo 类名, CellIdentity 类名, CellSignalStrength 类名, identity 字段, css 字段,
 *          验证 getter, mType 整型, per-RAT identity 字段写入表, 各版本构造器元数)
 * 的单点映射（合并 B42-F9/B42-F10 多处 when(type)）；buildFakeCellInfoList 与
 * constructCellIdentityByType（CellStateAndSignalBuilder）共用，新增 radio 类型只改这里。
 */
internal data class CellTypeInfo(
    val cellInfoClass: String,
    val identityClass: String,
    val cssClass: String,
    val identityField: String,
    val cssField: String,
    val verifyGetter: String,
    /** CellIdentity.mType 整型（GSM=1/CDMA=2/LTE=3/WCDMA=4/NR=6） */
    val typeInt: Int,
    /** per-RAT identity 字段写入表（B42-F10）：constructCellIdentityByType 阶段二/三按此反射 */
    val identityWrites: List<CellIdentityFieldSpec> = emptyList(),
    /** 各 Android 版本 CellIdentity 有参构造器的参数个数（阶段三保底挑选用） */
    val ctorArityCandidates: List<Int> = emptyList(),
    /** CDMA 身份（B10-X2）：networkId/systemId/basestationId 按 cell_json 每行填入，其余类型不使用 */
    val networkId: Int = 0,
    val systemId: Int = 0,
    val basestationId: Int = 0
)

/** 单个 CellIdentity 字段的反射写入描述（B42-F10） */
internal data class CellIdentityFieldSpec(
    val name: String,
    val kind: CellIdentityWriteKind,
    /** 值选择（PRIMARY=ci/cid、AREA=lac/tac、PCI=pci、NCI_LONG=nci、CDMA_*）；kind==OBJECT（mBands）时为 null */
    val slot: CellIdentityValueSlot?
)

/** 字段写入方式（B42-F10）：int/long 反射原语写；OBJECT 整体写对象字段（mBands 固定 IntArray(0)） */
internal enum class CellIdentityWriteKind { INT, LONG, OBJECT }

/** per-RAT 身份值选择（B42-F10）：防止 GSM.mCid 写成 TAC 之类的串位 */
internal enum class CellIdentityValueSlot { PRIMARY, AREA, PCI, NCI_LONG, CDMA_NID, CDMA_SID, CDMA_BID }

/**
 * 已知制式 → CellTypeInfo（B42-F10 单点映射）。未知 type 返回 null，由调用方决定兜底语义：
 * buildFakeCellInfoList 经 normalizeCellType 归一后不会传未知值；
 * constructCellIdentityByType 对未知 type 记日志后按 LTE 行兜底，绝不静默。
 */
internal fun cellTypeInfoOrNull(type: String): CellTypeInfo? = when (type) {
    "GSM" -> CellTypeInfo(
        "android.telephony.CellInfoGsm",
        "android.telephony.CellIdentityGsm",
        "android.telephony.CellSignalStrengthGsm",
        "mCellIdentityGsm",
        "mCellSignalStrengthGsm",
        "getLac",
        typeInt = 1,
        identityWrites = cellIdentityFieldSpecs(type),
        ctorArityCandidates = listOf(10, 8, 6, 4)
    )
    "WCDMA", "UMTS" -> CellTypeInfo(
        "android.telephony.CellInfoWcdma",
        "android.telephony.CellIdentityWcdma",
        "android.telephony.CellSignalStrengthWcdma",
        "mCellIdentityWcdma",
        "mCellSignalStrengthWcdma",
        "getLac",
        typeInt = 4,
        identityWrites = cellIdentityFieldSpecs(type),
        ctorArityCandidates = listOf(10, 8, 6)
    )
    "NR" -> CellTypeInfo(
        "android.telephony.CellInfoNr",
        "android.telephony.CellIdentityNr",
        "android.telephony.CellSignalStrengthNr",
        "mCellIdentityNr",
        "mCellSignalStrengthNr",
        "getPci",
        typeInt = 6,
        identityWrites = cellIdentityFieldSpecs(type),
        ctorArityCandidates = listOf(10, 8)
    )
    "CDMA" -> CellTypeInfo(
        "android.telephony.CellInfoCdma",
        "android.telephony.CellIdentityCdma",
        "android.telephony.CellSignalStrengthCdma",
        "mCellIdentityCdma",
        "mCellSignalStrengthCdma",
        "getBasestationId",
        typeInt = 2,
        identityWrites = cellIdentityFieldSpecs(type),
        ctorArityCandidates = listOf(9, 8, 4, 3)
    )
    "LTE" -> CellTypeInfo(
        "android.telephony.CellInfoLte",
        "android.telephony.CellIdentityLte",
        "android.telephony.CellSignalStrengthLte",
        "mCellIdentityLte",
        "mCellSignalStrengthLte",
        "getCi",
        typeInt = 3,
        identityWrites = cellIdentityFieldSpecs(type),
        ctorArityCandidates = listOf(12, 9, 5)
    )
    else -> null
}

/** 非空便捷入口：normalizeCellType 保证业务路径只传五张已知制式；直连调用的未知 type 兜底按 LTE 行。 */
internal fun cellTypeInfo(type: String): CellTypeInfo =
    checkNotNull(cellTypeInfoOrNull(type) ?: cellTypeInfoOrNull("LTE"))

/**
 * per-RAT CellIdentity 字段写入表（B42-F10）：constructCellIdentityByType 的阶段二/三按此反射，
 * 字段名与 AOSP 一致（LTE: mCi/mTac/mPci/mBands；GSM: mLac/mCid；
 * WCDMA/UMTS: mLac/mCid/mPsc；NR: mTac/mNci(long)/mPci/mBands）。
 */
internal fun cellIdentityFieldSpecs(type: String): List<CellIdentityFieldSpec> = when (type) {
    "GSM" -> listOf(
        CellIdentityFieldSpec("mLac", CellIdentityWriteKind.INT, CellIdentityValueSlot.AREA),
        CellIdentityFieldSpec("mCid", CellIdentityWriteKind.INT, CellIdentityValueSlot.PRIMARY)
    )
    "WCDMA", "UMTS" -> listOf(
        CellIdentityFieldSpec("mLac", CellIdentityWriteKind.INT, CellIdentityValueSlot.AREA),
        CellIdentityFieldSpec("mCid", CellIdentityWriteKind.INT, CellIdentityValueSlot.PRIMARY),
        CellIdentityFieldSpec("mPsc", CellIdentityWriteKind.INT, CellIdentityValueSlot.PCI)
    )
    "NR" -> listOf(
        CellIdentityFieldSpec("mTac", CellIdentityWriteKind.INT, CellIdentityValueSlot.AREA),
        CellIdentityFieldSpec("mNci", CellIdentityWriteKind.LONG, CellIdentityValueSlot.NCI_LONG),
        CellIdentityFieldSpec("mPci", CellIdentityWriteKind.INT, CellIdentityValueSlot.PCI),
        CellIdentityFieldSpec("mBands", CellIdentityWriteKind.OBJECT, null)
    )
    "CDMA" -> listOf(
        CellIdentityFieldSpec("mNetworkId", CellIdentityWriteKind.INT, CellIdentityValueSlot.CDMA_NID),
        CellIdentityFieldSpec("mSystemId", CellIdentityWriteKind.INT, CellIdentityValueSlot.CDMA_SID),
        CellIdentityFieldSpec("mBasestationId", CellIdentityWriteKind.INT, CellIdentityValueSlot.CDMA_BID)
    )
    else -> listOf( // LTE（含未知 type 的兜底语义，与 constructCellIdentityByType 的记日志兜底配套）
        CellIdentityFieldSpec("mCi", CellIdentityWriteKind.INT, CellIdentityValueSlot.PRIMARY),
        CellIdentityFieldSpec("mTac", CellIdentityWriteKind.INT, CellIdentityValueSlot.AREA),
        CellIdentityFieldSpec("mPci", CellIdentityWriteKind.INT, CellIdentityValueSlot.PCI),
        CellIdentityFieldSpec("mBands", CellIdentityWriteKind.OBJECT, null)
    )
}

internal fun LocationHooker.normalizeCellType(rawType: String): String {
    return when (rawType.uppercase(java.util.Locale.US)) {
        "GSM" -> "GSM"
        "UMTS", "WCDMA" -> "WCDMA"
        "NR", "NR5G", "5G" -> "NR"
        // CDMA 不再错标为 LTE：保留类型，采集入库侧同样保留（B10-X2）
        "CDMA" -> "CDMA"
        else -> "LTE"
    }
}

internal fun LocationHooker.cellAreaCode(cell: org.json.JSONObject, default: Int): Int =
    positiveJsonInt(cell, "tac", "lac", "area", default = default)

internal fun LocationHooker.cellIdentityCode(cell: org.json.JSONObject, default: Int): Int =
    positiveJsonInt(cell, "ci", "cid", "cellid", "cell", default = default)

internal fun LocationHooker.fallbackAreaCode(lat: Double, lng: Double): Int {
    val coordSeed = ((lat * 1e5).toLong() xor (lng * 1e5).toLong())
    return (10000 + (coordSeed and 0xFFFF).toInt() % 50000).coerceIn(1, 65534)
}

internal fun LocationHooker.fallbackCellIdentity(lat: Double, lng: Double): Int {
    val coordSeed = ((lat * 1e5).toLong() xor (lng * 1e5).toLong())
    return (100000 + ((coordSeed shr 8) and 0xFFFFFF).toInt() % 900000)
        .coerceIn(1, 268435455)
}

internal fun LocationHooker.positiveJsonInt(
    cell: org.json.JSONObject,
    vararg keys: String,
    default: Int
): Int {
    for (key in keys) {
        if (!cell.has(key) || cell.isNull(key)) continue
        val value = cell.optInt(key, Int.MIN_VALUE)
        if (value > 0) return value
        val parsed = cell.optString(key).toIntOrNull()
        if (parsed != null && parsed > 0) return parsed
    }
    return default
}

internal fun LocationHooker.signalDbm(cell: org.json.JSONObject, index: Int): Int {
    val direct = cell.optInt("dbm", Int.MIN_VALUE)
    if (direct in -140..-40) return direct

    val average = cell.optInt("averageSignalStrength", Int.MIN_VALUE)
    if (average in -140..-40) return average

    val signal = cell.optInt("signal", Int.MIN_VALUE)
    if (signal in -140..-40) return signal

    return (-70 - index * 3).coerceAtLeast(-110)
}

internal fun LocationHooker.firstCell(config: org.json.JSONObject?): org.json.JSONObject? {
    val cells = config?.optJSONArray("cell_json") ?: return null
    return if (cells.length() > 0) cells.optJSONObject(0) else null
}

internal fun LocationHooker.isTelephonyCallbackListener(
    classLoader: ClassLoader,
    callback: Any,
    listenerName: String
): Boolean {
    return LocationHooker.hasTypeByName(
        callback.javaClass,
        "android.telephony.TelephonyCallback\$$listenerName"
    )
}
