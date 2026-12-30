// ClashTier mihomo 内核极简封装：把 mihomo 编译为 libclash.so，由 C++ JNI 层调用。
//
// 设计要点（与 CMFA 的 cfa/native 保持同一路线，但只保留 TUN 场景必需的部分）：
//   - 构建标签必须带 `cmfa`：mihomo 在 cmfa 标签下走 `server_notandroid.go` 分支，
//     不依赖 Android PackageManager 的 JNI 探测，而是完全由宿主 VpnService 管理路由；
//   - TUN 的 fd 由 Kotlin 侧 VpnService.establish() 建立后传入；
//   - 本 App 已在 VpnService 中 addDisallowedApplication(自身包名)，因此内核与 libzt
//     的 socket 天然绕过 VPN，不需要再回调 protect()；
//   - 系统 DNS 由 Kotlin 侧读取 ConnectivityManager 后通过 clash_init 传入。
package main

/*
#cgo CXXFLAGS: -std=c++17
#cgo LDFLAGS: -llog
#include <stdlib.h>
#include "bridge.h"
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unsafe"

	"github.com/metacubex/mihomo/component/updater"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/hub/executor"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	logrus "github.com/sirupsen/logrus"
)

func main() {}

var (
	mu       sync.Mutex
	tunClose io.Closer
	lastErr  string
	// mihomo 的 geo 自动更新注册只应做一次（RegisterGeoUpdater 内部会起常驻协程）
	geoUpdaterOnce sync.Once
)

func writeErr(errbuf *C.char, errlen C.int, err error) {
	if err == nil {
		lastErr = ""
	} else {
		lastErr = err.Error()
		log.Errorln("[ClashTier] %s", lastErr)
	}
	if errbuf == nil || errlen <= 0 {
		return
	}
	msg := ""
	if err != nil {
		msg = err.Error()
	}
	buf := unsafe.Slice((*byte)(unsafe.Pointer(errbuf)), int(errlen))
	n := copy(buf[:len(buf)-1], msg)
	buf[n] = 0
}

//export clash_init
func clash_init(home *C.char, version *C.char, sdk C.int, dnsCsv *C.char, errbuf *C.char, errlen C.int) C.int {
	mu.Lock()
	defer mu.Unlock()

	h := C.GoString(home)
	constant.SetHomeDir(h)
	if v := C.GoString(version); v != "" {
		constant.Version = v
	}

	// Android 上 stdout 不可见：把 mihomo 日志落到 clash home，便于排查 TUN/DNS/出站问题。
	// 级别由配置里的 log-level 控制（clash_load_config 会应用），init 阶段默认只保留警告以上，
	// 避免之前固定 DEBUG 导致每条连接/每个 DNS 都写文件（耗电 + 占闪存）。
	// 追加 O_APPEND：App 的「清空日志」会在服务运行期间把该文件截断为 0 字节，
	// 若不带 O_APPEND，logrus 持有的 fd 偏移仍停在原位置，后续写入会在文件头留下空洞。
	if logFile, err := os.OpenFile(filepath.Join(h, "mihomo.log"), os.O_CREATE|os.O_WRONLY|os.O_TRUNC|os.O_APPEND, 0600); err == nil {
		logrus.SetOutput(logFile)
	}
	log.SetLevel(log.WARNING)

	var servers []string
	for _, s := range strings.Split(C.GoString(dnsCsv), ",") {
		s = strings.TrimSpace(s)
		if s != "" {
			servers = append(servers, s)
		}
	}
	// cmfa 标签下 mihomo 的系统 DNS 由宿主注入（见 dns/patch_android.go）
	dns.UpdateSystemDNS(servers)

	log.Infoln("[ClashTier] clash_init home=%s sdk=%d systemDns=%v", h, int(sdk), servers)
	writeErr(errbuf, errlen, nil)
	return 0
}

//export clash_load_config
func clash_load_config(yaml *C.char, spec *C.char, errbuf *C.char, errlen C.int) C.int {
	mu.Lock()
	defer mu.Unlock()

	// 注入（追加 ZT socks5 出站、前置规则、DNS、IPv6、日志级别、geo 配置、关闭监听）
	// 全在 Go 侧对原始 YAML 节点树做最小改写，保留用户注释/锚点。
	text, err := composeProfile(C.GoString(yaml), C.GoString(spec))
	if err != nil {
		writeErr(errbuf, errlen, err)
		return 1
	}
	raw, err := config.UnmarshalRawConfig([]byte(text))
	if err != nil {
		writeErr(errbuf, errlen, fmt.Errorf("解析配置失败: %w", err))
		return 1
	}

	// 兜底：所有监听端口与 tun 一律关闭（composeProfile 已经处理过）
	raw.Tun.Enable = false
	raw.Tun.AutoRoute = false
	raw.Tun.AutoDetectInterface = false
	raw.Port = 0
	raw.SocksPort = 0
	raw.MixedPort = 0
	raw.RedirPort = 0
	raw.TProxyPort = 0
	raw.ExternalController = ""
	raw.ExternalControllerTLS = ""

	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		writeErr(errbuf, errlen, fmt.Errorf("装载配置失败: %w", err))
		return 1
	}

	hub.ApplyConfig(cfg)
	// 实验后端：mihomo 的 zerotier 出站是懒启动（首次 DialContext 时才建节点、加入网络）。
	// 若不主动触发，首条规则尚未生成时永远不会有流量命中它，节点也就不会去 controller 拉配置。
	// 这里异步探测一次：让节点开始 join/取配置，随后由写盘的 networks.d/<id>.conf 驱动 App 生成规则。
	probeZtMihomo(C.GoString(spec))
	// c-shared 构建不会执行 mihomo 的 main.go，所以 geo-auto-update 的注册要在宿主里补上。
	// ApplyConfig 已经通过 updateUpdater 把 geo-auto-update / geo-update-interval 写进 updater 包。
	if updater.GeoAutoUpdate() {
		geoUpdaterOnce.Do(updater.RegisterGeoUpdater)
	}
	writeErr(errbuf, errlen, nil)
	return 0
}

// probeZtMihomo 解析 spec 里的 ztMihomo.networks，对每个 zerotier 出站做一次短超时的拨号探测，
// 仅用于触发 outbound.ensureStarted() 启动节点；目标地址与端口本身不重要（失败无妨）。
func probeZtMihomo(specJSON string) {
	if specJSON == "" {
		return
	}
	var spec struct {
		ZtMihomo *struct {
			Networks []struct {
				ProxyName string `json:"proxyName"`
			} `json:"networks"`
		} `json:"ztMihomo"`
	}
	if err := json.Unmarshal([]byte(specJSON), &spec); err != nil || spec.ZtMihomo == nil {
		return
	}
	for _, n := range spec.ZtMihomo.Networks {
		name := n.ProxyName
		if name == "" {
			continue
		}
		go func() {
			p, ok := tunnel.Proxies()[name]
			if !ok {
				return
			}
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			meta := &constant.Metadata{
				DstIP:   netip.MustParseAddr("10.0.0.1"),
				DstPort: 1,
				Type:    constant.TUN,
			}
			conn, err := p.DialContext(ctx, meta)
			if err == nil && conn != nil {
				_ = conn.Close()
			}
			log.Debugln("[ClashTier] zerotier probe %s: %v", name, err)
		}()
	}
}

//export clash_start_tun
func clash_start_tun(fd C.int, stack *C.char, gateway *C.char, portal *C.char, dnsSrv *C.char, errbuf *C.char, errlen C.int) C.int {
	mu.Lock()
	defer mu.Unlock()

	if tunClose != nil {
		_ = tunClose.Close()
		tunClose = nil
	}

	options, err := buildTunOptions(int(fd), C.GoString(stack), C.GoString(gateway), C.GoString(dnsSrv))
	if err != nil {
		writeErr(errbuf, errlen, err)
		return 1
	}

	closer, err := sing_tun.New(options, tunnel.Tunnel)
	if err != nil {
		writeErr(errbuf, errlen, fmt.Errorf("启动 TUN 失败: %w", err))
		return 1
	}
	tunClose = closer
	log.Infoln("[ClashTier] TUN listener started (fd=%d stack=%s)", int(fd), C.GoString(stack))
	writeErr(errbuf, errlen, nil)
	return 0
}

func buildTunOptions(fd int, stack, gateway, dnsSrv string) (LC.Tun, error) {
	var options LC.Tun

	tunStack, ok := constant.StackTypeMapping[strings.ToLower(stack)]
	if !ok {
		tunStack = constant.TunSystem
	}

	var prefix4, prefix6 []netip.Prefix
	for _, s := range strings.Split(gateway, ",") { // 例如 "172.19.0.1/30" 或 "172.19.0.1/30,fdfe:dcba:9876::1/126"
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		p, err := netip.ParsePrefix(s)
		if err != nil {
			return options, fmt.Errorf("无效的 TUN 网关 %q: %w", s, err)
		}
		if p.Addr().Is4() {
			prefix4 = append(prefix4, p)
		} else {
			prefix6 = append(prefix6, p)
		}
	}
	if len(prefix4) == 0 && len(prefix6) == 0 {
		return options, errors.New("缺少 TUN 网关地址")
	}

	var hijack []string
	for _, s := range strings.Split(dnsSrv, ",") {
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		hijack = append(hijack, netip.AddrPortFrom(netip.MustParseAddr(s), 53).String())
	}

	raw, _ := json.Marshal(map[string]any{
		"fd": fd, "stack": tunStack.String(), "gateway4": prefix4, "gateway6": prefix6, "dnsHijack": hijack,
	})
	log.Debugln("[ClashTier] TUN options: %s", string(raw))

	return LC.Tun{
		Enable:              true,
		Device:              sing_tun.InterfaceName,
		Stack:               tunStack,
		DNSHijack:           hijack,
		AutoRoute:           false, // 路由由 Kotlin 侧 VpnService.Builder 添加
		AutoDetectInterface: false, // 出站接口由系统按 socket 决定（本 App 不在 VPN 内）
		Inet4Address:        prefix4,
		Inet6Address:        prefix6,
		MTU:                 9000,
		FileDescriptor:      fd,
	}, nil
}

//export clash_stop_tun
func clash_stop_tun() {
	mu.Lock()
	defer mu.Unlock()
	if tunClose != nil {
		_ = tunClose.Close()
		tunClose = nil
	}
}

//export clash_stop
func clash_stop() {
	mu.Lock()
	defer mu.Unlock()
	if tunClose != nil {
		_ = tunClose.Close()
		tunClose = nil
	}
	executor.Shutdown()
}

//export clash_version
func clash_version() *C.char {
	return C.CString(constant.Version)
}
