// ZeroTier 引擎（用户态 libzt）：节点生命周期、自定义 PLANET、网络信息查询。
// 只做 C++ 封装，不依赖 JNI，方便单独阅读与测试。
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

class Socks5Bridge;

class ZtEngine {
public:
    ZtEngine();
    ~ZtEngine();

    ZtEngine(const ZtEngine&) = delete;
    ZtEngine& operator=(const ZtEngine&) = delete;

    /**
     * 初始化并启动节点。
     * @param home      节点数据目录（identity / networks.d 缓存）
     * @param planet    自定义 planet 文件字节；nullptr 表示使用官方 planet（此时调用方需确保 home/roots 已被清理）
     * @return 0 成功，否则为 libzt 错误码
     */
    int init(const std::string& home, const uint8_t* planet, size_t planetLen);

    /** 设置 libzt 内部 lwIP 的 DNS 服务器（用于 SOCKS5 域名请求的解析），仅取前 2 个 IPv4 */
    void setDns(const std::vector<std::string>& servers);

    int join(uint64_t netId);
    int leave(uint64_t netId);
    /** 将某个 Moon 纳入 orbit（worldId + seed） */
    int orbit(uint64_t worldId, uint64_t seed);
    void stop();

    std::string nodeId() const;
    bool isOnline() const;

    /** 返回按行组织的网络信息，见 zt_engine.cpp 的 networkInfo 注释 */
    std::string networkInfo(uint64_t netId) const;

    /** 启动宿主侧 SOCKS5 监听（127.0.0.1 随机端口），返回端口；失败返回负数 */
    int startSocks();
    void stopSocks();
    int socksPort() const;

    /** 是否允许 ZeroTier 侧使用 IPv6（关闭后 SOCKS5 桥拒绝所有 IPv6 目标） */
    void setAllowIpv6(bool v) { allowIpv6_.store(v); }

    /** libzt 节点/网络事件通知（在桥事件循环线程中调用） */
    void setEventHandler(std::function<void()> cb) { onEvent_ = std::move(cb); }

    std::string lastError() const;

private:
    void setError(const std::string& e);

    std::atomic<bool> started_{false};
    std::atomic<bool> allowIpv6_{true};
    std::unique_ptr<Socks5Bridge> socks_;
    std::function<void()> onEvent_;
    mutable std::mutex errMu_;
    std::string lastError_;
};
