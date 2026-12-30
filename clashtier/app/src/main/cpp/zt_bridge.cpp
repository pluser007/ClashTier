// JNI 层：把 Kotlin 的 ZeroTierNative 调用映射到 ZtEngine（libzt 用户态节点 + SOCKS5 桥）。
#include <jni.h>

#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "zt_engine.h"

namespace {

ZtEngine* engine(jlong handle) { return reinterpret_cast<ZtEngine*>(handle); }

// Kotlin 侧的事件接收对象（ZeroTierEventSink）。libzt 事件经桥事件循环线程回调到 onZtEvent()。
std::mutex g_cbMu;
JavaVM* g_vm = nullptr;
jobject g_cbObj = nullptr;
jmethodID g_cbMethod = nullptr;

void notifyKotlin() {
    std::lock_guard<std::mutex> lk(g_cbMu);
    if (g_vm == nullptr || g_cbObj == nullptr || g_cbMethod == nullptr) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint rc = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    } else if (rc != JNI_OK) {
        return;
    }
    env->CallVoidMethod(g_cbObj, g_cbMethod);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

std::string toStd(JNIEnv* env, jstring s) {
    if (s == nullptr) return "";
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

std::vector<std::string> splitCsv(const std::string& s) {
    std::vector<std::string> out;
    size_t start = 0;
    while (start <= s.size()) {
        size_t comma = s.find(',', start);
        std::string item = s.substr(start, comma == std::string::npos ? std::string::npos : comma - start);
        // trim
        size_t a = item.find_first_not_of(" \t\r\n");
        size_t b = item.find_last_not_of(" \t\r\n");
        if (a != std::string::npos) out.push_back(item.substr(a, b - a + 1));
        if (comma == std::string::npos) break;
        start = comma + 1;
    }
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeCreate(JNIEnv*, jclass) {
    return reinterpret_cast<jlong>(new ZtEngine());
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeDestroy(JNIEnv*, jclass, jlong h) {
    delete engine(h);
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeInit(JNIEnv* env, jclass, jlong h, jstring home,
                                                     jbyteArray planet, jobject callback) {
    if (h == 0) return -3;
    const std::string homeStr = toStd(env, home);

    jbyte* data = nullptr;
    jsize len = 0;
    if (planet != nullptr) {
        len = env->GetArrayLength(planet);
        data = env->GetByteArrayElements(planet, nullptr);
    }

    // 注册事件接收器（传 null 表示不接收）。替换旧的 global ref，避免重连多次启动时泄漏。
    if (callback != nullptr) {
        std::lock_guard<std::mutex> lk(g_cbMu);
        if (g_cbObj != nullptr) {
            env->DeleteGlobalRef(g_cbObj);
            g_cbObj = nullptr;
            g_cbMethod = nullptr;
        }
        if (g_vm == nullptr) env->GetJavaVM(&g_vm);
        jclass cls = env->GetObjectClass(callback);
        jmethodID mid = cls != nullptr ? env->GetMethodID(cls, "onZtEvent", "()V") : nullptr;
        if (cls != nullptr) env->DeleteLocalRef(cls);
        if (mid != nullptr) {
            g_cbObj = env->NewGlobalRef(callback);
            g_cbMethod = mid;
        }
        engine(h)->setEventHandler(&notifyKotlin);
    }

    int rc = engine(h)->init(homeStr, reinterpret_cast<const uint8_t*>(data), static_cast<size_t>(len));
    if (data != nullptr) env->ReleaseByteArrayElements(planet, data, JNI_ABORT);
    return rc;
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeSetAllowIpv6(JNIEnv*, jclass, jlong h, jboolean allow) {
    if (h == 0) return;
    engine(h)->setAllowIpv6(allow == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeSetDns(JNIEnv* env, jclass, jlong h, jstring serversCsv) {
    if (h == 0) return;
    engine(h)->setDns(splitCsv(toStd(env, serversCsv)));
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeJoin(JNIEnv*, jclass, jlong h, jlong netId) {
    if (h == 0) return -3;
    return engine(h)->join(static_cast<uint64_t>(netId));
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeLeave(JNIEnv*, jclass, jlong h, jlong netId) {
    if (h == 0) return -3;
    return engine(h)->leave(static_cast<uint64_t>(netId));
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeOrbit(JNIEnv*, jclass, jlong h, jlong worldId, jlong seed) {
    if (h == 0) return -3;
    return engine(h)->orbit(static_cast<uint64_t>(worldId), static_cast<uint64_t>(seed));
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeStop(JNIEnv*, jclass, jlong h) {
    if (h == 0) return;
    engine(h)->stop();
}

JNIEXPORT jstring JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeNodeId(JNIEnv* env, jclass, jlong h) {
    if (h == 0) return env->NewStringUTF("");
    return env->NewStringUTF(engine(h)->nodeId().c_str());
}

JNIEXPORT jboolean JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeIsOnline(JNIEnv*, jclass, jlong h) {
    if (h == 0) return JNI_FALSE;
    return engine(h)->isOnline() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeNetworkInfo(JNIEnv* env, jclass, jlong h, jlong netId) {
    if (h == 0) return env->NewStringUTF("");
    return env->NewStringUTF(engine(h)->networkInfo(static_cast<uint64_t>(netId)).c_str());
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeStartSocks(JNIEnv*, jclass, jlong h) {
    if (h == 0) return -1;
    return engine(h)->startSocks();
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeStopSocks(JNIEnv*, jclass, jlong h) {
    if (h == 0) return;
    engine(h)->stopSocks();
}

JNIEXPORT jstring JNICALL
Java_io_clashtier_app_core_ZeroTierNative_nativeLastError(JNIEnv* env, jclass, jlong h) {
    if (h == 0) return env->NewStringUTF("");
    return env->NewStringUTF(engine(h)->lastError().c_str());
}

}  // extern "C"
