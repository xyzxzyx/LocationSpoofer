package com.vincenthzr.locationspoofer.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 直接用系统的弹窗不会报错，但弹窗会悄悄失去界面缩放和软件内语言，所以在这里拦住 */
class DialogUsageTest {

    // 两条规则共用同一组扫描根（B19-F7 补 service；B19-F2 要求新规则与主扫描根一致，
    // app/app-ui/service 都有 Compose 依赖，漏一个就是新规则自带的 F7 同款盲区）
    private val scanRoots = listOf("src/main/java", "../app/src/main/java", "../service/src/main/java")

    @Test
    fun `软件里的弹窗都用 ScaledDialogs`() {
        val forbidden = listOf(
            "import androidx.compose.ui.window.Dialog\n",
            "androidx.compose.ui.window.Dialog(",
            "import androidx.compose.material3.AlertDialog\n",
            "androidx.compose.material3.AlertDialog("
        )
        assertRootsAreDirectories()
        val offenders = scanRoots.flatMap { root ->
            File(root).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                // 豁免按路径精确匹配（B19-X2）：名字相同但位于其他目录的 ScaledDialogs 不再被放过
                .filter { file ->
                    !invariantSeparatorsPath(file).endsWith("ui/components/ScaledDialogs.kt")
                }
                .filter { file -> file.readText().replace("\r\n", "\n").let { text -> forbidden.any(text::contains) } }
                .map { file -> invariantSeparatorsPath(file) }
                .toList()
        }
        assertEquals(emptyList<String>(), offenders)
    }

    /** 通配符导入 material3.* / ui.window.* 时 Dialog(/AlertDialog( 来源不明（B19-F2）：
     *  此种文件里禁止裸调用，防止绕过 ScaledDialogs 包装。显式 import 项目包装
     *  （components.Dialog/AlertDialog）的文件不在检查范围。 */
    @Test
    fun `通配符导入的文件不得直接调用 Dialog`() {
        // B19-X1 同款 fail-open 防护：CWD 不对时 root 会缺席，先断言存在再扫描
        assertRootsAreDirectories()
        val bareCallPattern = Regex("""(?<![\w.])Dialog\(|(?<![\w.])AlertDialog\(""")
        val offenders = scanRoots.flatMap { root ->
            File(root).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file ->
                    val text = file.readText().replace("\r\n", "\n")
                    val wildcard = text.contains("import androidx.compose.material3.*") ||
                        text.contains("import androidx.compose.ui.window.*")
                    // 显式导入项目包装的文件不算违规：Dialog( 解析到 ScaledDialogs
                    val explicitWrapper = text.contains("import com.vincenthzr.locationspoofer.ui.components.Dialog") ||
                        text.contains("import com.vincenthzr.locationspoofer.ui.components.AlertDialog")
                    wildcard && !explicitWrapper && bareCallPattern.containsMatchIn(text)
                }
                .map { file -> invariantSeparatorsPath(file) }
                .toList()
        }
        assertEquals(emptyList<String>(), offenders)
    }

    private fun assertRootsAreDirectories() {
        scanRoots.forEach { root ->
            assertTrue("scan root is not a directory: $root", File(root).isDirectory)
        }
    }

    private fun invariantSeparatorsPath(file: File): String =
        file.absolutePath.replace('\\', '/')
}
