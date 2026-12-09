// Pacer native global-sensor injector.
//
// Loaded by the LSPosed system-server layer (org.pacer.hook.hooks.SystemAccelNative). It
// inline-hooks SensorService::SensorEventConnection::sendEvents in libsensorservice.so using
// shadowhook (vendored libshadowhook.so) and rewrites the values of the accelerometer /
// gyroscope / linear-acceleration events before they reach any client, so EVERY app sees a
// moving body instead of a desk-bound phone - not just the apps Pacer has a Java hook in.
//
// Safety model (mirrors the competitor and our own NativeSensorCompat):
//  - The hook is a pure pass-through until enable(true) is called; disabled = zero behaviour
//    change, so merely loading/installing the library cannot alter sensor data.
//  - install() only succeeds if libshadowhook resolves and the sendEvents symbol exists; on an
//    unknown ROM it returns false and NOTHING is hooked.
//  - rewrite happens only for the sensor types we manage; everything else is forwarded untouched.
//
// The synthetic waveform here is a self-contained approximation. The pure-Kotlin
// NativeSensorPlan is the single source of truth for the Java-layer hooks; keeping the native
// path independent means the control thread never calls back into the JVM (no attach/deadlock
// risk on the sensor dispatch thread).

#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cmath>
#include <cstdint>
#include <cstddef>
#include <cstdio>

#define LOG_TAG "pacer_sensor"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr float kGravity = 9.80665f;
constexpr float kPi = 3.14159265358979f;

// Android sensor type ids we recognise (mirror android.hardware.Sensor).
constexpr jint TYPE_ACCELEROMETER = 1;
constexpr jint TYPE_GYROSCOPE = 4;
constexpr jint TYPE_LINEAR_ACCELERATION = 10;

// sensors_event_t: version, sensor, type, reserved0 (int32 x4), timestamp (int64), data[16].
struct SensorEventLike {
    int32_t version;
    int32_t sensor;
    int32_t type;
    int32_t reserved0;
    int64_t timestamp;
    float data[16];
};

// SensorEventConnection::sendEvents(const sensors_event_t*, size_t, sensors_event_t*, const wp<>&)
// is a member function, so the first argument is the implicit `this`.
using SendEventsFn = void (*)(void* thiz, const void* events, size_t count, void* scratch, const void* receiver);

void* g_shadowhook = nullptr;
void* g_stub = nullptr;
SendEventsFn g_orig = nullptr;
volatile bool g_enabled = false;

// Synthetic waveform shared by all managed events; the phase comes from the event timestamp so
// successive samples are coherent and different devices stay roughly in step.
void rewriteEvent(SensorEventLike* ev) {
    const float t = static_cast<float>(ev->timestamp) * 1e-9f;
    const float ph = t * 2.0f * kPi * 2.5f; // ~2.5 Hz gait
    switch (ev->type) {
        case TYPE_ACCELEROMETER:
            ev->data[0] = 0.6f * sinf(2.0f * ph);
            ev->data[1] = 1.2f * sinf(ph);
            ev->data[2] = kGravity + 3.0f * sinf(ph);
            break;
        case TYPE_LINEAR_ACCELERATION:
            ev->data[0] = 0.6f * sinf(2.0f * ph);
            ev->data[1] = 1.2f * sinf(ph);
            ev->data[2] = 3.0f * sinf(ph);
            break;
        case TYPE_GYROSCOPE:
            ev->data[0] = 0.25f * sinf(2.0f * ph);
            ev->data[1] = 0.25f * cosf(ph);
            ev->data[2] = 0.6f * sinf(ph);
            break;
        default:
            break;
    }
}

void hooked_send_events(void* thiz, const void* events, size_t count, void* scratch, const void* receiver) {
    if (g_enabled && events != nullptr && count > 0) {
        auto* evs = const_cast<SensorEventLike*>(reinterpret_cast<const SensorEventLike*>(events));
        for (size_t i = 0; i < count; ++i) {
            rewriteEvent(&evs[i]);
        }
    }
    if (g_orig) g_orig(thiz, events, count, scratch, receiver);
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_pacer_hook_hooks_SystemAccelNative_probeNative(JNIEnv* env, jobject /*thiz*/) {
    char buf[512];
    void* sh = dlopen("libshadowhook.so", RTLD_NOW);
    void* svc = dlopen("/system/lib64/libsensorservice.so", RTLD_NOW);
    const char* s1 =
        "_ZN7android13SensorService21SensorEventConnection10sendEventsEPK15sensors_event_tmPS2_PKNS_2wpIKS1_EE";
    void* p1 = svc ? dlsym(svc, s1) : nullptr;
    snprintf(buf, sizeof(buf),
             "shadowhook=%s libsensorservice=%s sendEvents=%s abi=arm64",
             sh ? "ok" : "missing", svc ? "ok" : "missing", p1 ? "yes" : "no");
    return env->NewStringUTF(buf);
}

JNIEXPORT jboolean JNICALL
Java_org_pacer_hook_hooks_SystemAccelNative_installNative(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (g_stub != nullptr) return JNI_TRUE; // already installed
    g_shadowhook = dlopen("libshadowhook.so", RTLD_NOW);
    if (g_shadowhook == nullptr) {
        LOGE("libshadowhook.so not loadable");
        return JNI_FALSE;
    }
    auto init = reinterpret_cast<int (*)(int, bool)>(dlsym(g_shadowhook, "shadowhook_init"));
    auto hookSym = reinterpret_cast<void* (*)(const char*, const char*, void*, void**)>(
        dlsym(g_shadowhook, "shadowhook_hook_sym_name"));
    if (init == nullptr || hookSym == nullptr) {
        LOGE("shadowhook symbols missing");
        return JNI_FALSE;
    }
    if (init(0 /* SHADOWHOOK_MODE_UNIQUE */, false) != 0) {
        LOGE("shadowhook_init failed");
        return JNI_FALSE;
    }
    const char* sym =
        "_ZN7android13SensorService21SensorEventConnection10sendEventsEPK15sensors_event_tmPS2_PKNS_2wpIKS1_EE";
    void* orig = nullptr;
    void* stub = hookSym("libsensorservice.so", sym, reinterpret_cast<void*>(&hooked_send_events), &orig);
    if (stub == nullptr) {
        LOGE("shadowhook_hook sendEvents failed");
        return JNI_FALSE;
    }
    g_stub = stub;
    g_orig = reinterpret_cast<SendEventsFn>(orig);
    LOGI("installed sendEvents hook");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_org_pacer_hook_hooks_SystemAccelNative_enableNative(JNIEnv* /*env*/, jobject /*thiz*/, jboolean on) {
    g_enabled = (on == JNI_TRUE);
    LOGI("native sensor rewrite %s", g_enabled ? "ENABLED" : "disabled");
}

} // extern "C"
