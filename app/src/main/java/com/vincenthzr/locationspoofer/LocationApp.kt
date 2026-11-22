package com.vincenthzr.locationspoofer

import android.app.Application
import com.amap.api.location.AMapLocationClient
import com.amap.api.maps.MapsInitializer
import com.amap.api.services.core.ServiceSettings
import com.google.android.libraries.places.api.Places
import com.vincenthzr.locationspoofer.di.appModules
import com.vincenthzr.locationspoofer.utils.XposedModuleStatus
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

class LocationApp : Application(), XposedServiceHelper.OnServiceListener {

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        MapsInitializer.updatePrivacyShow(this, true, true)
        MapsInitializer.updatePrivacyAgree(this, true)
        ServiceSettings.updatePrivacyShow(this, true, true)
        ServiceSettings.updatePrivacyAgree(this, true)
        AMapLocationClient.updatePrivacyShow(this, true, true)
        AMapLocationClient.updatePrivacyAgree(this, true)

        applyMapSdkKeys(this)

        try {
            com.baidu.mapapi.SDKInitializer.setAgreePrivacy(this, true)
            com.baidu.mapapi.SDKInitializer.setCoordType(com.baidu.mapapi.CoordType.GCJ02)
            com.baidu.mapapi.SDKInitializer.initialize(this)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val googleApiKey = prefs.getString("google_api_key", "")
        if (!Places.isInitialized() && !googleApiKey.isNullOrBlank()) {
            try {
                // 旧版 Places API 已不对新项目开放，必须走 Places API (New)
                Places.initializeWithNewPlacesApiEnabled(this, googleApiKey)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        startKoin {
            androidLogger()
            androidContext(this@LocationApp)
            modules(appModules)
        }

        // Create the config publisher before registering; it observes the current service and rebinds.
        org.koin.java.KoinJavaComponent.get<com.vincenthzr.locationspoofer.utils.ConfigManager>(
            com.vincenthzr.locationspoofer.utils.ConfigManager::class.java
        )
        Thread {
            try {
                XposedServiceHelper.registerListener(this@LocationApp)
            } catch (e: Throwable) {
                e.printStackTrace()
            }
        }.start()
    }

    override fun onServiceBind(service: XposedService) {
        XposedModuleStatus.update(service)
    }

    override fun onServiceDied(service: XposedService) {
        XposedModuleStatus.clear(service)
    }

    companion object {
        /**
         * 把当前 SharedPreferences 里的三家地图 Key 重新喂给各 SDK 静态入口（B21-F1）。
         * Key 变更（设置页/导入完成）后再次调用即可生效，不再要求重启应用：
         * MapsInitializer/AMapLocationClient/ServiceSettings/SDKInitializer.setApiKey 都是幂等静态注册。
         *
         * 放在 companion object 并加 @JvmStatic：编译产物成为 LocationApp 类上的 public static
         * 方法，MainViewModelSettings.reapplyMapSdkKeys 与 MainViewModelDataIO 的导入路径经
         * Class.forName("...LocationApp").getDeclaredMethod("applyMapSdkKeys", Context) 反射才命中
         * （此前是文件顶层函数、编译在 LocationAppKt 上，两处反射必然 NoSuchMethodException 被
         * 静默吞掉，Key 重应用链路实际失效）。
         */
        @JvmStatic
        fun applyMapSdkKeys(context: android.content.Context) {
            val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
            val amapApiKey = prefs.getString("amap_api_key", "") ?: ""
            if (amapApiKey.isNotEmpty()) {
                runCatching { MapsInitializer.setApiKey(amapApiKey) }
                runCatching { AMapLocationClient.setApiKey(amapApiKey) }
                runCatching { ServiceSettings.getInstance().setApiKey(amapApiKey) }
            }
            val baiduApiKey = prefs.getString("baidu_api_key", "") ?: ""
            if (baiduApiKey.isNotEmpty()) {
                runCatching { com.baidu.mapapi.SDKInitializer.setApiKey(baiduApiKey) }
            }
        }
    }
}
