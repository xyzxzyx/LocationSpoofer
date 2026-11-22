package com.vincenthzr.locationspoofer.data.repository

import com.vincenthzr.locationspoofer.data.model.HookStatusReport
import com.vincenthzr.locationspoofer.utils.SystemFileCommands
import com.vincenthzr.locationspoofer.utils.RootManager
import com.vincenthzr.locationspoofer.vendor.HookStatusFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 通过 root 读取全局方案各系统进程写出的 Hook 运行状态报告 */
class HookStatusRepository(private val rootManager: RootManager) {

    /** 按进程顺序返回；某个进程没有报告（从未生效或文件不可读）时对应项为 null */
    suspend fun readAll(): Map<String, HookStatusReport?> = withContext(Dispatchers.IO) {
        HookStatusFiles.PATHS.mapValues { (_, paths) ->
            val output = rootManager.executeCommand(SystemFileCommands.read(paths))
            HookStatusReport.parse(stripNoiseAroundJson(output))
        }
    }

    /**
     * runCommand 用 redirectErrorStream(true) 把 su 的 stderr（OEM 告警/横幅）混进 stdout，
     * JSON 前缀噪声会让 HookStatusReport.parse 抛异常返回 null，状态页把实际生效的
     * PHONE/BLUETOOTH Hook 显示成"无报告"。把输出截取为第一个 '{' 到最后一个 '}' 的子串
     * 再解析（org.json 对首对象后的尾随垃圾宽容，前缀噪声即可覆盖）；输出里没有 '{'/'}'
     * （空、"ERROR"、"SUCCESS" 哨兵）时原样返回，parse 照旧返回 null。
     */
    private fun stripNoiseAroundJson(output: String): String {
        val first = output.indexOf('{')
        if (first < 0) return output
        val last = output.lastIndexOf('}')
        if (last < first) return output
        return output.substring(first, last + 1)
    }
}
