package com.vincenthzr.locationspoofer.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookStatusReportTest {

    private val sample = """
        {"format":1,"generation":"11111111-2222-3333-4444-555555555555","load_kind":"hot-reload","pid":4242,
         "process":"SYSTEM_SERVER","updated_at":1000,
         "vendor":{"id":"aosp","family":"AOSP"},
         "system":"HyperOS 4.0 · Android 17","model":"2509FPN0BC",
         "components":[
           {"name":"WIFI_SERVICE","found":true,"searched":true,"class":"com.android.server.wifi.WifiServiceImpl",
            "source":"thread:WifiHandlerThread","methods":{"getScanResults":1,"getConnectionInfo":1}},
           {"name":"CONNECTIVITY_SERVICE","found":true,"searched":true,"class":"com.android.server.ConnectivityService",
            "source":"classLoader","methods":{"getNetworkCapabilities":1,"getActiveNetworkInfo":0}},
           {"name":"APPOPS_SERVICE","found":true,"searched":true,"class":"x.AppOps","source":"classLoader","methods":{"checkOperation":0}},
           {"name":"TELEPHONY_REGISTRY","found":false,"searched":true},
           {"name":"LOCATION_PROVIDER_MANAGER","found":false,"searched":false}
         ],
         "errors":["hookSystemWifiService: NullPointerException: boom"]}
    """.trimIndent()

    @Test
    fun `parses a report and classifies each component`() {
        val report = HookStatusReport.parse(sample)!!
        assertEquals("SYSTEM_SERVER", report.process)
        assertEquals("aosp", report.vendorId)
        val states = report.components.associate { it.name to it.state }
        assertEquals(HookStatusReport.State.HOOKED, states["WIFI_SERVICE"])
        assertEquals(HookStatusReport.State.HOOKED, states["CONNECTIVITY_SERVICE"]) // 个别备用方法名 ×0 不影响
        assertEquals(HookStatusReport.State.NO_METHODS, states["APPOPS_SERVICE"])
        assertEquals(HookStatusReport.State.NOT_FOUND, states["TELEPHONY_REGISTRY"])
        assertEquals(HookStatusReport.State.PENDING, states["LOCATION_PROVIDER_MANAGER"])
        assertEquals(2, report.hookedCount)
        assertEquals(1, report.errors.size)
        assertTrue(report.isStale(bootTimeMs = 2000))
        // sample 无 config 键：configPath/configModified 回退默认值（HookStatusReport.kt:87-88 optJSONObject("config") 为 null 的分支）
        assertEquals("", report.configPath)
        assertEquals(0L, report.configModified)
    }

    @Test
    fun `root command failures are not reports`() {
        assertNull(HookStatusReport.parse("ERROR"))
        assertNull(HookStatusReport.parse("SUCCESS"))
        assertNull(HookStatusReport.parse(""))
    }

    @Test
    fun `parses generation fields from current writer format`() {
        val report = HookStatusReport.parse(sample)!!
        assertEquals(1, report.format)
        assertEquals("11111111-2222-3333-4444-555555555555", report.generation)
        assertEquals("hot-reload", report.loadKind)
        assertEquals(4242, report.pid)
    }

    /** 旧诊断报告没有 format/generation/load_kind/pid 键（写端 HookStatus.kt:185-188 才新增） */
    @Test
    fun `legacy report without generation keys yields nulls`() {
        val legacy = """
            {"process":"PHONE","updated_at":1000,"vendor":{"id":"miui"},
             "components":[{"name":"APPOPS_SERVICE","found":true,"searched":true}],
             "errors":[]}
        """.trimIndent()
        val report = HookStatusReport.parse(legacy)!!
        assertNull(report.format)
        assertNull(report.generation)
        assertNull(report.loadKind)
        assertNull(report.pid)
        assertEquals("PHONE", report.process)
        assertEquals(1, report.components.size)
    }

    /** 元素级形状漂移：缺 process、组件缺 name、errors 混入数字与 JSON null——其余数据仍解析成功 */
    @Test
    fun `element level drift keeps the rest of the report`() {
        val drifted = """
            {"updated_at":1000,"vendor":{"id":"aosp"},
             "components":[
               {"found":true,"searched":true},
               {"name":"WIFI_SERVICE","found":true,"searched":true,"methods":{"getScanResults":1}}
             ],
             "errors":["boom",42,null,true]}
        """.trimIndent()
        val report = HookStatusReport.parse(drifted)!!
        // 顶层缺 process → 占位名，不丢整个报告
        assertEquals("UNKNOWN", report.process)
        // 缺 name 的组件得占位名，不丢该组件；其余组件不受影响
        assertEquals(2, report.components.size)
        assertEquals("UNKNOWN", report.components[0].name)
        assertEquals("WIFI_SERVICE", report.components[1].name)
        assertEquals(HookStatusReport.State.HOOKED, report.components[1].state)
        // errors：JSON null 跳过，数字/布尔标量转成字符串保留
        assertEquals(listOf("boom", "42", "true"), report.errors)
    }

    /** components 元素为非对象（字符串/数字/null）时跳过该条目，其余条目保留 */
    @Test
    fun `non object component entries are skipped`() {
        val drifted = """
            {"process":"BLUETOOTH",
             "components":["oops",7,null,{"name":"APPOPS_SERVICE","found":true,"searched":true}],
             "errors":[]}
        """.trimIndent()
        val report = HookStatusReport.parse(drifted)!!
        assertEquals("BLUETOOTH", report.process)
        assertEquals(1, report.components.size)
        assertEquals("APPOPS_SERVICE", report.components[0].name)
    }

    /**
     * 版本门禁用例（B30-F4）：未知/未来 format 仍可解析——这只钉死现状。
     * format 当前不参与解析：写端 xposed HookStatus.kt:26 FORMAT_VERSION=1、:185 put("format",FORMAT_VERSION)，
     * 读取端 HookStatusRepository.kt:17 直传 parse 无格式检查，生产 parse（HookStatusReport.kt:118-119
     * formatVersion()）读到什么存什么，不存在版本拒绝分支。FORMAT_VERSION 升级时须显式决定
     * 拒绝/降级策略；若期望未知 format 返回 null，应另行立项给 parse 加版本门禁，勿在本文件断言 null。
     */
    @Test
    fun `future format versions still parse`() {
        for (future in listOf(2, 999)) {
            val json = """
                {"format":$future,"generation":"11111111-2222-3333-4444-555555555555","load_kind":"hot-reload","pid":4242,
                 "process":"SYSTEM_SERVER","updated_at":1000,"vendor":{"id":"aosp"},
                 "components":[{"name":"APPOPS_SERVICE","found":true,"searched":true,"methods":{"checkOperation":1}}],
                 "errors":[]}
            """.trimIndent()
            val report = HookStatusReport.parse(json)!!
            assertEquals(future, report.format)
            assertEquals("SYSTEM_SERVER", report.process)
            assertEquals(HookStatusReport.State.HOOKED, report.components[0].state)
        }
    }

    /** config 分支用例（B30-F4）：写端 HookStatus.kt:195 条件写入 {"config":{"path","modified"}}，parse 读入对应字段 */
    @Test
    fun `config object yields path and modified`() {
        val withConfig = """
            {"process":"PHONE","updated_at":1000,"vendor":{"id":"miui"},
             "config":{"path":"/data/…/config.json","modified":123},
             "components":[],"errors":[]}
        """.trimIndent()
        val report = HookStatusReport.parse(withConfig)!!
        assertEquals("/data/…/config.json", report.configPath)
        assertEquals(123L, report.configModified)
    }
}
