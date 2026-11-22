package com.vincenthzr.locationspoofer.data.model

data class GithubRelease(
    val versionName: String,
    val body: String,
    val downloadUrl: String?,
    val downloadUrl32Bit: String?,
    val publishedAt: String,
    val isPrerelease: Boolean
)

/**
 * versionName（源自 GitHub tag_name）用作下载文件名片段前的净化入口。
 *
 * tag_name 由发布者自由填写，git 允许含 '/'（层级分组）甚至 '../' 等内容；
 * 若直接拼进 "LocationSpoofer_$versionName.apk"：
 *  - 含 '/' 时 target 会落到意外子目录，.part 写在下载根目录而 renameTo(target) 永久失败，
 *    该 release 的下载每次重试都失败并残留子目录；
 *  - 含 '\' 或其他文件系统特殊字符时同样派生出不可用/不一致的文件名。
 *
 * 白名单 [A-Za-z0-9._-] 之外的字符一律替换为 '_'，保证结果：
 *  - 不含 '/' 与 '\\'，派生文件名必然是 dir 下的单个普通文件名；
 *  - 不会整体退化为 "." / ".." 这类目录别名（已额外守卫）。
 * UpdateViewModel.startDownload 在拼接文件名前必须调用本函数。
 */
fun sanitizeVersionNameForFileName(versionName: String): String {
    val replaced = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
    return when (replaced) {
        "" -> "_"
        ".", ".." -> "${replaced}_"
        else -> replaced
    }
}
