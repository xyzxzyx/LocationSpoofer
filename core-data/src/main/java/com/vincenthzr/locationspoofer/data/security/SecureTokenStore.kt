package com.vincenthzr.locationspoofer.data.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 环境数据源 Token（WiGLE / OpenCellID）的加密存储（B11-F3）。
 *
 * 这两个 Token 是完整的 Basic 凭据（WiGLE 的即 base64("API名:API Token")，见 WigleClient.authToken），
 * 泄露等于交出账户控制权，因此从 app_settings 明文文件搬到独立的 EncryptedSharedPreferences
 * （文件名 app_settings_secure），主密钥 AES256_GCM 存在 Android Keystore。
 *
 * 方案说明：androidx.security-crypto 官方已宣示弃用并指向 Tink/Keystore 自管方案，
 * 但 1.1.0 仍随 Google Maven 稳定分发、API 可用；迁 DataStore+Tink 需要引入 Tink 与协程化读取，
 * 改动面远超本次修复，这里先用 1.1.0 把明文止住，后续再评估替换。
 *
 * 迁移兼容：读取前若发现 app_settings 里还留着旧明文键（wigle_api_token/opencellid_api_token），
 * 先回写进加密存储再删除明文键。顺序保证不丢值：先写加密、后删明文，中途被杀最坏留下
 * "两边都有"，下次迁移是幂等的（加密侧已有值就跳过写、只删明文）。
 *
 * 降级策略：极少数机型 Keystore 可能失效（用户清除凭据/系统损坏导致 KEYS_INVALIDATED 等），
 * 创建加密 prefs 失败时退回普通私有 prefs（app_settings_secure_plain）继续可用——
 * 宁可临时回到明文，也不能让 Token 读写抛异常打断启动/设置页。
 */
class SecureTokenStore(context: Context) {
    companion object {
        private const val PREFS_NAME = "app_settings_secure"
        private const val FALLBACK_PREFS_NAME = "app_settings_secure_plain"
        private const val PLAIN_PREFS_NAME = "app_settings"
        private const val KEY_WIGLE_TOKEN = "wigle_api_token"
        private const val KEY_OPENCELLID_TOKEN = "opencellid_api_token"
    }

    /** 旧明文所在的 app_settings：迁移读完即删键，之后不再向它写 Token */
    private val plainPrefs: SharedPreferences =
        context.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences by lazy { createSecurePrefs(context) }

    private fun createSecurePrefs(context: Context): SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        // Keystore 异常时降级为普通私有 prefs：Token 链路（启动校验/查询/设置页）必须保持可用
        e.printStackTrace()
        context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getWigleToken(): String {
        migrateLegacyTokenIfNeeded(KEY_WIGLE_TOKEN)
        return securePrefs.getString(KEY_WIGLE_TOKEN, "") ?: ""
    }

    fun setWigleToken(value: String) = setToken(KEY_WIGLE_TOKEN, value)

    fun getOpencellidToken(): String {
        migrateLegacyTokenIfNeeded(KEY_OPENCELLID_TOKEN)
        return securePrefs.getString(KEY_OPENCELLID_TOKEN, "") ?: ""
    }

    fun setOpencellidToken(value: String) = setToken(KEY_OPENCELLID_TOKEN, value)

    /** 首次读取前把 app_settings 里的旧明文 Token 搬进加密存储并删除明文键（幂等，见类注释） */
    private fun migrateLegacyTokenIfNeeded(key: String) {
        if (!plainPrefs.contains(key)) return
        val legacyValue = plainPrefs.getString(key, "") ?: ""
        if (legacyValue.isNotEmpty() && securePrefs.getString(key, "").isNullOrEmpty()) {
            securePrefs.edit().putString(key, legacyValue).apply()
        }
        plainPrefs.edit().remove(key).apply()
    }

    private fun setToken(key: String, value: String) {
        // 覆盖写入前顺手清掉可能残留的旧明文键（迁移兜底，正常路径 contains 已为 false）
        if (plainPrefs.contains(key)) plainPrefs.edit().remove(key).apply()
        securePrefs.edit().putString(key, value).apply()
    }
}
