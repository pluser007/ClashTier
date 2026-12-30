// 宿主侧 SOCKS5 桥：监听 127.0.0.1:<随机端口>，把 CONNECT / UDP ASSOCIATE 请求转成 libzt 用户态 socket。
//
// 为什么需要它：
//   libzt 的 socket 都活在 lwIP 用户态协议栈里，mihomo（Go）无法直接连；
//   反过来 lwIP 里的 127.0.0.1 也不等于宿主内核的 loopback。
//   因此监听 socket 必须用宿主内核 socket，出站连接用 zts_* socket，桥接两套 fd 命名空间。
//
// 线程模型（1.0.1 起）：固定 1 个事件循环线程（epoll 管宿主侧 fd + 定时非阻塞 poll lwIP fd）
// + 2 个拨号工作线程（阻塞的 DNS/connect 不占用事件循环）。不再为每条连接创建线程。
// 唤醒：libzt 事件回调只往内部 eventfd 写 1，循环线程收到后调用 onEvent（由 ZtEngine 转到 Kotlin）。
//
// 支持：SOCKS5 无认证 + CONNECT（IPv4 / IPv6 / DOMAINNAME）+ UDP ASSOCIATE（IPv4 / IPv6 / DOMAINNAME）。
// 不支持：BIND（返回 0x07）。
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>

class Socks5Bridge {
public:
    Socks5Bridge();
    ~Socks5Bridge();

    Socks5Bridge(const Socks5Bridge&) = delete;
    Socks5Bridge& operator=(const Socks5Bridge&) = delete;

    /** 启动监听，返回实际端口；失败返回负值（-errno 或 -1） */
    int start();
    void stop();
    int port() const { return port_.load(); }

    /** ZT IPv6 开关：关闭时拒绝所有 IPv6 目标（CONNECT 与 UDP） */
    void setAllowIpv6(bool v);

    /** libzt 节点/网络事件回调。在桥事件循环线程中执行，必须尽快返回。需在 start() 前设置。 */
    void setEventHandler(std::function<void()> cb);

private:
    class Impl;
    std::unique_ptr<Impl> impl_;
    std::atomic<int> port_{0};
};
