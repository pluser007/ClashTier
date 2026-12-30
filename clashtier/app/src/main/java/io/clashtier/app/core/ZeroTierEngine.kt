package io.clashtier.app.core

import io.clashtier.app.routing.Cidr

/** libzt 桥接层（libztbridge.so）的原始 JNI 声明，符号定义在 `app/src/main/cpp/zt_bridge.cpp`。 */
object ZeroTierNative {
    init {
        System.loadLibrary("ztbridge")
    }

    external fun nativeCreate(): Long
    external fun nativeDestroy(h: Long)
    external fun nativeInit(h: Long, home: String, planet: ByteArray?, callback: Any?): Int
    external fun nativeSetAllowIpv6(h: Long, allow: Boolean)
    external fun nativeSetDns(h: Long, serversCsv: String)
    external fun nativeJoin(h: Long, netId: Long): Int
    external fun nativeLeave(h: Long, netId: Long): Int
    external fun nativeOrbit(h: Long, worldId: Long, seed: Long): Int
    external fun nativeStop(h: Long)
    external fun nativeNodeId(h: Long): String
    external fun nativeIsOnline(h: Long): Boolean
    external fun nativeNetworkInfo(h: Long, netId: Long): String
    external fun nativeStartSocks(h: Long): Int
    external fun nativeStopSocks(h: Long)
    external fun nativeLastError(h: Long): String
}

/**
 * libzt 节点/网络事件的 Kotlin 接收器（由 zt_bridge.cpp 通过 JNI 调用 `onZtEvent()`）。
 * 回调来自桥事件循环线程：这里必须尽快返回（只写线程安全的信号），不要直接做 native 调用。
 */
object ZeroTierEventSink {
    @Volatile
    var handler: (() -> Unit)? = null

    /** JNI 按方法名查找，R8 需保留；不要改名 */
    fun onZtEvent() {
        try {
            handler?.invoke()
        } catch (_: Throwable) {
        }
    }
}

data class ZtRoute(val target: String, val via: String, val flags: Int, val metric: Int)

/** 一次 networkInfo() 查询的解析结果 */
data class ZtNetworkState(
    val nodeId: String = "",
    val online: Boolean = false,
    val status: Int = -1,
    val addresses: List<Cidr> = emptyList(),
    val rawAddresses: List<String> = emptyList(),
    val routes: List<ZtRoute> = emptyList(),
) {
    val authorized: Boolean get() = status == 1
    val statusText: String
        get() = when (status) {
            0 -> "等待网络配置"
            1 -> "已授权"
            2 -> "被网络拒绝 (ACCESS_DENIED)"
            3 -> "网络不存在 (NOT_FOUND)"
            4 -> "端口错误 (PORT_ERROR)"
            5 -> "客户端版本过旧"
            else -> "未知 ($status)"
        }

    companion object {
        /** 解析 zt_engine.cpp 输出的按行文本：node= / online= / status= / addr=ip/prefix / route=target|via|flags|metric */
        fun parse(text: String): ZtNetworkState {
            var node = ""
            var online = false
            var status = -1
            val addrs = ArrayList<Cidr>()
            val rawAddrs = ArrayList<String>()
            val routes = ArrayList<ZtRoute>()
            for (line in text.lineSequence()) {
                val idx = line.indexOf('=')
                if (idx <= 0) continue
                val k = line.substring(0, idx)
                val v = line.substring(idx + 1).trim()
                when (k) {
                    "node" -> node = v
                    "online" -> online = v == "1"
                    "status" -> status = v.toIntOrNull() ?: -1
                    "addr" -> {
                        rawAddrs.add(v)
                        Cidr.parseOrNull(v)?.let { addrs.add(it) }
                    }
                    "route" -> {
                        val p = v.split('|')
                        if (p.size >= 4) routes.add(ZtRoute(p[0], p[1], p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0))
                    }
                }
            }
            return ZtNetworkState(node, online, status, addrs, rawAddrs, routes)
        }
    }
}

/**
 * libzt 用户态节点 + 宿主侧 SOCKS5 桥的高层封装。
 * 一个进程内只应存在一个实例；libzt 的节点状态（包括自定义 roots）是进程级单例。
 */
class ZeroTierEngine : AutoCloseable {

    private var handle: Long = ZeroTierNative.nativeCreate()

    val nodeId: String get() = if (handle != 0L) ZeroTierNative.nativeNodeId(handle) else ""

    val isOnline: Boolean get() = handle != 0L && ZeroTierNative.nativeIsOnline(handle)

    private var cachedSocksPort: Int = 0

    /**
     * 启动节点。
     * @param homeDir 节点数据目录
     * @param planet  自定义 PLANET 文件字节；null 表示官方 PLANET（调用方需先清理 homeDir/roots）
     * @return 0 成功，其它为 libzt 错误码
     */
    fun start(homeDir: String, planet: ByteArray?): Int {
        val rc = ZeroTierNative.nativeInit(handle, homeDir, planet, ZeroTierEventSink)
        if (rc != 0) lastErrorValue = ZeroTierNative.nativeLastError(handle)
        return rc
    }

    /** ZeroTier 侧 IPv6 开关（必须在 startSocks 之前调用才影响桥；可在任意时刻设置） */
    fun setAllowIpv6(allow: Boolean) {
        if (handle != 0L) ZeroTierNative.nativeSetAllowIpv6(handle, allow)
    }

    var lastErrorValue: String = ""
        private set

    fun setDns(servers: List<String>) {
        if (servers.isNotEmpty()) ZeroTierNative.nativeSetDns(handle, servers.joinToString(","))
    }

    fun join(networkId: Long): Int = ZeroTierNative.nativeJoin(handle, networkId).also {
        if (it != 0) lastErrorValue = ZeroTierNative.nativeLastError(handle)
    }

    fun leave(networkId: Long): Int = ZeroTierNative.nativeLeave(handle, networkId)

    fun orbit(worldId: Long, seed: Long): Int = ZeroTierNative.nativeOrbit(handle, worldId, seed)

    /** 启动 SOCKS5 桥并返回端口（>0）；失败返回负数 */
    fun startSocks(): Int {
        if (cachedSocksPort > 0) return cachedSocksPort
        cachedSocksPort = ZeroTierNative.nativeStartSocks(handle)
        return cachedSocksPort
    }

    fun networkState(networkId: Long): ZtNetworkState {
        if (handle == 0L) return ZtNetworkState()
        return ZtNetworkState.parse(ZeroTierNative.nativeNetworkInfo(handle, networkId))
    }

    fun stop() {
        if (handle == 0L) return
        runCatching { ZeroTierNative.nativeStopSocks(handle) }
        runCatching { ZeroTierNative.nativeStop(handle) }
    }

    override fun close() {
        if (handle == 0L) return
        runCatching { nativeStopAndDestroy() }
        handle = 0L
        cachedSocksPort = 0
    }

    private fun nativeStopAndDestroy() {
        val h = handle
        if (h == 0L) return
        ZeroTierNative.nativeStopSocks(h)
        ZeroTierNative.nativeStop(h)
        ZeroTierNative.nativeDestroy(h)
    }
}
