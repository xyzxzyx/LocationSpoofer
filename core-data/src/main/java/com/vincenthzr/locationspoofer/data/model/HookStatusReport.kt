package com.vincenthzr.locationspoofer.data.model

import org.json.JSONObject

/**
 * 全局方案某个系统进程写出的 Hook 运行状态报告（格式见 xposed 模块的 `diagnostics/HookStatus`）。
 *
 * 代次字段（format/generation/loadKind/pid）是写端 HookStatus.kt:185-188 恒写（put("format")/
 * put("generation")/put("load_kind")/put("pid")，行号为本会话实际核验值）；旧诊断报告缺这些键时
 * 为 null。状态页展示代次/热重载标记属 app-ui 范围，本模型只保证字段可读可用。
 */
data class HookStatusReport(
    /** xposed 模块 `SystemProcess` 的枚举名：SYSTEM_SERVER / PHONE / BLUETOOTH；旧报告缺键时为占位名 */
    val process: String,
    val updatedAt: Long,
    val vendorId: String,
    val system: String,
    /** 配置通道与发布时刻，未收到配置时为空；字段名兼容旧诊断报告。 */
    val configPath: String,
    val configModified: Long,
    /** 报告格式版本，写端 xposed 模块 HookStatus 的 FORMAT_VERSION（HookStatus.kt:185 put("format")）；旧报告缺键时为 null */
    val format: Int? = null,
    /** 本次开机进程代次 UUID（HookStatus.kt:186 put("generation")）；旧报告缺键时为 null */
    val generation: String? = null,
    /** 加载方式："hot-reload" / "initial"（HookStatus.kt:187 put("load_kind")）；旧报告缺键时为 null */
    val loadKind: String? = null,
    /** 写报告进程的 PID（HookStatus.kt:188 put("pid")）；旧报告缺键时为 null */
    val pid: Int? = null,
    val components: List<Component>,
    val errors: List<String>
) {
    enum class State {
        /**
         * 找到了类并挂上了方法。个别方法名 ×0 是正常的：Hook 代码为兼容不同 Android 版本会同时列出新旧方法名，
         * 每个系统上只有其中一部分存在
         */
        HOOKED,
        /** 找到了类，但一个方法都没挂上 */
        NO_METHODS,
        /** 各层都查找过，没找到实现类 */
        NOT_FOUND,
        /** 还没轮到查找（服务可能稍后才启动） */
        PENDING
    }

    data class Component(
        /** xposed 模块 `SystemComponent` 的枚举名 */
        val name: String,
        val found: Boolean,
        val searched: Boolean,
        val className: String,
        val source: String,
        /** 方法名 → 实际挂上的重载数，0 表示该系统版本上没有这个方法 */
        val methods: Map<String, Int>
    ) {
        val state: State
            get() = when {
                !found -> if (searched) State.NOT_FOUND else State.PENDING
                methods.values.none { it > 0 } -> State.NO_METHODS
                else -> State.HOOKED
            }
    }

    val hookedCount: Int get() = components.count { it.state == State.HOOKED }

    /** 报告写于本次开机之前；这只能说明尚未读到新报告，不能据此断定模块未生效 */
    fun isStale(bootTimeMs: Long): Boolean = updatedAt < bootTimeMs

    companion object {
        /** process/name 缺失或为空时的占位名（元素级容错：不因单个字段漂移丢弃整条报告/组件） */
        private const val UNKNOWN_PLACEHOLDER = "UNKNOWN"

        /**
         * 逐键容错解析：仅当整体不是 JSON（root 命令失败输出 "ERROR"/""/非 JSON 文本）时返回 null；
         * 单个元素的形状漂移（缺 name、errors 混入 null/数字、缺 process 等）保留其余可解析数据。
         */
        fun parse(text: String): HookStatusReport? = try {
            val json = JSONObject(text.trim())
            val vendor = json.optJSONObject("vendor") ?: JSONObject()
            val components = json.optJSONArray("components")
            val errors = json.optJSONArray("errors")
            HookStatusReport(
                process = json.optString("process").ifEmpty { UNKNOWN_PLACEHOLDER },
                updatedAt = json.optLong("updated_at"),
                vendorId = vendor.optString("id"),
                system = json.optString("system"),
                configPath = json.optJSONObject("config")?.optString("path").orEmpty(),
                configModified = json.optJSONObject("config")?.optLong("modified") ?: 0L,
                // 旧诊断报告无这些代次键（写端 HookStatus.kt:185-188 新增），缺键即 null
                format = json.formatVersion(),
                generation = json.optStringOrNull("generation"),
                loadKind = json.optStringOrNull("load_kind"),
                pid = json.pidOrNull(),
                components = (0 until (components?.length() ?: 0)).mapNotNull { i ->
                    // 元素非对象（形状漂移）时跳过该条目，不丢整个报告
                    val c = components!!.optJSONObject(i) ?: return@mapNotNull null
                    val methods = c.optJSONObject("methods")
                    Component(
                        // optString 缺键返回 ""，给占位名而不是丢组件
                        name = c.optString("name").ifEmpty { UNKNOWN_PLACEHOLDER },
                        found = c.optBoolean("found"),
                        searched = c.optBoolean("searched"),
                        className = c.optString("class"),
                        source = c.optString("source"),
                        methods = methods?.keys()?.asSequence()?.associateWith { methods.optInt(it) }.orEmpty()
                    )
                },
                errors = (0 until (errors?.length() ?: 0)).mapNotNull { i ->
                    // JSON null 元素跳过；标量（数字/布尔等）经 optString 转成字符串可接受
                    if (errors!!.isNull(i)) null else errors.optString(i)
                }
            )
        } catch (_: Exception) {
            null
        }

        /** 旧报告缺 "format" 键（或为 null）时为 null；有值时读为 Int。android.jar 的 org.json 无 optIntegerObject，不能用 has+optInt 区分 0 与缺键 */
        private fun JSONObject.formatVersion(): Int? =
            if (has("format") && !isNull("format")) optInt("format") else null

        /** 键缺失时 android.jar 的 isNull 返回 true 而 20231013 返回 false，两者都用 optString 补判，缺键即 null */
        private fun JSONObject.optStringOrNull(key: String): String? =
            if (!has(key) || isNull(key)) null else optString(key)

        /** 同 [optStringOrNull]，"pid" 有值时读为 Int */
        private fun JSONObject.pidOrNull(): Int? =
            if (!has("pid") || isNull("pid")) null else optInt("pid")
    }
}
