package io.clashtier.app.core

import io.clashtier.app.util.AppLog

/**
 * mihomo 内核（libclash.so）的 Kotlin 封装。
 *
 * JNI 符号定义在 `core/jni_bridge.cpp`，最终由 `core/build.sh` 编译为每个 ABI 的 libclash.so。
 * 所有 native 方法在失败时抛 IllegalStateException（带错误详情），这里统一转成 Boolean + lastError。
 */
object MihomoCore {
    private const val TAG = "MihomoCore"

    init {
        System.loadLibrary("clash")
    }

    @JvmStatic private external fun nativeInit(home: String, version: String, sdk: Int, dnsCsv: String): Int
    @JvmStatic private external fun nativeLoadConfig(yaml: String, specJson: String): Int
    @JvmStatic private external fun nativeStartTun(fd: Int, stack: String, gateway: String, portal: String, dns: String): Int
    @JvmStatic private external fun nativeStopTun()
    @JvmStatic private external fun nativeStop()
    @JvmStatic private external fun nativeVersion(): String

    @Volatile
    var lastError: String = ""
        private set

    @Synchronized
    fun init(home: String, version: String, sdkInt: Int, systemDns: List<String>): Boolean =
        guard("init") { nativeInit(home, version, sdkInt, systemDns.joinToString(",")) }

    /**
     * 装载配置。传入用户原始 YAML 与注入参数（JSON），由 Go 侧用 yaml.v3 节点树做最小改写后装载
     * （保留注释/锚点）。TUN 已经建立时再次调用即为热重载，不会中断现有连接。
     */
    @Synchronized
    fun loadConfig(yaml: String, specJson: String): Boolean = guard("loadConfig") { nativeLoadConfig(yaml, specJson) }

    @Synchronized
    fun startTun(fd: Int, stack: String, gateway: String, portal: String, dns: String): Boolean =
        guard("startTun") { nativeStartTun(fd, stack, gateway, portal, dns) }

    @Synchronized
    fun stopTun() {
        runCatching { nativeStopTun() }.onFailure { AppLog.w(TAG, "stopTun", it) }
    }

    @Synchronized
    fun stop() {
        runCatching { nativeStop() }.onFailure { AppLog.w(TAG, "stop", it) }
    }

    fun version(): String = runCatching { nativeVersion() }.getOrDefault("unknown")

    private inline fun guard(op: String, block: () -> Int): Boolean = try {
        block()
        lastError = ""
        true
    } catch (t: Throwable) {
        lastError = t.message ?: "$op failed"
        AppLog.e(TAG, "$op failed: $lastError", t)
        false
    }
}
