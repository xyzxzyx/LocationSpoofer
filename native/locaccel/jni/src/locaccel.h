// locaccel — system-level step/cadence spoofing engine (4.0.0 rebuild of v3 liblocation_accel.so).
//
// Architecture (ported from v3 Ghidra decompilation, cleaned up):
//   - hook target: android::SensorService::SensorEventConnection::sendEvents in
//     /system/lib64/libsensorservice.so, replaced via ShadowHook (hook_func_addr_2).
//     Unlike v3 (entry trampoline + 3 inline intercepts with lease write-back),
//     this rebuild performs the whole batch rewrite inside the replacement and
//     forwards the modified batch to the original — fewer fragile inline hooks.
//   - engine: Snapshot (cadence/step-base/gate), StepDelivery per target uid,
//     appendSteps forges STEP_COUNTER / STEP_DETECTOR events; real step events are
//     neutralized by sensor_id = -1 (dropped by sendEvents' own filter).
//   - ROM drift adaptation: target location is symbol-first, then typeinfo-string →
//     vtable → constructor analysis (see locate.cpp).
#pragma once

#include <cstdint>
#include <cstddef>
#include <atomic>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

// ---------------------------------------------------------------------------
// Public JNI-facing API (names kept from v3 SystemAccelNative so the Kotlin
// bridge maps 1:1; installCloud / cloud descriptors are intentionally gone).
// ---------------------------------------------------------------------------
extern "C" {

// (Re)configure the current motion snapshot. Doubles are bit-casts of Java
// doubles; see Snapshot layout below. float[192] is the optional gait waveform.
void accel_configure_sensors(
    bool enable, long baseSteps, double cadenceSpm, double gate,
    long epochNs, long startNs, bool enableWaveform,
    const int32_t* uids, int32_t uidCount,
    const float* waveform, int32_t waveformLen,
    const double* harmonics, int32_t harmonicCount);

// Flattened {handle, type, handle, type, ...} pairs of the device's real
// STEP_COUNTER sensors (from Sensor.mHandle reflection). Filters to type 18,
// dedupes, stores as the StepSensor catalog.
bool accel_configure_step_sensors(const int32_t* pairs, int32_t pairCount);

// Currently configured target uids.
void accel_uids(int32_t* out, int32_t maxOut);

// Uninstall: unintercept and disable.
void accel_disable();

// Diagnostics: [statusCode, installed, hookCount, uidCount, snapshotAgeMs]
// statusCode: 0 ok, 1 install failed, 2 locate failed, 3 hook failed
void accel_diagnostics(long long* out, int32_t maxOut);

} // extern "C"

// ---------------------------------------------------------------------------
// Snapshot layout (offsets mirror v3's appendSteps consumer; 0x20 = baseSteps,
// 0x28 = cadence SPM, 0x30 = gate, 0x38 = epoch ns, 0x40 = session start ns).
// Plain fields guarded by engine_mutex (atomics made Snapshot uncopyable).
// ---------------------------------------------------------------------------
struct Snapshot {
    bool enable = false;
    long epochNs = 0;
    long startNs = 0;
    bool baseSteps_valid = false; // set when baseSteps/cadence/gate are configured
    double baseSteps = 0.0;
    double cadenceSpm = 0.0;
    double gate = 0.0;
    std::unordered_set<int32_t> uids;          // target uids
    std::vector<float> waveform;               // 192 floats, gait template
    std::vector<double> harmonics;             // 8 doubles
    bool waveformEnabled = false;              // accel gait synthesis on/off
    long lastConfiguredMs = 0;
};

// One configured step sensor: real device handle + type (19 = STEP_COUNTER).
struct StepSensor {
    int32_t handle;
    int32_t type;
};

// Per-uid delivery state (v3 StepDelivery): last delivered step count and time.
struct StepDelivery {
    int32_t sensor = -1;           // connection uid (keyed in map)
    long lastSentSteps = 0;
    long lastTimeNs = 0;
    double lastCadenceAtDelivery = 0.0;
    int64_t lastStepsTotal = -1;  // last delivered total (for drop-check)
};

// ASensorEvent on-wire layout (NDK, 0x68 bytes).
struct ASensorEvent {
    int32_t version;      // 0x68 in v3's forged events (size sentinel)
    int32_t sensor;       // sensor handle; -1 = neutralized (dropped downstream)
    int32_t type;         // sensor type
    int32_t reserved0;
    int64_t timestamp;    // elapsedRealtime ns
    float data[20];       // NDK ASensorEvent: 4+4+4+4+8+80 = 0x68 bytes
};
static_assert(sizeof(ASensorEvent) == 0x68, "ASensorEvent layout");

// Sensor type constants (android.hardware.Sensor numbering:
// TYPE_STEP_DETECTOR = 18, TYPE_STEP_COUNTER = 19).
constexpr int32_t kTypeStepCounter = 19;
constexpr int32_t kTypeStepDetector = 18;

// ---------------------------------------------------------------------------
// Hook-target location + engine (locate.cpp / stream.cpp).
// ---------------------------------------------------------------------------
struct HookTargets {
    void* sendEvents = nullptr;      // image vaddr of sendEvents
    long sendEventsFileOffset = 0;
    uint64_t writeStubOffset = 0;    // image vaddr of the SensorEventQueue::write PLT stub
    size_t uidOffset = 0;            // SensorEventConnection.uid field offset (probed)
    size_t bufferOffset = 0x140;     // connection field: pending batch buffer
    size_t countOffset = 0x148;      // connection field: pending batch count
    size_t channelOffset = 0x30;     // connection field: sp<BitTube> channel
    size_t mutexOffset = 0xe8;       // connection field: pthread_mutex_t
};

namespace locaccel {

// Locate hook targets in the loaded libsensorservice.so image.
// Returns true and fills out on success; false + error string on failure.
// NOTE: must live in namespace locaccel — hooks.cpp calls it from inside the
// namespace; a global declaration here makes the call resolve to ::locate_targets
// and dlopen fails with an unresolved symbol (seen on device 2026-11-16).
bool locate_targets(const char* libraryPath, HookTargets* out, std::string* error);

// Load the engine and hook libsensorservice.so. Returns the compatibility
// status string ("installed" on success, failure reason otherwise).
// C++ linkage on purpose: returns std::string (extern "C" + user-defined return
// type is an ABI warning and both callers are the JNI wrappers in hooks.cpp).
std::string accel_install(const char* libraryPath);
std::string accel_compatibility_status();

std::mutex& engine_mutex();
Snapshot& snapshot();
Snapshot copy_snapshot();
std::vector<StepSensor>& step_sensors();
std::unordered_map<int32_t, StepDelivery>& deliveries();
bool can_deliver(const Snapshot& s, int32_t uid, long nowNs);
long target_steps(const Snapshot& s, long nowNs);
// Neutralize real step events (type 18/19) in a pending buffer, in place.
int32_t filter_pending_steps(ASensorEvent* events, int32_t count);
// Build forged step events for one uid. handle/sensorType identify the catalog
// sensor this call serves; counter events are deduped per tick across sensors.
int32_t build_forged(const Snapshot& s, int32_t uid, long nowNs,
                     const std::vector<StepSensor>& sensors, int32_t handle,
                     int32_t sensorType, ASensorEvent* out, int32_t maxOut);
// Replace accel-ish events (types 1/10/35) with a synthetic gait oscillation
// at the configured cadence 鈥?the fallback for apps that self-count steps
// from accelerometer data instead of registering TYPE_STEP_COUNTER.
int32_t rewrite_accel_events(ASensorEvent* events, int32_t count,
                             const Snapshot& s, long nowNs);
void clear_deliveries();

} // namespace locaccel

