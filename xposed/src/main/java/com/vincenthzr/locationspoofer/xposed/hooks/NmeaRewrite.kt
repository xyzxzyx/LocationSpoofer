package com.vincenthzr.locationspoofer.xposed.hooks

import kotlin.math.ceil

/**
 * NMEA GSA / GSV 的统一改写与构造。
 *
 * 背景：App 进程的 NMEA 代理此前只改写 RMC/GGA/GLL，GSA（PRN + DOP）与 GSV（可见卫星及
 * 仰角/方位/载噪比）原样透传真实芯片数据——真实星历可以直接反推出真实位置，而且和伪造的
 * GGA/GnssStatus 口径互相矛盾。system_server 心跳构造的 GSA/GSV 也是另一套硬编码口径。
 *
 * 这里提供同一套纯字符串逻辑（数据源统一到 [GnssConstellationTable]）：
 * - [gsaSentence] / [gsvSentences]：system_server 心跳按 satellite_count 构造完整句集；
 * - [rewriteGsa] / [rewriteGsv]：App 进程对真实到达的句子就地改写，结构保留、内容换模拟口径；
 *   GSV 句序超出模拟星历时整句丢弃（返回 false），绝不透传真实星历。
 *
 * 纯 Kotlin、无 Android 依赖，由 NmeaRewriteTest 覆盖。
 */
internal object NmeaRewrite {

    const val PDOP = "1.2"
    const val HDOP = "0.8"
    const val VDOP = "0.9"

    /** NMEA 校验和：'$' 之后、'*' 之前逐字符异或 */
    fun checksum(body: String): String {
        var value = 0
        for (ch in body) value = value xor ch.code
        return "%02X".format(value)
    }

    /** GSA 里"使用中"的 PRN 列表：前 min(count, 12) 颗，GLONASS 按 svid+64 编号 */
    fun usedPrns(count: Int): List<Int> =
        GnssConstellationTable.svRows(count.coerceIn(4, 32), 0L, false)
            .take(12)
            .map { GnssConstellationTable.nmeaPrn(it.svid, it.constellation) }

    /** `$GPGSA,A,3,<12 个 PRN 槽>,PDOP,HDOP,VDOP` */
    fun gsaSentence(count: Int): String {
        val prns = usedPrns(count)
        val slots = (0 until 12).map { i ->
            prns.getOrNull(i)?.let { "%02d".format(it) } ?: ""
        }
        val body = "GPGSA,A,3," + slots.joinToString(",") + ",$PDOP,$HDOP,$VDOP"
        return "\$$body*${checksum(body)}"
    }

    /** 按星座分组输出完整 GSV 句集，星座顺序与 GnssStatus 模板一致（GPS → BDS → GLONASS → Galileo） */
    fun gsvSentences(count: Int, timeStepSec: Long): List<String> {
        val rows = GnssConstellationTable.svRows(count, timeStepSec, true)
        val out = mutableListOf<String>()
        val byConstellation = rows.groupBy { it.constellation }
        for (constellation in intArrayOf(
            GnssConstellationTable.GPS,
            GnssConstellationTable.BDS,
            GnssConstellationTable.GLONASS,
            GnssConstellationTable.GALILEO
        )) {
            val group = byConstellation[constellation] ?: continue
            val total = ceil(group.size / 4.0).toInt()
            for (seq in 1..total) {
                val slice = group.drop((seq - 1) * 4).take(4)
                out.add(gsvSentence(constellation, total, seq, group.size, slice))
            }
        }
        return out
    }

    /**
     * 就地改写一句真实 GSA：fix 类型 3、PRN 列表与 DOP 换成模拟口径，字段不足时补齐。
     */
    fun rewriteGsa(fields: MutableList<String>, count: Int): Boolean {
        ensureSize(fields, 18)
        val prns = usedPrns(count)
        fields[1] = "A"
        fields[2] = "3"
        for (i in 0 until 12) {
            fields[3 + i] = prns.getOrNull(i)?.let { "%02d".format(it) } ?: ""
        }
        fields[15] = PDOP
        fields[16] = HDOP
        fields[17] = VDOP
        return true
    }

    /**
     * 就地改写一句真实 GSV：talker 决定星座，行内容换成模拟星历；total/seq 保留结构、
     * total 换成模拟口径。返回 false 表示该句应整句丢弃（句序超出模拟星历 / 非模拟星座）。
     */
    fun rewriteGsv(type: String, fields: MutableList<String>, count: Int, timeStepSec: Long): Boolean {
        val talker = type.removePrefix("$").dropLast(3)
        val constellation = GnssConstellationTable.talkerConstellation(talker) ?: return false
        val rows = GnssConstellationTable.svRows(count, timeStepSec, true)
            .filter { it.constellation == constellation }
        if (rows.isEmpty()) return false
        val total = ceil(rows.size / 4.0).toInt()
        val seq = fields.getOrNull(2)?.trim()?.toIntOrNull() ?: return false
        if (seq < 1 || seq > total) return false

        ensureSize(fields, 4)
        fields[1] = total.toString()
        fields[2] = seq.toString()
        fields[3] = rows.size.toString()
        val slice = rows.drop((seq - 1) * 4).take(4)
        for (i in 0 until 4) {
            val base = 4 + i * 4
            val row = slice.getOrNull(i)
            if (row == null) {
                for (k in 0 until 4) setField(fields, base + k, "")
            } else {
                setField(fields, base, "%02d".format(GnssConstellationTable.nmeaPrn(row.svid, row.constellation)))
                setField(fields, base + 1, "%02d".format(row.elevation.toInt()))
                setField(fields, base + 2, "%03d".format(row.azimuth.toInt()))
                setField(fields, base + 3, "%02d".format(row.cn0.toInt()))
            }
        }
        return true
    }

    private fun gsvSentence(
        constellation: Int,
        total: Int,
        seq: Int,
        typeSize: Int,
        rows: List<GnssConstellationTable.SvRow>
    ): String {
        val sb = StringBuilder()
        sb.append(GnssConstellationTable.talker(constellation)).append("GSV")
        sb.append(',').append(total).append(',').append(seq).append(',').append(typeSize)
        for (i in 0 until 4) {
            val row = rows.getOrNull(i)
            sb.append(',')
            if (row == null) {
                sb.append(",,,") // 4 个空字段：svid,elev,az,snr 全空
            } else {
                sb.append("%02d".format(GnssConstellationTable.nmeaPrn(row.svid, row.constellation)))
                    .append(',')
                    .append("%02d".format(row.elevation.toInt()))
                    .append(',')
                    .append("%03d".format(row.azimuth.toInt()))
                    .append(',')
                    .append("%02d".format(row.cn0.toInt()))
            }
        }
        return "\$$sb*${checksum(sb.toString())}"
    }

    private fun ensureSize(fields: MutableList<String>, size: Int) {
        while (fields.size < size) fields.add("")
    }

    private fun setField(fields: MutableList<String>, index: Int, value: String) {
        ensureSize(fields, index + 1)
        fields[index] = value
    }

    /**
     * 系统级 NMEA 派发（SystemLocationServiceHooker.hookGnssNmeaDispatch）的兜底：扇出方法
     * 返回 void，无法整句丢弃，真实 GSV 超出模拟星历 / 未知星座时保留句结构（talker、
     * total、seq），把"在视数"换成模拟口径并清空全部卫星行——真实星历（svid / 仰角 / 方位 /
     * 载噪比）绝不通过系统派发链出去。非 GSV 句返回 null（调用方改用同类型合成句）。
     */
    fun blankGsvSentence(fields: List<String>, count: Int): String? {
        if (fields.isEmpty() || !fields[0].endsWith("GSV")) return null
        val talker = fields[0].removePrefix("$").dropLast(3)
        val inView = GnssConstellationTable.talkerConstellation(talker)?.let { constellation ->
            GnssConstellationTable.svRows(count, 0L, false).count { it.constellation == constellation }
        } ?: 0
        val kept = listOf(
            fields[0],
            fields.getOrElse(1) { "" },
            fields.getOrElse(2) { "" },
            inView.toString()
        )
        val rows = List(maxOf(0, fields.size - 4)) { "" }
        val body = (kept + rows).joinToString(",")
        return "\$$body*${checksum(body)}"
    }

    /** 未识别句型的整句清空兜底：只保留 talker/类型字段，其余全部置空后重算校验和。 */
    fun blankGenericSentence(fields: List<String>): String? {
        if (fields.isEmpty()) return null
        val body = (listOf(fields[0]) + List(maxOf(0, fields.size - 1)) { "" }).joinToString(",")
        return "\$$body*${checksum(body)}"
    }
}
