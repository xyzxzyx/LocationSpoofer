package com.vincenthzr.locationspoofer.utils

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 国家测绘局标准坐标偏移算法（GCJ-02 ↔ WGS-84 ↔ BD-09 ↔ BD-09MC）
 */
object CoordinateUtils {

    private const val PI = Math.PI
    private const val A = 6378245.0           // 克拉索夫斯基椭球体长半轴
    private const val EE = 0.00669342162296594 // 偏心率平方
    private const val BD_PI = PI * 3000.0 / 180.0

    data class LatLng(val lat: Double, val lng: Double)

    /**
     * WGS-84 → GCJ-02（正向加偏）
     */
    fun wgs84ToGcj02(wgsLat: Double, wgsLng: Double): LatLng {
        if (outOfChina(wgsLat, wgsLng)) return LatLng(wgsLat, wgsLng)
        val dLat = transformLat(wgsLng - 105.0, wgsLat - 35.0)
        val dLng = transformLng(wgsLng - 105.0, wgsLat - 35.0)
        val radLat = wgsLat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        val newLat = wgsLat + (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI)
        val newLng = wgsLng + (dLng * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return LatLng(newLat, newLng)
    }

    /**
     * GCJ-02 → WGS-84（高精度逆向逼近迭代算法，误差小于 0.5 毫米）
     */
    fun gcj02ToWgs84(gcjLat: Double, gcjLng: Double): LatLng {
        if (outOfChina(gcjLat, gcjLng)) return LatLng(gcjLat, gcjLng)
        var wgsLat = gcjLat
        var wgsLng = gcjLng
        for (i in 0 until 3) {
            val curr = wgs84ToGcj02(wgsLat, wgsLng)
            wgsLat -= (curr.lat - gcjLat)
            wgsLng -= (curr.lng - gcjLng)
        }
        return LatLng(wgsLat, wgsLng)
    }

    /**
     * GCJ-02 → BD-09(百度坐标系)
     */
    fun gcj02ToBd09(gcjLat: Double, gcjLng: Double): LatLng {
        val x = gcjLng
        val y = gcjLat
        val z = sqrt(x * x + y * y) + 0.00002 * sin(y * BD_PI)
        val theta = Math.atan2(y, x) + 0.000003 * cos(x * BD_PI)
        val bdLng = z * cos(theta) + 0.0065
        val bdLat = z * sin(theta) + 0.006
        return LatLng(bdLat, bdLng)
    }

    /**
     * BD-09 → GCJ-02
     */
    fun bd09ToGcj02(bdLat: Double, bdLng: Double): LatLng {
        val x = bdLng - 0.0065
        val y = bdLat - 0.006
        val z = sqrt(x * x + y * y) - 0.00002 * sin(y * BD_PI)
        val theta = Math.atan2(y, x) - 0.000003 * cos(x * BD_PI)
        val gcjLng = z * cos(theta)
        val gcjLat = z * sin(theta)
        return LatLng(gcjLat, gcjLng)
    }

    // ==================== BD-09ll ↔ BD-09MC（百度墨卡托） ====================
    //
    // 系数与算法逐字节取自真实百度地图 SDK v8.2.0（工作区 _review_tmp_baidu_base/classes.jar，
    // 类 com.baidu.mapsdkplatform.comapi.util.b，javap -p -c 反编译其 static{} 与
    // a(b$a, double[]) / a(LatLng) 方法），并在 JVM 上直接调用该 SDK class 对
    // 北京/广州/上海/深圳/乌鲁木齐/三亚及全部 6 个纬度段（含南半球、段边界、
    // ±85°/近零钳位端点）共 40 个采样点比对：本实现的 MC 输出与真实 SDK 输出逐点相等
    // （dY=dX=0.000 m）。旧的"球面 Web 墨卡托"近似在纬度轴偏差可达数万米
    // （北京 ~27km），因为百度 MC 用的是纬度分段多项式（MCBAND/LLBAND），不是等比圆柱投影。
    //
    // 口径与 SDK 一致：返回 (mcY, mcX)，调用方按 Pair(first=纬向, second=经向) 解构。

    /** LLBAND：纬度分段边界（|lat| ≥ 边界落入该段），SDK 混淆字段 b:[D */
    private val LLBAND = doubleArrayOf(85.0, 60.0, 45.0, 30.0, 15.0, 0.0)

    /** LL2MC：每段 10 项多项式系数 [0..8]=系数, [9]=该段归一化纬度（=段边界），SDK 混淆字段 d:[[D */
    private val LL2MC = arrayOf(
        doubleArrayOf(-0.0015702102444, 111320.7020616939, 1.704480524535203E15, -1.033898737604234E16, 2.611266785660388E16, -3.51496691766537E16, 2.659570071840392E16, -1.072501245418824E16, 1.800819912950474E15, 82.5),
        doubleArrayOf(8.277824516172526E-4, 111320.7020463578, 6.477955746671607E8, -4.082003173641316E9, 1.077490566351142E10, -1.517187553151559E10, 1.205306533862167E10, -5.124939663577472E9, 9.133119359512032E8, 67.5),
        doubleArrayOf(0.00337398766765, 111320.7020202162, 4481351.045890365, -2.339375119931662E7, 7.968221547186455E7, -1.159649932797253E8, 9.723671115602145E7, -4.366194633752821E7, 8477230.501135234, 52.5),
        doubleArrayOf(0.00220636496208, 111320.7020209128, 51751.86112841131, 3796837.749470245, 992013.7397791013, -1221952.21711287, 1340652.697009075, -620943.6990984312, 144416.9293806241, 37.5),
        doubleArrayOf(-3.441963504368392E-4, 111320.7020576856, 278.2353980772752, 2485758.690035394, 6070.750963243378, 54821.18345352118, 9540.606633304236, -2710.55326746645, 1405.483844121726, 22.5),
        doubleArrayOf(-3.218135878613132E-4, 111320.7020701615, 0.00369383431289, 823725.6402795718, 0.46104986909093, 2351.343141331292, 1.58060784298199, 8.77738589078284, 0.37238884252424, 7.45)
    )

    /** MCBAND：MC 反算时的米制分段边界，SDK 混淆字段 a:[D（为 mcToBd09ll 留存，口径一致） */
    private val MCBAND = doubleArrayOf(12890594.86, 8362377.87, 5591021.0, 3481989.83, 1678043.12, 0.0)

    /** MC2LL：MC 反算经纬度的分段系数，SDK 混淆字段 c:[[D（为 mcToBd09ll 留存，口径一致） */
    private val MC2LL = arrayOf(
        doubleArrayOf(1.410526172116255E-8, 8.98305509648872E-6, -1.9939833816331, 200.9824383106796, -187.2403703815547, 91.6087516669843, -23.38765649603339, 2.57121317296198, -0.03801003308653, 17337981.2),
        doubleArrayOf(-7.435856389565537E-9, 8.983055097726239E-6, -0.78625201886289, 96.32687599759846, -1.85204757529826, -59.36935905485877, 47.40033549296737, -16.50741931063887, 2.28786674699375, 10260144.86),
        doubleArrayOf(-3.030883460898826E-8, 8.98305509983578E-6, 0.30071316287616, 59.74293618442277, 7.357984074871, -25.38371002664745, 13.45380521110908, -3.29883767235584, 0.32710905363475, 6856817.37),
        doubleArrayOf(-1.981981304930552E-8, 8.983055099779535E-6, 0.03278182852591, 40.31678527705744, 0.65659298677277, -4.44255534477492, 0.85341911805263, 0.12923347998204, -0.04625736007561, 4482777.06),
        doubleArrayOf(3.09191371068437E-9, 8.983055096812155E-6, 6.995724062E-5, 23.10934304144901, -2.3663490511E-4, -0.6321817810242, -0.00663494467273, 0.03430082397953, -0.00466043876332, 2555164.4),
        doubleArrayOf(2.890871144776878E-9, 8.983055095805407E-6, -3.068298E-8, 7.47137025468032, -3.53937994E-6, -0.02145144861037, -1.234426596E-5, 1.0322952773E-4, -3.23890364E-6, 826088.5)
    )

    /**
     * SDK b.a(b$a, double[])：对一组系数求值。
     * X = c0 + c1·|x|（后按 x 符号回填）；Y = c2 + c3·e + c4·e² + … + c8·e⁶，e = |y| / c9
     * （后按 y 符号回填）。注意 X、Y 各自独立带符号回填。
     */
    private fun bdMcApply(xIn: Double, yIn: Double, coef: DoubleArray): Pair<Double, Double> {
        val x = coef[0] + coef[1] * abs(xIn)
        val e = abs(yIn) / coef[9]
        val y = coef[2] + coef[3] * e + coef[4] * e * e + coef[5] * e * e * e +
            coef[6] * e * e * e * e + coef[7] * e * e * e * e * e +
            coef[8] * e * e * e * e * e * e
        return Pair(y * (if (yIn < 0) -1.0 else 1.0), x * (if (xIn < 0) -1.0 else 1.0))
    }

    /**
     * BD-09ll（经纬度）→ BD-09MC（百度墨卡托，米）。
     * 返回 Pair(first = mcY/纬向, second = mcX/经向)。
     * 端点行为与 SDK 一致：|lat| < 1e-7 时钳到 ±1e-7（lat=0 不动）；
     * |lat| ≥ 85° 钳到 ±84.9999999。
     */
    fun bd09llToBd09mc(bdLat: Double, bdLng: Double): LatLng {
        var y = bdLat
        when {
            bdLat < 1.0E-7 && bdLat > 0 -> y = 1.0E-7
            bdLat > -1.0E-7 && bdLat < 0 -> y = -1.0E-7
            bdLat >= 85.0 -> y = 84.9999999
            bdLat <= -85.0 -> y = -84.9999999
        }
        var coef = LL2MC[LL2MC.size - 1]
        for (i in LLBAND.indices) {
            if (abs(y) >= LLBAND[i]) {
                coef = LL2MC[i]
                break
            }
        }
        val (mcY, mcX) = bdMcApply(bdLng, y, coef)
        return LatLng(mcY, mcX)
    }

    /**
     * BD-09MC（百度墨卡托，米）→ BD-09ll（经纬度）。
     * 返回 Pair(first = bdLat, second = bdLng)。SDK b.a(GeoPoint)（mc2ll）路径：
     * MCX 越界按整周回绕（> +20037508.34 减一圈、< -20037508.34 加一圈），
     * MCY 钳位：0 ≤ |y| < 1e-6 → ±1e-6，|y| > 20037508.34 → 边界；
     * 再按 MCBAND（|mcY| ≥ 边界）分段套 MC2LL 多项式。
     */
    fun bd09mcToBd09ll(mcY: Double, mcX: Double): LatLng {
        var x = mcX
        var y = mcY
        // SDK @49-92：X 越界回绕（跨半轴取另一侧等价位置）
        if (x > 20037508.342789244) x -= 2 * 20037508.342789244
        else if (x < -20037508.342789244) x += 2 * 20037508.342789244
        // SDK @95-186：Y 钳位
        if (y < 1.0E-6 && y >= 0) y = 1.0E-6
        if (y > -1.0E-6 && y < 0) y = -1.0E-6
        if (y > 20037508.342789244) y = 20037508.342789244
        if (y < -20037508.342789244) y = -20037508.342789244
        var coef = MC2LL[MC2LL.size - 1]
        for (i in MCBAND.indices) {
            if (abs(y) >= MCBAND[i]) {
                coef = MC2LL[i]
                break
            }
        }
        val (lat, lng) = bdMcApply(x, y, coef)
        return LatLng(lat, lng)
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }

    private fun outOfChina(lat: Double, lng: Double): Boolean {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271
    }
}
