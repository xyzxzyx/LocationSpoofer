package com.vincenthzr.locationspoofer.vendor

/**
 * 全局方案 Hook 运行状态报告的落盘位置，xposed 模块写、App 通过 root 读，两边共用这一份路径。
 * 键是 xposed 模块 `SystemProcess` 的枚举名；每个进程优先写 files 目录，不可写时退回应用数据目录本身
 * （两者都属于该进程自己的 uid，SELinux 上也是它本域可写的数据目录）。
 */
object HookStatusFiles {

    val PATHS: Map<String, List<String>> = linkedMapOf(
        "SYSTEM_SERVER" to listOf("/data/system/locationspoofer_status.json"),
        "PHONE" to listOf(
            "/data/user_de/0/com.android.phone/files/locationspoofer_status.json",
            "/data/user_de/0/com.android.phone/locationspoofer_status.json"
        ),
        "BLUETOOTH" to listOf(
            "/data/user_de/0/com.android.bluetooth/files/locationspoofer_status.json",
            "/data/user_de/0/com.android.bluetooth/locationspoofer_status.json"
        ),
    )

    fun paths(process: String): List<String> = PATHS[process].orEmpty()

    /**
     * 某进程在 [writtenPath] 成功写定本次报告后，其余候选路径上的旧报告位置（B33-F1）。
     *
     * 双路径回退下 App 读端按第一条可读路径短路取报告（`cat A || cat B`）：若之前的写
     * 曾退到第二条路径、本开机内首选路径恢复可写，死路径上会残留旧代次报告并被持续读到
     * ——isStale 只按开机时刻判断，同开机内拦不住。写定后对其余路径 best-effort
     * 删除旧报告，保证任意时刻每进程至多一份有效报告。
     *
     * 返回按候选顺序排列、不含 [writtenPath] 的其余路径（[process] 未收录时为空）；
     * 删除由调用方完成，本函数只收敛路径知识，不做 IO。
     */
    fun stalePaths(process: String, writtenPath: String): List<String> =
        paths(process).filter { it != writtenPath }
}
