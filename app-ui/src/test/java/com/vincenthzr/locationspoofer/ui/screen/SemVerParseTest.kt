package com.vincenthzr.locationspoofer.ui.screen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerParseTest {
    // ---------- 验收基线：既有 v 前缀 semver 行为不变 ----------
    @Test
    fun `v-prefixed and plain semver comparisons keep existing behavior`() {
        assertTrue(isNewerVersion("v4.0.2", "4.0.1"))
        assertTrue(isNewerVersion("4.0.2", "4.0.1"))
        assertTrue(isNewerVersion("4.1.0", "4.0.9"))
        assertTrue(isNewerVersion("5.0.0", "4.9.9"))
        assertFalse(isNewerVersion("4.0.1", "4.0.1"))
        assertFalse(isNewerVersion("4.0.0", "4.0.1"))
        assertFalse(isNewerVersion("4.0.1", "4.1"))
    }

    // ---------- 子问题 1：非法核心段不再静默归 0，保守返回 false ----------
    @Test
    fun `non-numeric core returns false instead of silent zero`() {
        // "release-4.0.2" 旧逻辑解析为 0.0.0-prerelease(1)，对 current=4.0.1 会误判
        assertFalse(isNewerVersion("release-4.0.2", "4.0.1"))
        assertNull(SemVer.parse("release-4.0.2"))
        assertNull(SemVer.parse("release"))
        assertNull(SemVer.parse("4.x.2"))
        assertNull(SemVer.parse(""))
        assertNull(SemVer.parse("v"))
        assertNull(SemVer.parse("4."))
        assertNull(SemVer.parse(".4"))
        // 核心段溢出 Int 也视为解析失败
        assertNull(SemVer.parse("99999999999.0.0"))
        // 非法 current 同样保守返回 false
        assertFalse(isNewerVersion("4.0.2", "release-4.0.1"))
    }

    @Test
    fun `valid formats still parse including short and underscore prerelease`() {
        assertTrue(SemVer.parse("4") != null)
        assertTrue(SemVer.parse("4.0") != null)
        val underscore = SemVer.parse("4.0.0_preview_1")
        assertTrue(underscore != null)
        assertTrue(underscore!!.isPrerelease)
        assertTrue(underscore.prereleaseNumber == 1)
    }

    // ---------- 子问题 2：无数字后缀互判不再相等 ----------
    @Test
    fun `numeric prerelease numbers still compare by number`() {
        assertTrue(isNewerVersion("4.0.0-preview.2", "4.0.0-preview.1"))
        assertFalse(isNewerVersion("4.0.0-preview.1", "4.0.0-preview.2"))
        assertFalse(isNewerVersion("4.0.0-preview.1", "4.0.0-preview.1"))
    }

    @Test
    fun `digit-less suffixes no longer compare equal`() {
        // 旧逻辑两者 prereleaseNumber 均兜底为 1，互判相等
        assertTrue(isNewerVersion("4.0.0-rc", "4.0.0-beta"))
        assertFalse(isNewerVersion("4.0.0-beta", "4.0.0-rc"))
        assertFalse(isNewerVersion("4.0.0-beta", "4.0.0-beta"))
    }

    @Test
    fun `mixed digit-less suffixes break ties by label then number`() {
        // 后缀相同则序号分出胜负
        assertTrue(isNewerVersion("4.0.0-beta.2", "4.0.0-beta"))
        assertFalse(isNewerVersion("4.0.0-beta", "4.0.0-beta.2"))
        // 序号同、后缀不同则字典序兜底，不同后缀不再视作同一版本
        assertFalse(isNewerVersion("4.0.0-alpha", "4.0.0-beta"))
        assertFalse(isNewerVersion("4.0.0-beta.1", "4.0.0-rc.1"))
        assertTrue(isNewerVersion("4.0.0-rc.1", "4.0.0-beta.1"))
        // 正式版对任意同核心预览版恒更新
        assertTrue(isNewerVersion("4.0.0", "4.0.0-beta"))
        assertFalse(isNewerVersion("4.0.0-beta", "4.0.0"))
    }
}
