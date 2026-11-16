// Engine: Snapshot state, step-event neutralization and forging.
// Ported from v3 liblocation_accel.so Ghidra decompilation (appendSteps /
// StepDelivery / Snapshot semantics), cleaned up for the 4.0.0 pull-model
// SensorService (API 36: pending buffer/count live on the connection).
#include "locaccel.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <ctime>

namespace locaccel {

namespace {

constexpr double kGateFloor = 0.05;   // m/s — below this, no forged steps
constexpr double kMinCadence = 30.0;  // SPM
constexpr double kMaxCadence = 300.0; // SPM
constexpr double kGravity = 9.80665;  // m/s² baseline for accel synthesis

std::mutex g_mutex;
Snapshot g_snapshot;
std::vector<StepSensor> g_stepSensors;
std::unordered_map<int32_t, StepDelivery> g_deliveries;

int64_t nowNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

} // namespace

std::mutex& engine_mutex() { return g_mutex; }
Snapshot& snapshot() { return g_snapshot; }

Snapshot copy_snapshot() {
    std::lock_guard<std::mutex> lk(g_mutex);
    Snapshot s;
    s.enable = g_snapshot.enable;
    s.epochNs = g_snapshot.epochNs;
    s.startNs = g_snapshot.startNs;
    s.baseSteps_valid = g_snapshot.baseSteps_valid;
    s.baseSteps = g_snapshot.baseSteps;
    s.cadenceSpm = g_snapshot.cadenceSpm;
    s.gate = g_snapshot.gate;
    s.uids = g_snapshot.uids;
    s.waveform = g_snapshot.waveform;
    s.harmonics = g_snapshot.harmonics;
    s.waveformEnabled = g_snapshot.waveformEnabled;
    s.lastConfiguredMs = g_snapshot.lastConfiguredMs;
    return s;
}

std::vector<StepSensor>& step_sensors() { return g_stepSensors; }
std::unordered_map<int32_t, StepDelivery>& deliveries() { return g_deliveries; }

void clear_deliveries() { g_deliveries.clear(); }

bool can_deliver(const Snapshot& s, int32_t uid, long nowNs_) {
    (void)nowNs_;
    if (!s.enable) return false;
    if (!s.baseSteps_valid) return false;
    if (s.cadenceSpm < kMinCadence || s.cadenceSpm > kMaxCadence) return false;
    if (s.gate < kGateFloor) return false; // stationary — no forged steps
    if (uid <= 0) return false;
    return true;
}

long target_steps(const Snapshot& s, long nowNs_) {
    const long epoch = s.epochNs;
    double elapsedSec = static_cast<double>(nowNs_ - epoch) / 1e9;
    if (elapsedSec < 0) elapsedSec = 0;
    double target = s.baseSteps + (s.cadenceSpm * elapsedSec) / 60.0;
    return target <= 0.0 ? 0L : static_cast<long>(target);
}

// Neutralize real step events (type 18/19) in a pending buffer, in place.
// v3 did this via sensor_id = -1 (dropped by sendEvents' own filter); with the
// pull-model sendEvents the buffer is pre-filtered before the original runs.
int32_t filter_pending_steps(ASensorEvent* events, int32_t count) {
    int32_t w = 0;
    for (int32_t i = 0; i < count; ++i) {
        const int32_t type = events[i].type;
        if (type == kTypeStepCounter || type == kTypeStepDetector) continue;
        if (w != i) events[w] = events[i];
        ++w;
    }
    return w;
}

// Build forged step events for one uid. Appends into out (max maxOut entries).
// Mirrors v3 appendSteps: cumulative counter value, per-step detector pulses
// with linearly interpolated timestamps.
int32_t build_forged(const Snapshot& s, int32_t uid, long nowNs_,
                     const std::vector<StepSensor>& sensors, int32_t handle,
                     int32_t sensorType, ASensorEvent* out, int32_t maxOut) {
    StepDelivery& d = g_deliveries[uid];
    const long startNs = s.startNs;
    const long target = target_steps(s, nowNs_);

    const bool reset = d.sensor != uid || d.lastStepsTotal != startNs ||
                       d.lastTimeNs <= 0 || nowNs_ - d.lastTimeNs > 1500000000L ||
                       target < d.lastCadenceAtDelivery;
    long fromStep = 0;
    if (reset) {
        d = StepDelivery{};
        d.sensor = uid;
        d.lastStepsTotal = startNs;
        d.lastTimeNs = nowNs_;
        d.lastCadenceAtDelivery = static_cast<double>(target);
        fromStep = -1; // counter only on reset
    } else {
        fromStep = static_cast<long>(d.lastCadenceAtDelivery) + 1;
    }

    int32_t n = 0;
    auto push = [&](int32_t type, float value, int64_t ts) {
        if (n >= maxOut) return;
        ASensorEvent& e = out[n++];
        std::memset(&e, 0, sizeof(e));
        e.version = 0x68;
        e.sensor = handle;
        e.type = type;
        e.reserved0 = 0;
        e.timestamp = ts;
        if (type == kTypeStepCounter) {
            // v3 fidelity: cumulative steps as int64 in the first 8 data bytes.
            const int64_t steps = static_cast<int64_t>(value);
            std::memcpy(&e.data[0], &steps, sizeof(steps));
        } else {
            e.data[0] = value;
        }
    };

    // Detector pulses only for STEP_DETECTOR catalog entries (the handle must
    // match what the app actually registered, otherwise the client framework
    // drops the event).
    if (sensorType == kTypeStepDetector && fromStep >= 0 && target > fromStep) {
        const double span = static_cast<double>(nowNs_ - d.lastTimeNs);
        for (long step = fromStep; step <= target && n < maxOut; ++step) {
            const double frac = (target - fromStep) > 0
                ? static_cast<double>(step - fromStep) / (target - fromStep + 1)
                : 0.0;
            const int64_t ts = d.lastTimeNs + static_cast<int64_t>(span * frac);
            push(kTypeStepDetector, 1.0f, ts);
        }
    }
    // Counter event: exactly one per tick, deduped across catalog sensors.
    if (d.lastSentSteps != target) {
        push(kTypeStepCounter, static_cast<float>(target), nowNs_);
    }

    d.lastTimeNs = nowNs_;
    d.lastCadenceAtDelivery = static_cast<double>(target);
    d.lastSentSteps = target;
    (void)sensors;
    return n;
}

// ---------------------------------------------------------------------------
// Accelerometer gait synthesis (v1)
//
// Replaces accel-ish events (TYPE_ACCELEROMETER=1, TYPE_LINEAR_ACCELERATION=10,
// TYPE_ACCELEROMETER_UNCALIBRATED=35) with a synthetic gait oscillation at the
// configured cadence. Forged STEP_COUNTER events are useless for apps that
// never register step sensors (the client framework drops them) — but such
// apps still own a SensorEventConnection carrying their accelerometer stream,
// so shaping that stream makes the app's own pedometer count steps
// (FIELD-REPORT-2026-11-16 问题二: the hardened-SDK pedometer case).
//
// Baseline gravity (0,0,g) + 3-axis sine with 2π/3 phase offsets keeps
// Σ sin² constant, so the magnitude shows exactly one peak per step period.
// ---------------------------------------------------------------------------
int32_t rewrite_accel_events(ASensorEvent* events, int32_t count,
                             const Snapshot& s, long nowNs) {
    if (!s.enable || !s.baseSteps_valid || !s.waveformEnabled) return 0;
    const double cadence = s.cadenceSpm;
    if (!std::isfinite(cadence) || cadence < kMinCadence || cadence > kMaxCadence) return 0;

    // Amplitude: harmonics[0] when provided (v3 octave amplitude), else 1.5.
    double amp = 1.5;
    if (!s.harmonics.empty() && std::isfinite(s.harmonics[0])) {
        amp = std::max(0.2, std::min(6.0, s.harmonics[0]));
    }
    const double omega = 2.0 * 3.141592653589793 * cadence / 60.0;

    int32_t touched = 0;
    for (int32_t i = 0; i < count; ++i) {
        ASensorEvent& e = events[i];
        if (e.type != 1 && e.type != 10 && e.type != 35) continue;

        long ts = e.timestamp;
        if (ts < 1) ts = nowNs;
        if (nowNs - ts > 100000000L || ts - nowNs > 1500000000L) continue;

        const double phase = omega * (static_cast<double>(ts) / 1e9);
        const double sx = std::sin(phase);
        const double sy = std::sin(phase + 2.0943951023931953);  // 2π/3
        const double sz = std::sin(phase + 4.1887902047863905);  // 4π/3
        if (e.type == 10) {
            // Linear acceleration: oscillation only (no gravity baseline).
            e.data[0] = static_cast<float>(amp * sx);
            e.data[1] = static_cast<float>(amp * sy);
            e.data[2] = static_cast<float>(amp * sz);
        } else {
            e.data[0] = static_cast<float>(amp * sx);
            e.data[1] = static_cast<float>(amp * sy);
            e.data[2] = static_cast<float>(kGravity + amp * sz);
        }
        ++touched;
    }
    return touched;
}

} // namespace locaccel
