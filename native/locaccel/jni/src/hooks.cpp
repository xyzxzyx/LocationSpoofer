// Hook installation, sendEvents replacement, uid probing and JNI entries.
//
// The replacement for SensorEventConnection::sendEvents (pull-model ROM):
//   1. probe the connection uid offset on early calls (the first flushed
//      connection belongs to system_server itself, uid = 1000, created by
//      our own heartbeat registration)
//   2. if this connection's uid is a configured target: neutralize real step
//      events (type 18/19) in the pending buffer under the connection mutex
//   3. run the original (writes remaining real events, resets the count)
//   4. append forged step events through the SensorEventQueue::write PLT
//      stub (calling the stub directly also handles lazy binding)
#include "locaccel.h"

#include <android/log.h>
#include <ctime>
#include <cstring>
#include <jni.h>
#include <link.h>
#include <map>
#include <pthread.h>

namespace locaccel {

// ---- ShadowHook 2.0.1 (linked against bundled libshadowhook.so) ----
extern "C" {
int shadowhook_init(unsigned int mode, int debug_mode);
void* shadowhook_hook_func_addr_2(void* func_addr, void* hook_func, void** orig_func,
                                  int count);
// 卸载 shadowhook_hook_func_addr_2 返回的 stub（此前误用 shadowhook_unintercept
// 并传入 orig 指针——该 API 只接受 intercept_* 系列返回的 stub，hook 从未真正卸掉）
int shadowhook_unhook(void* handle);
}

namespace {

constexpr int kProbeSamples = 96;
constexpr const char* kLibraryName = "/system/lib64/libsensorservice.so";

HookTargets g_targets;
// orig 指针与 write 桩会被 accel_disable 置空，而 sendEvents_hook 可能在 SensorService
// 多个 flush 线程里并发运行——必须原子读写，disable 竞态下不接空指针
std::atomic<void*> g_origSendEvents{nullptr};
std::atomic<void*> g_writeStub{nullptr};    // runtime address of the write PLT stub
std::atomic<size_t> g_uidOffset{0};
std::atomic<int> g_probeCalls{0};
std::atomic<bool> g_installed{false};
std::atomic<void*> g_hookHandle{nullptr};   // shadowhook stub handle，卸载用

// g_status 会被 install 线程与 hook 线程（probe fallback）并发写，加锁串行化
std::mutex g_statusMtx;
std::string g_status = "not_attempted";

void set_status(const char* s) {
    std::lock_guard<std::mutex> lk(g_statusMtx);
    g_status = s;
}

std::string get_status() {
    std::lock_guard<std::mutex> lk(g_statusMtx);
    return g_status;
}

// offset -> {flushes showing 1000 (system uid), flushes showing a plausible app uid}
// 多条 SensorEventConnection 可并发进入 probe，std::map 并发插入是 UB
// （曾在 system_server 内构成崩溃面），访问必须持锁
std::mutex g_probeMtx;
std::map<size_t, std::pair<int, int>> g_probeHits;

int32_t readUidAt(void* conn, size_t off) {
    return *reinterpret_cast<const int32_t*>(reinterpret_cast<const uint8_t*>(conn) + off);
}

struct LibBase {
    uint64_t base = 0;
    uint64_t loadVaddr = 0;
};

int onPhdr(struct dl_phdr_info* info, size_t, void* data) {
    LibBase* lb = static_cast<LibBase*>(data);
    if (info->dlpi_name && strcmp(info->dlpi_name, kLibraryName) == 0) {
        lb->base = info->dlpi_addr;
        for (int i = 0; i < info->dlpi_phnum; ++i) {
            if (info->dlpi_phdr[i].p_type == PT_LOAD) {
                lb->loadVaddr = info->dlpi_phdr[i].p_vaddr;
                break;
            }
        }
        return 1;
    }
    return 0;
}

// Probe: the uid field offset. The heartbeat connection belongs to
// system_server itself (uid = 1000) and is flushed at 15 Hz, so the offset
// carrying 1000 accumulates hits across flushes; app connections validate the
// candidate by showing a plausible app uid (>= 10000) at the same offset.
// Scan range starts at 0x38 — the ctor-confirmed mUid slot on ColorOS16/
// Android16 (str w21,[x20,#0x38]) — and extends past the v3 legacy 0xf8.
void probe_uid_offset(void* conn) {
    if (g_uidOffset.load(std::memory_order_relaxed) != 0) return;
    if (g_probeCalls.fetch_add(1, std::memory_order_relaxed) + 1 > kProbeSamples) {
        g_uidOffset.store(0x38, std::memory_order_relaxed); // disassembly-confirmed on ColorOS16/Android16
        set_status("uid-probe-fallback");
        return;
    }
    const uint8_t* p = reinterpret_cast<const uint8_t*>(conn);
    // 本条连接的扫描结果先攒在局部，再持锁并入全局并做命中判定：
    // 不同连接的 flush 线程并发进入时，std::map 的并发插入/重平衡是 UB
    std::map<size_t, std::pair<int, int>> localHits;
    for (size_t off = 0x38; off <= 0x180; off += 4) {
        const int32_t v = *reinterpret_cast<const int32_t*>(p + off);
        if (v == 1000) {
            localHits[off].first++;
        } else if (v >= 10000 && v < 200000) {
            localHits[off].second++;
        }
    }
    std::lock_guard<std::mutex> lk(g_probeMtx);
    for (const auto& local : localHits) {
        auto& agg = g_probeHits[local.first];
        agg.first += local.second.first;
        agg.second += local.second.second;
        if (agg.first >= 3 && agg.second >= 1) {
            g_uidOffset.store(local.first, std::memory_order_relaxed);
            set_status("uid-probe-ok");
            return;
        }
    }
}

int sendEvents_hook(void* conn) {
    probe_uid_offset(conn);

    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    const long nowNs = static_cast<long>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;

    Snapshot snap;
    std::vector<StepSensor> sensors;
    int32_t uid = -1;
    bool target = false;
    const size_t uidOffset = g_uidOffset.load(std::memory_order_relaxed);
    if (uidOffset != 0) {
        snap = copy_snapshot();
        {
            std::lock_guard<std::mutex> lk(engine_mutex());
            sensors = step_sensors();
        }
        uid = readUidAt(conn, uidOffset);
        target = snap.enable && snap.uids.count(uid) > 0;
    }

    if (target) {
        uint8_t* connBytes = reinterpret_cast<uint8_t*>(conn);
        auto* mtx = reinterpret_cast<pthread_mutex_t*>(connBytes + g_targets.mutexOffset);
        pthread_mutex_lock(mtx);
        int32_t count = *reinterpret_cast<int32_t*>(connBytes + g_targets.countOffset);
        if (count > 0) {
            auto* buf = reinterpret_cast<ASensorEvent*>(
                *reinterpret_cast<void**>(connBytes + g_targets.bufferOffset));
            if (buf) {
                count = filter_pending_steps(buf, count);
                // Gait synthesis on the accel stream: apps that self-count
                // steps (hardened-SDK pedometers) pick up the periodic peaks.
                rewrite_accel_events(buf, count, snap, nowNs);
                *reinterpret_cast<int32_t*>(connBytes + g_targets.countOffset) = count;
            }
        }
        pthread_mutex_unlock(mtx);
    }

    // disable 竞态防护：accel_disable 会先 unhook 再置空指针，已进入 hook 的线程
    // 必须原子读取且容忍空值（unhook 后还可能有一轮在途调用）
    const auto origFn =
        reinterpret_cast<int (*)(void*)>(g_origSendEvents.load(std::memory_order_relaxed));
    if (origFn == nullptr) return 0;
    const int r = origFn(conn);

    if (target) {
        void* writeStub = g_writeStub.load(std::memory_order_relaxed);
        if (writeStub != nullptr) {
            Snapshot s2 = copy_snapshot();
            if (can_deliver(s2, uid, nowNs) && !sensors.empty()) {
                for (const auto& sensor : sensors) {
                    if (sensor.type != kTypeStepCounter) continue;
                    ASensorEvent forged[8];
                    const int32_t n = build_forged(s2, uid, nowNs, sensors, sensor.handle,
                                                   sensor.type, forged, 8);
                    if (n > 0) {
                        auto writeFn = reinterpret_cast<ssize_t (*)(void*, ASensorEvent const*,
                                                                    size_t)>(writeStub);
                        writeFn(reinterpret_cast<uint8_t*>(conn) + g_targets.channelOffset,
                                forged, n);
                    }
                }
            }
        }
    }
    return r;
}

} // namespace

// ---- public API ----
std::string accel_install(const char* libraryPath) {
    if (g_installed.load(std::memory_order_relaxed)) return get_status();
    HookTargets t;
    std::string err;
    if (!locate_targets(libraryPath, &t, &err)) {
        set_status(("locate-failed: " + err).c_str());
        return get_status();
    }

    LibBase lb;
    if (dl_iterate_phdr(onPhdr, &lb) != 1 || lb.base == 0) {
        set_status("loaded-entry-mismatch");
        return get_status();
    }

    if (shadowhook_init(0, 0) != 0) {
        set_status("shadowhook-init-failed");
        return get_status();
    }

    const uint64_t sendEventsRuntime =
        lb.base + (reinterpret_cast<uint64_t>(t.sendEvents) - lb.loadVaddr);
    const uint64_t writeStubRuntime =
        lb.base + (t.writeStubOffset - lb.loadVaddr);

    void* orig = nullptr;
    void* handle = shadowhook_hook_func_addr_2(
        reinterpret_cast<void*>(sendEventsRuntime),
        reinterpret_cast<void*>(sendEvents_hook), &orig, 4);
    if (handle == nullptr || orig == nullptr) {
        set_status("send-hook-install-failed");
        return get_status();
    }
    g_origSendEvents.store(orig, std::memory_order_relaxed);
    g_hookHandle.store(handle, std::memory_order_relaxed);
    g_targets = t;
    g_targets.sendEvents = reinterpret_cast<void*>(sendEventsRuntime);
    g_writeStub.store(reinterpret_cast<void*>(writeStubRuntime), std::memory_order_relaxed);
    g_installed.store(true, std::memory_order_relaxed);
    set_status("installed");
    return get_status();
}

extern "C" void accel_configure_sensors(
    bool enable, long baseSteps, double cadenceSpm, double gate,
    long epochNs, long startNs, bool enableWaveform,
    const int32_t* uids, int32_t uidCount,
    const float* waveform, int32_t waveformLen,
    const double* harmonics, int32_t harmonicCount) {
    std::lock_guard<std::mutex> lk(engine_mutex());
    Snapshot& s = snapshot();
    s.enable = enable;
    s.epochNs = epochNs;
    s.startNs = startNs;
    s.baseSteps = static_cast<double>(baseSteps);
    s.cadenceSpm = cadenceSpm;
    s.gate = gate;
    s.baseSteps_valid = true;
    s.uids.clear();
    for (int32_t i = 0; i < uidCount; ++i) s.uids.insert(uids[i]);
    s.waveform.assign(waveform, waveform + (waveformLen > 0 ? waveformLen : 0));
    s.harmonics.assign(harmonics, harmonics + (harmonicCount > 0 ? harmonicCount : 0));
    s.waveformEnabled = enableWaveform;
    s.lastConfiguredMs = static_cast<long>(::time(nullptr));
    if (!enable) clear_deliveries();
}

extern "C" bool accel_configure_step_sensors(const int32_t* pairs, int32_t pairCount) {
    std::vector<StepSensor> out;
    for (int32_t i = 0; i + 1 < pairCount; i += 2) {
        const int32_t handle = pairs[i];
        const int32_t type = pairs[i + 1];
        if (type != kTypeStepCounter) continue;
        bool dup = false;
        for (const auto& s : out) {
            if (s.handle == handle && s.type == type) { dup = true; break; }
        }
        if (!dup) out.push_back({handle, type});
    }
    {
        std::lock_guard<std::mutex> lk(engine_mutex());
        step_sensors() = out;
        if (out.empty()) clear_deliveries();
    }
    return !out.empty();
}

extern "C" void accel_uids(int32_t* out, int32_t maxOut) {
    std::lock_guard<std::mutex> lk(engine_mutex());
    int32_t i = 0;
    for (int32_t u : snapshot().uids) {
        if (i >= maxOut) break;
        out[i++] = u;
    }
}

extern "C" void accel_disable() {
    // 先取走 handle 并 unhook，再置空 orig/writeStub：sendEvents_hook 里对三个指针
    // 的读取都是原子操作，在途调用看到 nullptr 会安全退出（见 sendEvents_hook）
    void* handle = g_hookHandle.exchange(nullptr);
    if (handle != nullptr) {
        shadowhook_unhook(handle);
        g_origSendEvents.store(nullptr, std::memory_order_relaxed);
        g_writeStub.store(nullptr, std::memory_order_relaxed);
        g_installed.store(false, std::memory_order_relaxed);
    }
    std::lock_guard<std::mutex> lk(engine_mutex());
    snapshot().enable = false;
    clear_deliveries();
}

extern "C" void accel_diagnostics(long long* out, int32_t maxOut) {
    if (maxOut < 6) return;
    // statusCode 语义按 locaccel.h 的约定落地：0 ok / 2 定位失败 / 3 hook 失败 / 1 其他
    // （此前一律 0/1，且 probe fallback 把 status 改写成 uid-probe-fallback 后，
    // 已成功安装会被误报为失败）
    const std::string st = get_status();
    long long code;
    if (g_installed.load(std::memory_order_relaxed)) {
        code = 0;
    } else if (st.rfind("locate-failed", 0) == 0 || st == "loaded-entry-mismatch" ||
               st == "write-reloc-missing") {
        code = 2;
    } else if (st == "send-hook-install-failed" || st == "shadowhook-init-failed") {
        code = 3;
    } else {
        code = 1;
    }
    out[0] = code;
    out[1] = g_installed.load(std::memory_order_relaxed) ? 1 : 0;
    out[2] = g_origSendEvents.load(std::memory_order_relaxed) != nullptr ? 1 : 0;
    out[3] = static_cast<long long>(g_uidOffset.load(std::memory_order_relaxed));
    out[4] = g_probeCalls.load(std::memory_order_relaxed);
    out[5] = static_cast<long long>(snapshot().uids.size());
}

std::string accel_compatibility_status() {
    return get_status();
}

} // namespace locaccel

// ---- JNI entries (class name matches the Kotlin bridge) ----
extern "C" {

jstring Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_install(
    JNIEnv* env, jclass, jstring path) {
    // Kotlin 桥声明返回 String：JNI 侧必须返回 jstring（NewStringUTF），
    // 直接把 const char* 扔回去会被 ART 当 jobject 解码——要么 VM 崩溃，
    // 要么在垃圾对象上调 String 方法导致功能失效
    if (!path) return env->NewStringUTF("null-path");
    const char* utf = env->GetStringUTFChars(path, nullptr);
    const std::string status = locaccel::accel_install(utf);
    env->ReleaseStringUTFChars(path, utf);
    return env->NewStringUTF(status.c_str());
}

void Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_configureSensors(
    JNIEnv* env, jclass, jboolean enable, jlong baseSteps, jdouble cadence, jdouble gate,
    jlong epochNs, jlong startNs, jboolean enableWaveform, jintArray uids,
    jfloatArray waveform, jdoubleArray harmonics) {
    int32_t uidCount = 0;
    const int32_t* uidPtr = nullptr;
    if (uids) {
        uidCount = env->GetArrayLength(uids);
        uidPtr = env->GetIntArrayElements(uids, nullptr);
    }
    int32_t waveLen = 0;
    const float* wavePtr = nullptr;
    if (waveform) {
        waveLen = env->GetArrayLength(waveform);
        wavePtr = env->GetFloatArrayElements(waveform, nullptr);
    }
    int32_t harmCount = 0;
    const double* harmPtr = nullptr;
    if (harmonics) {
        harmCount = env->GetArrayLength(harmonics);
        harmPtr = env->GetDoubleArrayElements(harmonics, nullptr);
    }
    locaccel::accel_configure_sensors(
        enable == JNI_TRUE, baseSteps, cadence, gate, epochNs, startNs,
        enableWaveform == JNI_TRUE, uidPtr, uidCount, wavePtr, waveLen, harmPtr, harmCount);
    if (uids) env->ReleaseIntArrayElements(uids, const_cast<int32_t*>(uidPtr), JNI_ABORT);
    if (waveform)
        env->ReleaseFloatArrayElements(waveform, const_cast<float*>(wavePtr), JNI_ABORT);
    if (harmonics)
        env->ReleaseDoubleArrayElements(harmonics, const_cast<double*>(harmPtr), JNI_ABORT);
}

jboolean
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_configureStepSensors(
    JNIEnv* env, jclass, jintArray pairs) {
    if (!pairs) return JNI_FALSE;
    const int32_t count = env->GetArrayLength(pairs);
    jint* elems = env->GetIntArrayElements(pairs, nullptr);
    const bool ok = locaccel::accel_configure_step_sensors(elems, count);
    env->ReleaseIntArrayElements(pairs, elems, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

jintArray Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_uids(
    JNIEnv* env, jclass) {
    int32_t out[64] = {0};
    locaccel::accel_uids(out, 64);
    jintArray arr = env->NewIntArray(64);
    env->SetIntArrayRegion(arr, 0, 64, out);
    return arr;
}

void Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_disable(JNIEnv*,
                                                                                jclass) {
    locaccel::accel_disable();
}

jlongArray Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_diagnostics(
    JNIEnv* env, jclass) {
    jlong out[8] = {0};
    locaccel::accel_diagnostics(reinterpret_cast<long long*>(out), 8);
    jlongArray arr = env->NewLongArray(8);
    env->SetLongArrayRegion(arr, 0, 8, out);
    return arr;
}

jstring
Java_com_vincenthzr_locationspoofer_xposed_hooks_SystemAccelNative_compatibilityStatus(
    JNIEnv* env, jclass) {
    const std::string status = locaccel::accel_compatibility_status();
    return env->NewStringUTF(status.c_str());
}

} // extern "C"
