#ifndef _GNU_SOURCE
#define _GNU_SOURCE  // accept4 / eventfd
#endif

#include "socks5_bridge.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include "ZeroTierSockets.h"

// 转为 libzt 事件回调 -> eventfd 的写入端。定义在此处，zt_engine.cpp 用 extern 引用。
std::atomic<int> g_ztEventFd{-1};

namespace {

constexpr int kDialWorkers = 2;
constexpr int kActivePollMs = 10;
constexpr int kIdlePollMs = 100;
constexpr size_t kHighWater = 512 * 1024;
constexpr int kZtConnectTimeoutMs = 8000;

constexpr uint8_t REP_SUCCEEDED = 0x00;
constexpr uint8_t REP_GENERAL_FAILURE = 0x01;
constexpr uint8_t REP_HOST_UNREACHABLE = 0x04;
constexpr uint8_t REP_COMMAND_NOT_SUPPORTED = 0x07;
constexpr uint8_t REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08;

int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

void sendRaw(int fd, const void* buf, size_t n) {
    if (fd < 0) return;
    const uint8_t* p = static_cast<const uint8_t*>(buf);
    size_t off = 0;
    while (off < n) {
        ssize_t w = ::send(fd, p + off, n - off, MSG_NOSIGNAL);
        if (w > 0) {
            off += static_cast<size_t>(w);
            continue;
        }
        if (w < 0 && errno == EINTR) continue;
        return;
    }
}

void sendReply(int fd, uint8_t rep) {
    const uint8_t msg[10] = {0x05, rep, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
    sendRaw(fd, msg, sizeof(msg));
}

bool isZtEagain() { return zts_errno == ZTS_EAGAIN || zts_errno == ZTS_EWOULDBLOCK; }

// 字面量 IP 直接通过；域名用 libzt 的 lwIP DNS 解析。
// allowIpv6=false 时拒绝 IPv6 结果。
bool resolveInsideZt(const std::string& host, bool allowIpv6, std::string& outIp) {
    in_addr a4{};
    in6_addr a6{};
    if (::inet_pton(AF_INET, host.c_str(), &a4) == 1) {
        outIp = host;
        return true;
    }
    if (::inet_pton(AF_INET6, host.c_str(), &a6) == 1) {
        if (!allowIpv6) return false;
        outIp = host;
        return true;
    }
    struct zts_hostent* he = zts_bsd_gethostbyname(host.c_str());
    if (he == nullptr || he->h_addr_list == nullptr) return false;
    for (int i = 0; he->h_addr_list[i] != nullptr; ++i) {
        char buf[INET6_ADDRSTRLEN] = {0};
        if (he->h_addrtype == ZTS_AF_INET && he->h_length == 4) {
            ::inet_ntop(AF_INET, he->h_addr_list[i], buf, sizeof(buf));
            outIp = buf;
            return true;
        }
        if (he->h_addrtype == ZTS_AF_INET6 && he->h_length == 16) {
            if (!allowIpv6) continue;
            ::inet_ntop(AF_INET6, he->h_addr_list[i], buf, sizeof(buf));
            outIp = buf;
            return true;
        }
    }
    return false;
}

// 阻塞拨号（只在 dial worker 线程调用）
int dialZt(const std::string& host, uint16_t port, bool allowIpv6, uint8_t* repCode) {
    std::string ip;
    if (!resolveInsideZt(host, allowIpv6, ip)) {
        *repCode = REP_HOST_UNREACHABLE;
        return -1;
    }
    const bool v6 = ip.find(':') != std::string::npos;
    int fd = zts_socket(v6 ? ZTS_AF_INET6 : ZTS_AF_INET, ZTS_SOCK_STREAM, 0);
    if (fd < 0) {
        *repCode = REP_GENERAL_FAILURE;
        return -1;
    }
    if (zts_connect(fd, ip.c_str(), port, kZtConnectTimeoutMs) != ZTS_ERR_OK) {
        zts_bsd_close(fd);
        *repCode = REP_HOST_UNREACHABLE;
        return -1;
    }
    *repCode = REP_SUCCEEDED;
    return fd;
}

struct Conn {
    enum State { HS_GREET, HS_REQ, DIALING, RELAY, UDP };

    uint64_t id = 0;
    State state = HS_GREET;
    bool udp = false;
    int fd = -1;      // TCP 客户端；UDP 会话时是宿主 UDP relay socket
    int ctrlFd = -1;  // UDP 会话的 TCP 控制连接
    int ztFd = -1;    // TCP 的 lwIP socket
    int ztFd4 = -1;   // UDP 的 lwIP IPv4 socket
    int ztFd6 = -1;   // UDP 的 lwIP IPv6 socket
    std::vector<uint8_t> hs;
    std::vector<uint8_t> in;  // host -> zt 待发缓冲
    size_t inOff = 0;
    std::vector<uint8_t> out;  // zt -> host 待写缓冲
    size_t outOff = 0;
    bool hostEof = false;
    bool ztEof = false;
    bool ztShutWr = false;
    bool hostShutWr = false;
    bool closed = false;
    uint32_t hostEvents = 0;
    int64_t lastActiveMs = 0;
    // UDP 会话状态
    sockaddr_storage clientAddr{};
    socklen_t clientLen = 0;
    bool hasClient = false;
};

struct DialJob {
    uint64_t connId;
    std::string host;
    uint16_t port;
};

struct DialDone {
    uint64_t connId;
    int ztFd;
    uint8_t rep;
};

}  // namespace

class Socks5Bridge::Impl {
public:
    Impl() = default;
    ~Impl() { stop(); }

    std::atomic<bool> running{false};
    std::atomic<bool> allowIpv6{true};
    std::function<void()> onEvent;

    int listenFd = -1;
    int epollFd = -1;
    int ztEventFd = -1;
    int wakeFd = -1;
    std::thread loopThread;
    std::thread workers[kDialWorkers];
    bool workersStarted = false;

    std::mutex dialMu;
    std::condition_variable dialCv;
    std::deque<DialJob> dialQueue;
    std::deque<DialDone> dialDone;
    bool stopWorkers = false;

    uint64_t nextId = 1;
    int64_t lastActivityMs = 0;
    std::unordered_map<uint64_t, std::shared_ptr<Conn>> conns;
    std::unordered_map<int, uint64_t> fdToId;

    int start();
    void stop();

    void run();
    void acceptAll();
    void handleEvent(int fd, uint32_t events);
    void dispatch(Conn* c, int fd, uint32_t events);

    void handleTcpEvent(const std::shared_ptr<Conn>& c, uint32_t events);
    void handleCtrlEvent(const std::shared_ptr<Conn>& c, uint32_t events);
    void handleRelayEvent(const std::shared_ptr<Conn>& c, uint32_t events);
    void readHostRelay(const std::shared_ptr<Conn>& c);
    void readHandshake(const std::shared_ptr<Conn>& c);
    bool processHandshake(const std::shared_ptr<Conn>& c);
    bool startDial(const std::shared_ptr<Conn>& c, const std::string& host, uint16_t port);
    bool setupUdp(const std::shared_ptr<Conn>& c);

    void dialWorker();
    void drainDial();

    void handleZtPoll();
    void flushIn(const std::shared_ptr<Conn>& c);
    void flushOut(const std::shared_ptr<Conn>& c);
    void readZtTcp(const std::shared_ptr<Conn>& c);
    void readZtUdp(const std::shared_ptr<Conn>& c, int zfd);
    int ensureUdpZt(const std::shared_ptr<Conn>& c, bool v6);
    void processUdpRequest(const std::shared_ptr<Conn>& c, const uint8_t* data, size_t n);
    void maybeFinish(const std::shared_ptr<Conn>& c);

    void closeConn(const std::shared_ptr<Conn>& c);
    void updateHostEvents(const std::shared_ptr<Conn>& c);
    void epollAdd(int fd, uint32_t events);
    bool epollMod(int fd, uint32_t events);
    void touch(const std::shared_ptr<Conn>& c);
    void handleZtEvent();
};

// ------------------------------------------------------------------ lifecycle

int Socks5Bridge::Impl::start() {
    if (running.load()) return 0;

    int lfd = ::socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (lfd < 0) return -errno;
    int one = 1;
    ::setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    if (::bind(lfd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        int e = errno;
        ::close(lfd);
        return -e;
    }
    if (::listen(lfd, 64) != 0) {
        int e = errno;
        ::close(lfd);
        return -e;
    }
    socklen_t len = sizeof(addr);
    if (::getsockname(lfd, reinterpret_cast<sockaddr*>(&addr), &len) != 0) {
        int e = errno;
        ::close(lfd);
        return -e;
    }
    listenFd = lfd;

    epollFd = ::epoll_create1(EPOLL_CLOEXEC);
    ztEventFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    wakeFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (epollFd < 0 || ztEventFd < 0 || wakeFd < 0) {
        stop();
        return -1;
    }
    epollAdd(listenFd, EPOLLIN);
    epollAdd(ztEventFd, EPOLLIN);
    epollAdd(wakeFd, EPOLLIN);

    g_ztEventFd.store(ztEventFd);
    stopWorkers = false;
    running.store(true);
    for (int i = 0; i < kDialWorkers; ++i) workers[i] = std::thread([this] { dialWorker(); });
    workersStarted = true;
    loopThread = std::thread([this] { run(); });
    return ntohs(addr.sin_port);
}

void Socks5Bridge::Impl::stop() {
    running.store(false);
    if (wakeFd >= 0) {
        uint64_t one = 1;
        ssize_t r = ::write(wakeFd, &one, sizeof(one));
        (void)r;
    }
    if (loopThread.joinable()) loopThread.join();

    stopWorkers = true;
    dialCv.notify_all();
    if (workersStarted) {
        for (auto& w : workers) {
            if (w.joinable()) w.join();
        }
        workersStarted = false;
    }

    std::vector<std::shared_ptr<Conn>> copy;
    copy.reserve(conns.size());
    for (auto& kv : conns) copy.push_back(kv.second);
    for (auto& c : copy) closeConn(c);
    conns.clear();
    fdToId.clear();
    {
        std::lock_guard<std::mutex> lk(dialMu);
        dialQueue.clear();
        dialDone.clear();
    }

    if (listenFd >= 0) {
        ::close(listenFd);
        listenFd = -1;
    }
    if (epollFd >= 0) {
        ::close(epollFd);
        epollFd = -1;
    }
    if (ztEventFd >= 0) {
        g_ztEventFd.store(-1);
        ::close(ztEventFd);
        ztEventFd = -1;
    }
    if (wakeFd >= 0) {
        ::close(wakeFd);
        wakeFd = -1;
    }
}

// ------------------------------------------------------------------ event loop

void Socks5Bridge::Impl::run() {
    epoll_event evs[64];
    while (running.load()) {
        handleZtPoll();
        drainDial();

        int64_t t = nowMs();
        bool active = false;
        for (auto& kv : conns) {
            const auto& c = kv.second;
            if (c->closed) continue;
            if ((c->state == Conn::RELAY || c->state == Conn::UDP) && (t - c->lastActiveMs) < 2000) {
                active = true;
                break;
            }
        }
        int timeout = active ? kActivePollMs : kIdlePollMs;
        int n = ::epoll_wait(epollFd, evs, 64, timeout);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < n && running.load(); ++i) {
            handleEvent(evs[i].data.fd, evs[i].events);
        }
    }
}

void Socks5Bridge::Impl::handleEvent(int fd, uint32_t events) {
    if (fd == ztEventFd) {
        uint64_t v = 0;
        while (::read(ztEventFd, &v, sizeof(v)) > 0) {
        }
        handleZtEvent();
        return;
    }
    if (fd == wakeFd) {
        uint64_t v = 0;
        while (::read(wakeFd, &v, sizeof(v)) > 0) {
        }
        drainDial();
        return;
    }
    if (fd == listenFd) {
        acceptAll();
        return;
    }
    auto it = fdToId.find(fd);
    if (it == fdToId.end()) return;
    auto cit = conns.find(it->second);
    if (cit == conns.end()) return;
    auto c = cit->second;
    dispatch(c.get(), fd, events);
}

void Socks5Bridge::Impl::dispatch(Conn* c, int fd, uint32_t events) {
    if (c == nullptr || c->closed) return;
    auto it = conns.find(c->id);
    if (it == conns.end()) return;
    auto sp = it->second;
    if (sp->udp) {
        if (fd == sp->ctrlFd) handleCtrlEvent(sp, events);
        else handleRelayEvent(sp, events);
    } else {
        handleTcpEvent(sp, events);
    }
}

void Socks5Bridge::Impl::acceptAll() {
    for (;;) {
        int cfd = ::accept4(listenFd, nullptr, nullptr, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        auto c = std::make_shared<Conn>();
        c->id = nextId++;
        c->fd = cfd;
        c->state = Conn::HS_GREET;
        conns[c->id] = c;
        fdToId[cfd] = c->id;
        epollAdd(cfd, EPOLLIN | EPOLLRDHUP);
        c->hostEvents = EPOLLIN | EPOLLRDHUP;
        touch(c);
    }
}

void Socks5Bridge::Impl::handleZtEvent() {
    if (onEvent) onEvent();
}

// ------------------------------------------------------------------ TCP side

void Socks5Bridge::Impl::handleTcpEvent(const std::shared_ptr<Conn>& c, uint32_t events) {
    if (c->closed) return;

    if (c->state == Conn::HS_GREET || c->state == Conn::HS_REQ) {
        if (events & (EPOLLIN | EPOLLHUP | EPOLLERR | EPOLLRDHUP)) readHandshake(c);
        return;
    }
    if (c->state == Conn::DIALING) {
        if (events & (EPOLLERR | EPOLLHUP)) closeConn(c);
        return;
    }
    if (c->state == Conn::RELAY) {
        if (events & EPOLLERR) {
            closeConn(c);
            return;
        }
        if (events & (EPOLLIN | EPOLLRDHUP | EPOLLHUP)) readHostRelay(c);
        if (c->closed) return;
        if (events & EPOLLOUT) flushOut(c);
        if (c->closed) return;
        maybeFinish(c);
    }
}

void Socks5Bridge::Impl::readHandshake(const std::shared_ptr<Conn>& c) {
    uint8_t buf[4096];
    for (;;) {
        if (c->closed) return;
        if (c->hs.size() > 65536) {
            closeConn(c);
            return;
        }
        ssize_t n = ::recv(c->fd, buf, sizeof(buf), 0);
        if (n > 0) {
            c->hs.insert(c->hs.end(), buf, buf + n);
            touch(c);
            if (!processHandshake(c)) {
                if (!c->closed) closeConn(c);
                return;
            }
            if (c->state == Conn::DIALING || c->state == Conn::UDP) return;
            continue;
        }
        if (n == 0) {
            closeConn(c);
            return;
        }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        closeConn(c);
        return;
    }
}

bool Socks5Bridge::Impl::processHandshake(const std::shared_ptr<Conn>& c) {
    if (c->state == Conn::HS_GREET) {
        if (c->hs.size() < 2) return true;
        if (c->hs[0] != 0x05) return false;
        size_t need = 2 + static_cast<size_t>(c->hs[1]);
        if (c->hs.size() < need) return true;
        // 不需要校验认证方法，固定回 0x00（无需认证）
        const uint8_t ok[2] = {0x05, 0x00};
        sendRaw(c->fd, ok, 2);
        c->hs.erase(c->hs.begin(), c->hs.begin() + static_cast<long>(need));
        c->state = Conn::HS_REQ;
    }
    if (c->state != Conn::HS_REQ) return true;
    if (c->hs.size() < 4) return true;
    if (c->hs[0] != 0x05) return false;
    const uint8_t cmd = c->hs[1];
    const uint8_t atyp = c->hs[3];

    std::string host;
    size_t addrEnd = 0;
    if (atyp == 0x01) {
        if (c->hs.size() < 10) return true;
        char buf[INET_ADDRSTRLEN] = {0};
        ::inet_ntop(AF_INET, c->hs.data() + 4, buf, sizeof(buf));
        host = buf;
        addrEnd = 8;
    } else if (atyp == 0x04) {
        if (c->hs.size() < 22) return true;
        char buf[INET6_ADDRSTRLEN] = {0};
        ::inet_ntop(AF_INET6, c->hs.data() + 4, buf, sizeof(buf));
        host = buf;
        addrEnd = 20;
    } else if (atyp == 0x03) {
        if (c->hs.size() < 5) return true;
        size_t hlen = c->hs[4];
        if (hlen == 0 || c->hs.size() < 5 + hlen + 2) return true;
        host.assign(reinterpret_cast<const char*>(c->hs.data() + 5), hlen);
        addrEnd = 5 + hlen;
    } else {
        sendReply(c->fd, REP_ADDRESS_TYPE_NOT_SUPPORTED);
        return false;
    }
    size_t total = addrEnd + 2;
    if (c->hs.size() < total) return true;
    uint16_t port = static_cast<uint16_t>((c->hs[addrEnd] << 8) | c->hs[addrEnd + 1]);
    c->hs.clear();

    if (cmd == 0x01) return startDial(c, host, port);
    if (cmd == 0x03) return setupUdp(c);
    sendReply(c->fd, REP_COMMAND_NOT_SUPPORTED);
    return false;
}

bool Socks5Bridge::Impl::startDial(const std::shared_ptr<Conn>& c, const std::string& host, uint16_t port) {
    if (!allowIpv6.load()) {
        in6_addr a6{};
        if (::inet_pton(AF_INET6, host.c_str(), &a6) == 1) {
            sendReply(c->fd, REP_HOST_UNREACHABLE);
            return false;
        }
    }
    {
        std::lock_guard<std::mutex> lk(dialMu);
        dialQueue.push_back(DialJob{c->id, host, port});
    }
    c->state = Conn::DIALING;
    dialCv.notify_one();
    updateHostEvents(c);
    return true;
}

bool Socks5Bridge::Impl::setupUdp(const std::shared_ptr<Conn>& c) {
    int rfd = ::socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (rfd < 0) {
        sendReply(c->fd, REP_GENERAL_FAILURE);
        return false;
    }
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    a.sin_port = 0;
    if (::bind(rfd, reinterpret_cast<sockaddr*>(&a), sizeof(a)) != 0) {
        ::close(rfd);
        sendReply(c->fd, REP_GENERAL_FAILURE);
        return false;
    }
    socklen_t alen = sizeof(a);
    if (::getsockname(rfd, reinterpret_cast<sockaddr*>(&a), &alen) != 0) {
        ::close(rfd);
        sendReply(c->fd, REP_GENERAL_FAILURE);
        return false;
    }
    uint16_t rport = ntohs(a.sin_port);
    const uint8_t ok[10] = {0x05, REP_SUCCEEDED, 0x00, 0x01, 127, 0, 0, 1,
                            static_cast<uint8_t>(rport >> 8), static_cast<uint8_t>(rport & 0xff)};
    sendRaw(c->fd, ok, sizeof(ok));

    c->udp = true;
    c->ctrlFd = c->fd;
    c->fd = rfd;
    c->state = Conn::UDP;
    fdToId[rfd] = c->id;
    epollAdd(rfd, EPOLLIN);
    epollMod(c->ctrlFd, EPOLLIN | EPOLLRDHUP);
    c->hostEvents = EPOLLIN | EPOLLRDHUP;
    touch(c);
    return true;
}

void Socks5Bridge::Impl::readHostRelay(const std::shared_ptr<Conn>& c) {
    uint8_t buf[65536];
    for (;;) {
        if (c->closed) return;
        if ((c->in.size() - c->inOff) >= kHighWater) break;
        ssize_t n = ::recv(c->fd, buf, sizeof(buf), 0);
        if (n > 0) {
            c->in.insert(c->in.end(), buf, buf + n);
            touch(c);
            flushIn(c);
            continue;
        }
        if (n == 0) {
            c->hostEof = true;
            break;
        }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        closeConn(c);
        return;
    }
    if (!c->closed) {
        updateHostEvents(c);
        if (!c->closed) maybeFinish(c);
    }
}

void Socks5Bridge::Impl::flushIn(const std::shared_ptr<Conn>& c) {
    if (c->closed || c->ztFd < 0) return;
    while (c->inOff < c->in.size()) {
        ssize_t w = zts_bsd_send(c->ztFd, c->in.data() + c->inOff, c->in.size() - c->inOff, 0);
        if (w > 0) {
            c->inOff += static_cast<size_t>(w);
            touch(c);
            continue;
        }
        if (w < 0 && isZtEagain()) break;
        closeConn(c);
        return;
    }
    if (c->inOff >= c->in.size()) {
        c->in.clear();
        c->inOff = 0;
    } else if (c->inOff > 65536) {
        c->in.erase(c->in.begin(), c->in.begin() + static_cast<long>(c->inOff));
        c->inOff = 0;
    }
}

void Socks5Bridge::Impl::flushOut(const std::shared_ptr<Conn>& c) {
    if (c->closed || c->fd < 0) return;
    while (c->outOff < c->out.size()) {
        ssize_t w = ::send(c->fd, c->out.data() + c->outOff, c->out.size() - c->outOff, MSG_NOSIGNAL);
        if (w > 0) {
            c->outOff += static_cast<size_t>(w);
            touch(c);
            continue;
        }
        if (w < 0 && errno == EINTR) continue;
        if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        closeConn(c);
        return;
    }
    if (c->outOff >= c->out.size()) {
        c->out.clear();
        c->outOff = 0;
    } else if (c->outOff > 65536) {
        c->out.erase(c->out.begin(), c->out.begin() + static_cast<long>(c->outOff));
        c->outOff = 0;
    }
    if (!c->closed) updateHostEvents(c);
}

void Socks5Bridge::Impl::maybeFinish(const std::shared_ptr<Conn>& c) {
    if (c->closed || c->udp) return;
    if (c->hostEof && c->inOff >= c->in.size() && !c->ztShutWr && c->ztFd >= 0) {
        zts_bsd_shutdown(c->ztFd, ZTS_SHUT_WR);
        c->ztShutWr = true;
    }
    if (c->ztEof && c->outOff >= c->out.size() && !c->hostShutWr && c->fd >= 0) {
        ::shutdown(c->fd, SHUT_WR);
        c->hostShutWr = true;
    }
    if (c->hostEof && c->ztEof && c->outOff >= c->out.size() && c->inOff >= c->in.size()) {
        closeConn(c);
    }
}

// ------------------------------------------------------------------ ZT side

void Socks5Bridge::Impl::readZtTcp(const std::shared_ptr<Conn>& c) {
    if (c->closed || c->ztFd < 0) return;
    uint8_t buf[65536];
    for (;;) {
        if ((c->out.size() - c->outOff) >= kHighWater) break;
        ssize_t n = zts_bsd_recv(c->ztFd, buf, sizeof(buf), 0);
        if (n > 0) {
            c->out.insert(c->out.end(), buf, buf + n);
            touch(c);
            continue;
        }
        if (n == 0) {
            c->ztEof = true;
            break;
        }
        if (isZtEagain()) break;
        c->ztEof = true;
        break;
    }
    flushOut(c);
    if (c->closed) return;
    updateHostEvents(c);
    maybeFinish(c);
}

void Socks5Bridge::Impl::handleZtPoll() {
    struct Item {
        uint64_t connId;
        int fd;
        bool udp;
    };
    std::vector<zts_pollfd> pfds;
    std::vector<Item> items;

    auto add = [&](uint64_t id, int fd, short ev, bool udp) {
        zts_pollfd p{};
        p.fd = fd;
        p.events = ev;
        p.revents = 0;
        pfds.push_back(p);
        items.push_back(Item{id, fd, udp});
    };

    for (auto& kv : conns) {
        const auto& c = kv.second;
        if (c->closed) continue;
        if (c->state == Conn::RELAY && c->ztFd >= 0 && !c->ztEof) {
            short ev = 0;
            if ((c->out.size() - c->outOff) < kHighWater) ev |= ZTS_POLLIN;
            if (c->inOff < c->in.size()) ev |= ZTS_POLLOUT;
            if (ev != 0) add(c->id, c->ztFd, ev, false);
        } else if (c->state == Conn::UDP) {
            if (c->ztFd4 >= 0) add(c->id, c->ztFd4, ZTS_POLLIN, true);
            if (c->ztFd6 >= 0 && allowIpv6.load()) add(c->id, c->ztFd6, ZTS_POLLIN, true);
        }
    }
    if (pfds.empty()) return;

    int n = zts_bsd_poll(pfds.data(), static_cast<zts_nfds_t>(pfds.size()), 0);
    if (n <= 0) return;
    for (size_t i = 0; i < pfds.size(); ++i) {
        short re = pfds[i].revents;
        if (re == 0) continue;
        auto it = conns.find(items[i].connId);
        if (it == conns.end()) continue;
        auto c = it->second;
        if (c->closed) continue;
        if (items[i].udp) {
            if (re & (ZTS_POLLIN | ZTS_POLLERR | ZTS_POLLHUP)) readZtUdp(c, items[i].fd);
        } else {
            if (re & (ZTS_POLLIN | ZTS_POLLERR | ZTS_POLLHUP)) readZtTcp(c);
            if (c->closed) continue;
            if (re & ZTS_POLLOUT) flushIn(c);
            if (c->closed) continue;
            if (re & (ZTS_POLLERR | ZTS_POLLHUP)) {
                c->ztEof = true;
                maybeFinish(c);
            }
        }
    }
}

// ------------------------------------------------------------------ UDP

int Socks5Bridge::Impl::ensureUdpZt(const std::shared_ptr<Conn>& c, bool v6) {
    int& slot = v6 ? c->ztFd6 : c->ztFd4;
    if (slot >= 0) return slot;
    int fd = zts_socket(v6 ? ZTS_AF_INET6 : ZTS_AF_INET, ZTS_SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    int fl = zts_bsd_fcntl(fd, ZTS_F_GETFL, 0);
    if (fl >= 0) zts_bsd_fcntl(fd, ZTS_F_SETFL, fl | ZTS_O_NONBLOCK);
    else zts_bsd_fcntl(fd, ZTS_F_SETFL, ZTS_O_NONBLOCK);
    if (!v6) {
        struct zts_sockaddr_in sa{};
        sa.sin_len = sizeof(sa);
        sa.sin_family = ZTS_AF_INET;
        sa.sin_port = 0;
        zts_bsd_bind(fd, reinterpret_cast<const struct zts_sockaddr*>(&sa), sizeof(sa));
    } else {
        struct zts_sockaddr_in6 sa6{};
        sa6.sin6_len = sizeof(sa6);
        sa6.sin6_family = ZTS_AF_INET6;
        sa6.sin6_port = 0;
        zts_bsd_bind(fd, reinterpret_cast<const struct zts_sockaddr*>(&sa6), sizeof(sa6));
    }
    slot = fd;
    return fd;
}

void Socks5Bridge::Impl::handleCtrlEvent(const std::shared_ptr<Conn>& c, uint32_t events) {
    (void)events;
    if (c->closed || c->ctrlFd < 0) return;
    uint8_t tmp[512];
    for (;;) {
        ssize_t n = ::recv(c->ctrlFd, tmp, sizeof(tmp), 0);
        if (n > 0) continue;
        if (n == 0) {
            closeConn(c);
            return;
        }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        closeConn(c);
        return;
    }
}

void Socks5Bridge::Impl::handleRelayEvent(const std::shared_ptr<Conn>& c, uint32_t events) {
    (void)events;
    if (c->closed) return;
    uint8_t buf[65536];
    for (;;) {
        sockaddr_storage src{};
        socklen_t slen = sizeof(src);
        ssize_t n = ::recvfrom(c->fd, buf, sizeof(buf), 0, reinterpret_cast<sockaddr*>(&src), &slen);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            closeConn(c);
            return;
        }
        if (n == 0) continue;
        auto* s4 = reinterpret_cast<sockaddr_in*>(&src);
        if (s4->sin_family != AF_INET || s4->sin_addr.s_addr != htonl(INADDR_LOOPBACK)) continue;
        memcpy(&c->clientAddr, &src, static_cast<size_t>(slen));
        c->clientLen = slen;
        c->hasClient = true;
        touch(c);
        processUdpRequest(c, buf, static_cast<size_t>(n));
        if (c->closed) return;
    }
}

void Socks5Bridge::Impl::processUdpRequest(const std::shared_ptr<Conn>& c, const uint8_t* data, size_t n) {
    if (n < 4) return;
    if (data[0] != 0 || data[1] != 0 || data[2] != 0) return;  // 不支持 FRAG
    const bool allowV6 = allowIpv6.load();
    const uint8_t atyp = data[3];
    size_t off = 4;
    char ipbuf[INET6_ADDRSTRLEN] = {0};
    bool v6 = false;

    if (atyp == 0x01) {
        if (n < off + 6) return;
        ::inet_ntop(AF_INET, data + off, ipbuf, sizeof(ipbuf));
        off += 4;
    } else if (atyp == 0x04) {
        if (!allowV6) return;
        if (n < off + 18) return;
        ::inet_ntop(AF_INET6, data + off, ipbuf, sizeof(ipbuf));
        off += 16;
        v6 = true;
    } else if (atyp == 0x03) {
        if (n < off + 1) return;
        size_t hlen = data[off++];
        if (hlen == 0 || n < off + hlen + 2) return;
        std::string host(reinterpret_cast<const char*>(data + off), hlen);
        off += hlen;
        std::string ip;
        if (!resolveInsideZt(host, allowV6, ip)) return;
        v6 = ip.find(':') != std::string::npos;
        std::snprintf(ipbuf, sizeof(ipbuf), "%s", ip.c_str());
    } else {
        return;
    }
    if (n < off + 2) return;
    uint16_t port = static_cast<uint16_t>((data[off] << 8) | data[off + 1]);
    off += 2;
    if (v6 && !allowV6) return;

    int zfd = ensureUdpZt(c, v6);
    if (zfd < 0) return;
    const uint8_t* payload = data + off;
    size_t plen = n - off;

    if (!v6) {
        in_addr a{};
        if (::inet_pton(AF_INET, ipbuf, &a) != 1) return;
        struct zts_sockaddr_in sa{};
        sa.sin_len = sizeof(sa);
        sa.sin_family = ZTS_AF_INET;
        sa.sin_port = htons(port);
        memcpy(&sa.sin_addr, &a, 4);
        zts_bsd_sendto(zfd, payload, plen, 0, reinterpret_cast<const struct zts_sockaddr*>(&sa), sizeof(sa));
    } else {
        in6_addr a6{};
        if (::inet_pton(AF_INET6, ipbuf, &a6) != 1) return;
        struct zts_sockaddr_in6 sa6{};
        sa6.sin6_len = sizeof(sa6);
        sa6.sin6_family = ZTS_AF_INET6;
        sa6.sin6_port = htons(port);
        memcpy(&sa6.sin6_addr, &a6, 16);
        zts_bsd_sendto(zfd, payload, plen, 0, reinterpret_cast<const struct zts_sockaddr*>(&sa6), sizeof(sa6));
    }
    touch(c);
}

void Socks5Bridge::Impl::readZtUdp(const std::shared_ptr<Conn>& c, int zfd) {
    if (c->closed) return;
    uint8_t buf[65536];
    for (;;) {
        if (c->closed) return;
        struct zts_sockaddr_storage from{};
        zts_socklen_t flen = sizeof(from);
        ssize_t n = zts_bsd_recvfrom(zfd, buf, sizeof(buf), 0,
                                     reinterpret_cast<struct zts_sockaddr*>(&from), &flen);
        if (n < 0) {
            if (isZtEagain()) break;
            break;
        }
        if (n == 0) continue;
        if (!c->hasClient) continue;

        auto* s4 = reinterpret_cast<zts_sockaddr_in*>(&from);
        auto* s6 = reinterpret_cast<zts_sockaddr_in6*>(&from);
        uint8_t hdr[24];
        size_t hlen = 0;
        if (s4->sin_family == ZTS_AF_INET) {
            hdr[0] = 0;
            hdr[1] = 0;
            hdr[2] = 0;
            hdr[3] = 0x01;
            memcpy(hdr + 4, &s4->sin_addr, 4);
            uint16_t p = ntohs(s4->sin_port);
            hdr[8] = static_cast<uint8_t>(p >> 8);
            hdr[9] = static_cast<uint8_t>(p & 0xff);
            hlen = 10;
        } else if (s6->sin6_family == ZTS_AF_INET6) {
            if (!allowIpv6.load()) continue;
            hdr[0] = 0;
            hdr[1] = 0;
            hdr[2] = 0;
            hdr[3] = 0x04;
            memcpy(hdr + 4, s6->sin6_addr.un.u8_addr, 16);
            uint16_t p = ntohs(s6->sin6_port);
            hdr[20] = static_cast<uint8_t>(p >> 8);
            hdr[21] = static_cast<uint8_t>(p & 0xff);
            hlen = 22;
        } else {
            continue;
        }
        std::vector<uint8_t> pkt;
        pkt.reserve(hlen + static_cast<size_t>(n));
        pkt.insert(pkt.end(), hdr, hdr + hlen);
        pkt.insert(pkt.end(), buf, buf + n);
        ::sendto(c->fd, pkt.data(), pkt.size(), 0, reinterpret_cast<sockaddr*>(&c->clientAddr), c->clientLen);
        touch(c);
    }
}

// ------------------------------------------------------------------ dial workers

void Socks5Bridge::Impl::dialWorker() {
    for (;;) {
        DialJob job;
        {
            std::unique_lock<std::mutex> lk(dialMu);
            dialCv.wait(lk, [&] { return stopWorkers || !dialQueue.empty(); });
            if (stopWorkers && dialQueue.empty()) return;
            job = dialQueue.front();
            dialQueue.pop_front();
        }
        uint8_t rep = REP_GENERAL_FAILURE;
        int zfd = dialZt(job.host, job.port, allowIpv6.load(), &rep);
        {
            std::lock_guard<std::mutex> lk(dialMu);
            dialDone.push_back(DialDone{job.connId, zfd, rep});
        }
        if (wakeFd >= 0) {
            uint64_t one = 1;
            ssize_t r = ::write(wakeFd, &one, sizeof(one));
            (void)r;
        }
    }
}

void Socks5Bridge::Impl::drainDial() {
    std::deque<DialDone> done;
    {
        std::lock_guard<std::mutex> lk(dialMu);
        done.swap(dialDone);
    }
    for (auto& d : done) {
        auto it = conns.find(d.connId);
        if (it == conns.end()) {
            if (d.ztFd >= 0) zts_bsd_close(d.ztFd);
            continue;
        }
        auto c = it->second;
        if (c->closed || c->state != Conn::DIALING) {
            if (d.ztFd >= 0) zts_bsd_close(d.ztFd);
            continue;
        }
        if (d.ztFd < 0) {
            sendReply(c->fd, d.rep);
            closeConn(c);
            continue;
        }
        int fl = zts_bsd_fcntl(d.ztFd, ZTS_F_GETFL, 0);
        if (fl >= 0) zts_bsd_fcntl(d.ztFd, ZTS_F_SETFL, fl | ZTS_O_NONBLOCK);
        c->ztFd = d.ztFd;
        c->state = Conn::RELAY;
        const uint8_t ok[10] = {0x05, REP_SUCCEEDED, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
        sendRaw(c->fd, ok, sizeof(ok));
        touch(c);
        updateHostEvents(c);
    }
}

// ------------------------------------------------------------------ helpers

void Socks5Bridge::Impl::updateHostEvents(const std::shared_ptr<Conn>& c) {
    if (c->closed || c->udp || c->fd < 0) return;
    uint32_t want = 0;
    switch (c->state) {
        case Conn::HS_GREET:
        case Conn::HS_REQ:
            want = EPOLLIN;
            break;
        case Conn::DIALING:
            want = 0;
            break;
        case Conn::RELAY:
            if (!c->hostEof && (c->in.size() - c->inOff) < kHighWater) want |= EPOLLIN | EPOLLRDHUP;
            if (c->outOff < c->out.size()) want |= EPOLLOUT;
            break;
        default:
            break;
    }
    if (want != c->hostEvents) {
        if (epollMod(c->fd, want)) c->hostEvents = want;
    }
}

void Socks5Bridge::Impl::closeConn(const std::shared_ptr<Conn>& c) {
    if (!c || c->closed) return;
    c->closed = true;

    auto closeHostFd = [this](int& fd) {
        if (fd < 0) return;
        if (epollFd >= 0) ::epoll_ctl(epollFd, EPOLL_CTL_DEL, fd, nullptr);
        fdToId.erase(fd);
        ::close(fd);
        fd = -1;
    };
    if (c->udp) {
        closeHostFd(c->ctrlFd);
        closeHostFd(c->fd);
    } else {
        closeHostFd(c->fd);
    }
    if (c->ztFd >= 0) {
        zts_bsd_close(c->ztFd);
        c->ztFd = -1;
    }
    if (c->ztFd4 >= 0) {
        zts_bsd_close(c->ztFd4);
        c->ztFd4 = -1;
    }
    if (c->ztFd6 >= 0) {
        zts_bsd_close(c->ztFd6);
        c->ztFd6 = -1;
    }
    conns.erase(c->id);
}

void Socks5Bridge::Impl::epollAdd(int fd, uint32_t events) {
    epoll_event ev{};
    ev.events = events;
    ev.data.fd = fd;
    ::epoll_ctl(epollFd, EPOLL_CTL_ADD, fd, &ev);
}

bool Socks5Bridge::Impl::epollMod(int fd, uint32_t events) {
    epoll_event ev{};
    ev.events = events;
    ev.data.fd = fd;
    return ::epoll_ctl(epollFd, EPOLL_CTL_MOD, fd, &ev) == 0;
}

void Socks5Bridge::Impl::touch(const std::shared_ptr<Conn>& c) {
    int64_t t = nowMs();
    lastActivityMs = t;
    if (c) c->lastActiveMs = t;
}

// ------------------------------------------------------------------ public wrapper

Socks5Bridge::Socks5Bridge() : impl_(std::make_unique<Impl>()) {}

Socks5Bridge::~Socks5Bridge() {
    if (impl_) impl_->stop();
}

int Socks5Bridge::start() {
    int p = impl_->start();
    if (p > 0) port_.store(p);
    return p;
}

void Socks5Bridge::stop() {
    impl_->stop();
    port_.store(0);
}

void Socks5Bridge::setAllowIpv6(bool v) {
    impl_->allowIpv6.store(v);
}

void Socks5Bridge::setEventHandler(std::function<void()> cb) {
    impl_->onEvent = std::move(cb);
}
