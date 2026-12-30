// JNI 胶水层：把 Kotlin 的 MihomoCore 调用转给 Go 导出的 C 函数（libclash.so 由 cgo 编译本文件并链接 Go 运行时）。
#include <jni.h>

#include <cstring>
#include <string>

#include "bridge.h"

namespace {

std::string toStd(JNIEnv* env, jstring s) {
    if (s == nullptr) return "";
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}

void throwISE(JNIEnv* env, const char* msg) {
    jclass ex = env->FindClass("java/lang/IllegalStateException");
    if (ex != nullptr) {
        env->ThrowNew(ex, msg);
        env->DeleteLocalRef(ex);
    }
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_MihomoCore_nativeInit(JNIEnv* env, jclass, jstring home, jstring version,
                                                 jint sdk, jstring dnsCsv) {
    char err[1024] = {0};
    std::string h = toStd(env, home);
    std::string v = toStd(env, version);
    std::string d = toStd(env, dnsCsv);
    int rc = clash_init(h.data(), v.data(), static_cast<int>(sdk), d.data(), err, sizeof(err) - 1);
    if (rc != 0) throwISE(env, err[0] ? err : "clash_init failed");
    return rc;
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_MihomoCore_nativeLoadConfig(JNIEnv* env, jclass, jstring yaml, jstring spec) {
    char err[2048] = {0};
    std::string y = toStd(env, yaml);
    std::string s = toStd(env, spec);
    int rc = clash_load_config(y.data(), s.data(), err, sizeof(err) - 1);
    if (rc != 0) throwISE(env, err[0] ? err : "clash_load_config failed");
    return rc;
}

JNIEXPORT jint JNICALL
Java_io_clashtier_app_core_MihomoCore_nativeStartTun(JNIEnv* env, jclass, jint fd, jstring stack,
                                                     jstring gateway, jstring portal, jstring dns) {
    char err[1024] = {0};
    std::string s = toStd(env, stack);
    std::string g = toStd(env, gateway);
    std::string p = toStd(env, portal);
    std::string d = toStd(env, dns);
    int rc = clash_start_tun(static_cast<int>(fd), s.data(), g.data(), p.data(), d.data(), err,
                             sizeof(err) - 1);
    if (rc != 0) throwISE(env, err[0] ? err : "clash_start_tun failed");
    return rc;
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_MihomoCore_nativeStopTun(JNIEnv*, jclass) {
    clash_stop_tun();
}

JNIEXPORT void JNICALL
Java_io_clashtier_app_core_MihomoCore_nativeStop(JNIEnv*, jclass) {
    clash_stop();
}

JNIEXPORT jstring JNICALL
Java_io_clashtier_app_core_MihomoCore_nativeVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF(clash_version());
}

}  // extern "C"
