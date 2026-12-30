#include "zt_engine.h"

#include <arpa/inet.h>
#include <unistd.h>

#include <chrono>
#include <cinttypes>
#include <cstdio>
#include <cstring>
#include <thread>

#include "ZeroTierSockets.h"
#include "socks5_bridge.h"

// 由 socks5_bridge.cpp 定义：桥事件循环用来接收 libzt 事件通知的 eventfd
extern std::atomic<int> g_ztEventFd;

namespace {

// libzt 事件回调（在 libzt 的事件线程中执行）：只做一次 write(eventfd)，由桥事件循环
// 线程唤醒 Kotlin 侧刷新状态，避免在 libzt 线程里跨 JNI 或做任何阻塞操作。
void ztEventTrampoline(void* msg) {
    (void)msg;
    int fd = g_ztEventFd.load();
    if (fd < 0) return;
    uint64_t one = 1;
    ssize_t r = ::write(fd, &one, sizeof(one));
    (void)r;
}

std::string toHex64(uint64_t v) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%016" PRIx64, v);
    return std::string(buf);
}

}  // namespace

ZtEngine::ZtEngine() = default;

ZtEngine::~ZtEngine() {
    stopSocks();
    stop();
}

void ZtEngine::setError(const std::string& e) {
    std::lock_guard<std::mutex> lock(errMu_);
    lastError_ = e;
}

std::string ZtEngine::lastError() const {
    std::lock_guard<std::mutex> lock(errMu_);
    return lastError_;
}

int ZtEngine::init(const std::string& home, const uint8_t* planet, size_t planetLen) {
    if (started_.load()) {
        setError("node already started");
        return ZTS_ERR_SERVICE;
    }

    // 注意顺序：所有 zts_init_* 必须在 zts_node_start() 之前调用。
    // zts_init_from_storage 让 libzt 读写 <home>/identity.* 与 networks.d 缓存。
    int rc = zts_init_from_storage(home.c_str());
    if (rc != ZTS_ERR_OK) {
        setError("zts_init_from_storage failed: " + std::to_string(rc));
        return rc;
    }

    if (planet != nullptr && planetLen > 0) {
        // 自定义 PLANET：直接喂入 planet 文件的原始字节（与 ZerotierFix 的 planet.custom 同格式，
        // 首字节为 0x01 的 World 序列化数据）。_userDefinedWorld 会优先于 home/roots 缓存。
        if (planetLen > ZTS_STORE_DATA_LEN) {
            setError("planet file too large: " + std::to_string(planetLen));
            return ZTS_ERR_ARG;
        }
        rc = zts_init_set_roots(planet, static_cast<unsigned int>(planetLen));
        if (rc != ZTS_ERR_OK) {
            setError("zts_init_set_roots failed: " + std::to_string(rc));
            return rc;
        }
    }

    // 事件驱动状态更新：必须在 zts_node_start() 之前注册（libzt 要求）。回调只写 eventfd。
    rc = zts_init_set_event_handler(&ztEventTrampoline);
    if (rc != ZTS_ERR_OK) {
        // 事件回调注册失败不影响节点启动，仅退化为没有实时状态推送
        setError("zts_init_set_event_handler failed: " + std::to_string(rc));
    }

    rc = zts_node_start();
    if (rc != ZTS_ERR_OK) {
        setError("zts_node_start failed: " + std::to_string(rc));
        return rc;
    }

    // zts_node_start() 只是拉起后台线程就立刻返回；Node 对象要等线程完成建目录/绑端口/生成身份后才创建。
    // 在这之前调用 zts_net_join()/zts_node_get_id() 会解引用空的 _node（真机实测 SIGSEGV）。
    // 轮询 zts_node_get_id()：Node 就绪后返回 40 位节点 ID；后台初始化失败时返回错误码（> 40 位），超时按失败处理。
    bool ready = false;
    for (int i = 0; i < 100; ++i) {
        const uint64_t id = zts_node_get_id();
        if (id != 0 && id <= 0xFFFFFFFFFFULL) {
            ready = true;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    if (!ready) {
        setError("libzt node did not become ready (background initialization failed)");
        zts_node_stop();
        zts_node_free();
        return ZTS_ERR_SERVICE;
    }

    started_.store(true);
    setError("");
    return ZTS_ERR_OK;
}

void ZtEngine::setDns(const std::vector<std::string>& servers) {
    if (!started_.load()) return;
    int idx = 0;
    for (const auto& s : servers) {
        if (idx >= 2) break;  // DNS_MAX_SERVERS == 2
        if (s.find(':') != std::string::npos) continue;  // lwIP 侧只配置 IPv4 DNS
        in_addr a{};
        if (inet_pton(AF_INET, s.c_str(), &a) != 1) continue;
        zts_ip_addr ip{};
        std::memcpy(&ip.u_addr.ip4.addr, &a.s_addr, 4);
        ip.type = 0;  // lwIP IPADDR_TYPE_V4
        zts_dns_set_server(static_cast<uint8_t>(idx), &ip);
        ++idx;
    }
}

int ZtEngine::join(uint64_t netId) {
    if (!started_.load()) return ZTS_ERR_SERVICE;
    int rc = zts_net_join(netId);
    if (rc != ZTS_ERR_OK) setError("zts_net_join(" + toHex64(netId) + ") failed: " + std::to_string(rc));
    return rc;
}

int ZtEngine::leave(uint64_t netId) {
    if (!started_.load()) return ZTS_ERR_SERVICE;
    return zts_net_leave(netId);
}

int ZtEngine::orbit(uint64_t worldId, uint64_t seed) {
    if (!started_.load()) return ZTS_ERR_SERVICE;
    int rc = zts_moon_orbit(worldId, seed);
    if (rc != ZTS_ERR_OK) setError("zts_moon_orbit failed: " + std::to_string(rc));
    return rc;
}

void ZtEngine::stop() {
    if (!started_.exchange(false)) return;
    stopSocks();
    zts_node_stop();
    zts_node_free();
}

std::string ZtEngine::nodeId() const {
    if (!started_.load()) return "";
    return toHex64(zts_node_get_id());
}

bool ZtEngine::isOnline() const {
    if (!started_.load()) return false;
    return zts_node_is_online() != 0;
}

std::string ZtEngine::networkInfo(uint64_t netId) const {
    std::string out;
    if (!started_.load()) {
        out = "online=0\nstatus=-1\n";
        return out;
    }

    char line[256];
    std::snprintf(line, sizeof(line), "node=%s\n", nodeId().c_str());
    out += line;
    std::snprintf(line, sizeof(line), "online=%d\n", isOnline() ? 1 : 0);
    out += line;
    std::snprintf(line, sizeof(line), "status=%d\n", zts_net_get_status(netId));
    out += line;

    // 分配地址：zts_addr_get_all 会把 ZeroTier InetAddress 的 port 字段（即前缀长度）一并带出
    struct zts_sockaddr_storage addrs[ZTS_MAX_ASSIGNED_ADDRESSES];
    unsigned int count = ZTS_MAX_ASSIGNED_ADDRESSES;
    if (zts_addr_get_all(netId, addrs, &count) == ZTS_ERR_OK) {
        for (unsigned int i = 0; i < count && i < ZTS_MAX_ASSIGNED_ADDRESSES; ++i) {
            char ip[ZTS_INET6_ADDRSTRLEN + 1] = {0};
            if (addrs[i].ss_family == ZTS_AF_INET) {
                auto* sa = reinterpret_cast<struct zts_sockaddr_in*>(&addrs[i]);
                inet_ntop(AF_INET, &sa->sin_addr, ip, sizeof(ip));
                int prefix = ntohs(sa->sin_port);  // ZeroTier: port 字段存放 netmask 位数
                if (prefix < 0 || prefix > 32) prefix = 32;
                std::snprintf(line, sizeof(line), "addr=%s/%d\n", ip, prefix);
                out += line;
            } else if (addrs[i].ss_family == ZTS_AF_INET6) {
                // ZT IPv6 关闭时不上报 v6 地址：Kotlin 侧据此生成注入规则，v6 流量就不再进 ZeroTier
                if (!allowIpv6_.load()) continue;
                auto* sa6 = reinterpret_cast<struct zts_sockaddr_in6*>(&addrs[i]);
                inet_ntop(AF_INET6, &sa6->sin6_addr, ip, sizeof(ip));
                int prefix = ntohs(sa6->sin6_port);
                if (prefix < 0 || prefix > 128) prefix = 128;
                std::snprintf(line, sizeof(line), "addr=%s/%d\n", ip, prefix);
                out += line;
            }
        }
    }

    // Managed routes：libzt 的查询接口不返回前缀长度，只作为信息展示；
    // 需要把额外子网导流进 ZeroTier 时，请在 App 的"优先级"里添加手动 CIDR 策略。
    zts_core_lock_obtain();
    int rc = zts_core_query_route_count(netId);
    for (int i = 0; i < rc && i < ZTS_MAX_NETWORK_ROUTES; ++i) {
        char target[ZTS_INET6_ADDRSTRLEN + 1] = {0};
        char via[ZTS_INET6_ADDRSTRLEN + 1] = {0};
        uint16_t flags = 0;
        uint16_t metric = 0;
        if (zts_core_query_route(netId, static_cast<unsigned int>(i), target, via, sizeof(target), &flags, &metric) ==
            ZTS_ERR_OK) {
            std::snprintf(line, sizeof(line), "route=%s|%s|%u|%u\n", target, via, flags, metric);
            out += line;
        }
    }
    zts_core_lock_release();

    return out;
}

int ZtEngine::startSocks() {
    if (!started_.load()) return -1;
    if (!socks_) socks_ = std::make_unique<Socks5Bridge>();
    socks_->setAllowIpv6(allowIpv6_.load());
    socks_->setEventHandler(onEvent_);
    return socks_->start();
}

void ZtEngine::stopSocks() {
    if (socks_) socks_->stop();
}

int ZtEngine::socksPort() const {
    return socks_ ? socks_->port() : 0;
}
