package com.vincenthzr.locationspoofer.data.model

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * versionName（GitHub tag_name）净化函数的行为契约。
 *
 * 背景：tag_name 可含 '/'（git 层级分组）等路径成分，直接拼
 * "LocationSpoofer_$versionName.apk" 会让下载目标落入子目录，
 * .part 写在下载根目录而 renameTo(target) 永久失败（每次重试都失败）；
 * 含 '../' 时路径还可能解析到下载目录之外。净化后两者都必须不可能。
 */
class GithubReleaseSanitizeTest {

    private fun sanitize(name: String) = sanitizeVersionNameForFileName(name)

    private fun assertSafeFileName(name: String) {
        // 派生文件名必须是 dir 下的单个普通文件名：
        // 不含 '/'、'\\'，也不是 "." / ".." 这类目录别名
        assertTrue("不得含 '/': $name", !name.contains('/'))
        assertTrue("不得含 '\\': $name", !name.contains('\\'))
        assertNotEquals(".", name)
        assertNotEquals("..", name)
        // File(dir, name).parent 必须仍是 dir 本身，即 target 不会落入子目录
        val dir = File("/tmp/download")
        assertEquals(dir, File(dir, name).parentFile)
    }

    @Test
    fun `常规版本号保持不变`() {
        assertEquals("v1.2.3", sanitize("v1.2.3"))
        assertEquals("2.10.0-beta.1", sanitize("2.10.0-beta.1"))
    }

    @Test
    fun `含斜杠的层级 tag 被替换为下划线`() {
        // git 合法允许 release/v1.2 这类分组 tag，直接拼路径会落入子目录
        assertEquals("release_v1.2.3", sanitize("release/v1.2.3"))
        assertSafeFileName(sanitize("release/v1.2.3"))
    }

    @Test
    fun `父目录引用无法逃逸下载目录`() {
        // '../' 逐字符替换后 ".." 不再是独立路径成分，只能停留在文件名内部
        assertSafeFileName(sanitize("../evil"))
        assertSafeFileName(sanitize("..\\..\\evil"))
        // 整串恰好是 "." / ".." 时额外加后缀，避免退化为目录别名
        assertEquals(".._", sanitize(".."))
        assertEquals("._", sanitize("."))
        assertSafeFileName(sanitize(".."))
    }

    @Test
    fun `反斜杠与空白等特殊字符被替换`() {
        assertEquals("v1_2_3", sanitize("v1\\2/3"))
        assertEquals("v1.2__beta_", sanitize("v1.2 (beta)"))
        assertEquals("v1_2", sanitize("v1 2"))
    }

    @Test
    fun `空串与非白名单字符不会产生空文件名`() {
        assertEquals("_", sanitize(""))
        assertSafeFileName(sanitize("版本/1.0"))
    }

    @Test
    fun `净化结果幂等`() {
        val nasty = listOf(
            "release/v1.2.3", "../evil", "..\\..\\evil", "..", ".", "",
            "v1.2 (beta)", "版本/1.0", "a:b*c?d\"e<f>g|h", "v1.2.3"
        )
        for (raw in nasty) {
            val once = sanitize(raw)
            assertEquals("净化结果应幂等: $raw", once, sanitize(once))
            assertSafeFileName(once)
        }
    }
}
