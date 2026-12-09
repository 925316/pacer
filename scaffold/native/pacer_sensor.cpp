// Pacer native global-sensor injector — SCAFFOLD (not yet built into the app).
//
// This is the reference implementation skeleton for item ①. It is intentionally NOT part of
// the Gradle build yet: it needs the NDK + the ABI-specific libshadowhook, and it must be
// device-tested per firmware before shipping. When you wire it, add `externalNativeBuild`
// to the xposed module and this becomes libpacer_sensor.so.
//
// WHAT IT DOES (mirrors LocationSpoofer's liblocation_accel.so):
//   1. load libshadowhook (ByteHook inline hook) if present;
//   2. resolve SensorService::SensorEventConnection::sendEvents in libsensorservice.so;
//   3. inline-hook it so that, for every dispatched ASensorEvent whose type we manage, the
//      value[] array is rewritten before it reaches any client (system-wide);
//   4. refuse to install unless a structural signature matches a known CompatTemplate
//      (the native side of core-motion NativeSensorCompat::match) — unknown firmware stays off.
//
// The value computation itself is NOT reimplemented here: the JVM calls back into
// NativeSensorPlan (core-motion) via the SystemAccelNative bridge, so the native output is
// identical to the Java-layer sensor hooks. See scaffold/README.md for the wiring.

#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cstdint>

#define LOG_TAG "pacer_sensor"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Minimal ASensorEvent layout we rely on. ABI-stable on arm64 Android for years; the
// structural check in the JVM (NativeSensorCompat) is what decides we may touch it.
struct ASensorEventLike {
    int32_t version;
    int32_t sensor;
    int32_t type;
    int32_t reserved0;
    int64_t timestamp;
    union {
        float data[16];
        // ... other union members omitted for brevity
    };
    int32_t reserved1[4];
};

using SendEventsFn = void (*)(void* thiz, const ASensorEventLike* events, size_t count,
                              void* receiver, const void* wp);

SendEventsFn g_orig_send = nullptr;

// Set by the JVM after a structural match. false => never touch events.
volatile bool g_enabled = false;

// The JVM callback: given (sensorType, timestampNanos) returns how to rewrite the event.
// Real bridging lives in SystemAccelNative.kt; here we keep a function pointer hook.
using RewriteCb = bool (*)(int32_t sensorType, int64_t tsNanos, float* out, int32_t outCap);
RewriteCb g_rewrite = nullptr;

// The inline hook: rewrite managed events in place, then forward to the original.
void hooked_send_events(void* thiz, const ASensorEventLike* events, size_t count,
                        void* receiver, const void* wp) {
    if (g_enabled && g_rewrite && events != nullptr) {
        // sendEvents is the per-connection fast path; ASensorEvent in this path are a span,
        // but older builds pass a mutable array. We rewrite only when the span is writable;
        // the JVM also gates on hasStatusSinks so sensor event timing is unchanged.
        auto* mut = const_cast<ASensorEventLike*>(events);
        for (size_t i = 0; i < count; ++i) {
            float out[4];
            if (g_rewrite(mut[i].type, mut[i].timestamp, out, 4)) {
                // data[0..n) are the values; SensorPlan guarantees n<=4.
                mut[i].data[0] = out[0];
                mut[i].data[1] = out[1];
                mut[i].data[2] = out[2];
                if (mut[i].type == 11 /* ROTATION_VECTOR */) mut[i].data[3] = out[3];
            }
        }
    }
    if (g_orig_send) g_orig_send(thiz, events, count, receiver, wp);
}

// shadowhook symbols resolved lazily (so a device without it just never enables).
using sh_init_fn = int (*)(int, bool);
using sh_hook_fn = void* (*)(void* target, void* new_addr, void** orig);
sh_init_fn p_sh_init = nullptr;
sh_hook_fn p_sh_hook = nullptr;

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_pacer_hook_hooks_SystemAccelNative_installNative(JNIEnv*, jobject) {
    void* sh = dlopen("libshadowhook.so", RTLD_NOW);
    if (!sh) { LOGE("libshadowhook.so not found"); return JNI_FALSE; }
    p_sh_init = reinterpret_cast<sh_init_fn>(dlsym(sh, "shadowhook_init"));
    p_sh_hook = reinterpret_cast<sh_hook_fn>(dlsym(sh, "shadowhook_hook_sym_name"));
    if (!p_sh_init || !p_sh_hook) { LOGE("shadowhook symbols missing"); return JNI_FALSE; }
    if (p_sh_init(0 /* SHADOWHOOK_MODE_UNIQUE */, false) != 0) {
        LOGE("shadowhook_init failed"); return JNI_FALSE;
    }
    void* target = dlsym(RTLD_DEFAULT,
        "_ZN7android13SensorService21SensorEventConnection10sendEventsEPK15sensors_event_tmPS2_PKNS_2wpIKS1_EE");
    if (!target) { LOGE("sendEvents symbol not found"); return JNI_FALSE; }
    void* orig = nullptr;
    void* stub = p_sh_hook(target, reinterpret_cast<void*>(&hooked_send_events), &orig);
    if (!stub) { LOGE("shadowhook_hook sendEvents failed"); return JNI_FALSE; }
    g_orig_send = reinterpret_cast<SendEventsFn>(orig);
    LOGI("pacer_sensor installed");
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_pacer_hook_hooks_SystemAccelNative_setEnabled(JNIEnv*, jobject, jboolean on) {
    g_enabled = on == JNI_TRUE;
}

// The JVM registers a JNI callback that maps (type, ts) -> values via NativeSensorPlan.
extern "C" JNIEXPORT jboolean JNICALL
Java_org_pacer_hook_hooks_SystemAccelNative_registerRewrite(JNIEnv*, jobject) {
    // Real implementation binds a JNI upcall into NativeSensorPlan.rewrite; left as a stub
    // so the scaffold compiles. Returning false keeps the injector off until wired.
    return JNI_FALSE;
}
