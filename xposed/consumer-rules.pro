# :xposed 模块的 consumer ProGuard/R8 规则（经 xposed/build.gradle.kts 的
# consumerProguardFiles 随模块传递给消费方的 R8——当前唯一消费方 :app，
# app/build.gradle.kts 的 implementation(project(":xposed"))）。
# 此前这条 keep 只存在于 :app 的 proguard-rules.pro，规则寄生于 :app 配置：
# :app R8 配置重构/新增消费方时会静默丢失，故迁入模块自身。

# Xposed 入口类 LocationHooker 只被 META-INF/xposed/java_init.list 文本引用、
# R8 不可见；包内唯一引用闭环无外部根，整包 keep 防止入口类与反射引用被剥离。
-keep class com.vincenthzr.locationspoofer.xposed.** { *; }
