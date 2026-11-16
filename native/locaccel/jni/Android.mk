# locaccel — system-level step/cadence spoofing engine (4.0.0 rebuild).
# Prebuilt libshadowhook.so ships next to the module APK; ndk-build copies both
# into libs/$(TARGET_ARCH_ABI)/ for APK packaging.
LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := shadowhook
LOCAL_SRC_FILES := libs/$(TARGET_ARCH_ABI)/libshadowhook.so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := location_accel
LOCAL_SRC_FILES := src/elf64.cpp src/locate.cpp src/stream.cpp src/hooks.cpp
LOCAL_C_INCLUDES := $(LOCAL_PATH)/src
LOCAL_LDLIBS := -llog
LOCAL_SHARED_LIBRARIES := shadowhook
# JNI entries (Java_*) must stay default-visible for the dynamic linker.
include $(BUILD_SHARED_LIBRARY)
