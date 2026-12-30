// 配置注入器（1.0.1）：在 Go 侧直接用 yaml.v3 的 Node 树对用户原始 YAML 做最小改写，
// 不再经过 Kotlin/SnakeYAML 的“解析→重新序列化”往返，因此注释、锚点/别名、键顺序都能保留。
//
// Kotlin 的 ProfileComposer 只负责分析（代理名冲突、优先级计划、DNS 合并后的目标值），
// 把要“设什么值”通过 spec JSON 传进来；这里只负责把值写进 YAML 节点。
package profile

import (
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strconv"
	"strings"

	yaml "go.yaml.in/yaml/v3"
)

type dnsSpec struct {
	Enable       *bool               `json:"enable,omitempty"`
	Nameserver   []string            `json:"nameserver,omitempty"`
	SetFakeIp    bool                `json:"setFakeIp,omitempty"`
	FakeIpRange  string              `json:"fakeIpRange,omitempty"`
	Policy       map[string][]string `json:"policy,omitempty"`
	FakeIpFilter []string            `json:"fakeIpFilter,omitempty"`
}

type ztMihomoOrbit struct {
	World string `json:"world"`
	Seed  string `json:"seed"`
}

type ztMihomoNetwork struct {
	Network   string `json:"network"`
	ProxyName string `json:"proxyName"`
	StateDir  string `json:"stateDir"`
}

// ztMihomoSpec：实验后端——由 mihomo 内置的 zerotier 出站直接拨号（替代 libzt + SOCKS5 桥）。
// 每个网络一个独立出站、独立身份目录（zerotier-go 同一 state-dir 不能共用身份）。
type ztMihomoSpec struct {
	Planet   string            `json:"planet,omitempty"`
	Orbit    []ztMihomoOrbit   `json:"orbit,omitempty"`
	Networks []ztMihomoNetwork `json:"networks,omitempty"`
}

type injectSpec struct {
	ZtProxyName       string        `json:"ztProxyName"`
	ZtSocksPort       int           `json:"ztSocksPort"`
	ZtSocksUdp        bool          `json:"ztSocksUdp"`
	ZtMihomo          *ztMihomoSpec `json:"ztMihomo,omitempty"`
	PrependRules      []string      `json:"prependRules"`
	AppendMatchDirect bool          `json:"appendMatchDirect"`
	Dns               *dnsSpec      `json:"dns,omitempty"`
	Ipv6              *bool         `json:"ipv6,omitempty"`
	LogLevel          string        `json:"logLevel,omitempty"`
	GeoAutoUpdate     bool          `json:"geoAutoUpdate"`
	GeoInterval       int           `json:"geoUpdateInterval"`
	FindProcessMode   string        `json:"findProcessMode,omitempty"`
}

const (
	geoURLMMDB    = "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geoip.metadb"
	geoURLGeoIP   = "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geoip.dat"
	geoURLGeosite = "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geosite.dat"
	geoURLASN     = "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/GeoLite2-ASN.mmdb"
)

var neutralizedPortKeys = []string{"port", "socks-port", "mixed-port", "redir-port", "tproxy-port"}

var removedRootKeys = []string{
	"tun", "listeners", "interface-name", "routing-mark", "external-controller",
	"external-controller-tls", "external-ui", "external-ui-url", "external-ui-name",
}

func Compose(profileYAML string, specJSON string) (string, error) {
	var spec injectSpec
	if err := json.Unmarshal([]byte(specJSON), &spec); err != nil {
		return "", fmt.Errorf("解析注入参数失败: %w", err)
	}
	// ZtSocksPort == 0 且未启用 ztMihomo：未配置 ZeroTier 网络，只使用 Clash（不注入 ZT 出站）
	if spec.ZtMihomo == nil && (spec.ZtSocksPort < 0 || spec.ZtSocksPort > 65535) {
		return "", fmt.Errorf("无效的 ZT SOCKS 端口: %d", spec.ZtSocksPort)
	}
	if spec.ZtMihomo != nil {
		if len(spec.ZtMihomo.Networks) == 0 {
			return "", errors.New("ztMihomo 未配置任何网络")
		}
		for _, n := range spec.ZtMihomo.Networks {
			if n.Network == "" || n.ProxyName == "" || n.StateDir == "" {
				return "", fmt.Errorf("ztMihomo 网络参数不完整: %+v", n)
			}
		}
	}
	if spec.ZtProxyName == "" {
		spec.ZtProxyName = "ZT"
	}

	var doc yaml.Node
	if err := yaml.Unmarshal([]byte(profileYAML), &doc); err != nil {
		return "", fmt.Errorf("解析配置 YAML 失败: %w", err)
	}
	if len(doc.Content) == 0 {
		return "", errors.New("Clash 配置为空")
	}
	root := doc.Content[0]
	if root.Kind == yaml.AliasNode && root.Alias != nil {
		root = root.Alias
	}
	if root.Kind != yaml.MappingNode {
		return "", errors.New("Clash 配置顶层必须是 YAML 映射")
	}

	// 1) proxies 追加 ZT 出站：
	//    - 默认：指向本机 libzt SOCKS5 桥的 socks5 出站；
	//    - 实验（ztMihomo）：每个网络一个 mihomo 内置 zerotier 出站。
	proxies, err := getOrCreateSeq(root, "proxies")
	if err != nil {
		return "", err
	}
	proxies.Style = 0
	if spec.ZtMihomo != nil {
		for _, net := range spec.ZtMihomo.Networks {
			kv := []interface{}{
				"name", scalarNode(net.ProxyName),
				"type", scalarNode("zerotier"),
				"network", scalarNode(net.Network),
				"state-dir", scalarNode(net.StateDir),
				"udp", boolNode(spec.ZtSocksUdp),
			}
			if spec.ZtMihomo.Planet != "" {
				kv = append(kv, "planet", scalarNode(spec.ZtMihomo.Planet))
			}
			if len(spec.ZtMihomo.Orbit) > 0 {
				orbits := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
				for _, o := range spec.ZtMihomo.Orbit {
					orbits.Content = append(orbits.Content, mapNode(
						"world", scalarNode(o.World),
						"seed", scalarNode(o.Seed),
					))
				}
				kv = append(kv, "orbit", orbits)
			}
			proxies.Content = append(proxies.Content, mapNode(kv...))
		}
	} else if spec.ZtSocksPort > 0 {
		proxy := mapNode(
			"name", scalarNode(spec.ZtProxyName),
			"type", scalarNode("socks5"),
			"server", scalarNode("127.0.0.1"),
			"port", intNode(spec.ZtSocksPort),
			"udp", boolNode(spec.ZtSocksUdp),
		)
		proxies.Content = append(proxies.Content, proxy)
	}

	// 2) rules：注入规则 + 用户原规则；缺 MATCH 时追加 MATCH,DIRECT
	rules, err := getOrCreateSeq(root, "rules")
	if err != nil {
		return "", err
	}
	rules.Style = 0
	prefix := make([]*yaml.Node, 0, len(spec.PrependRules)+1)
	for _, r := range spec.PrependRules {
		prefix = append(prefix, scalarNode(r))
	}
	rules.Content = append(prefix, rules.Content...)
	if spec.AppendMatchDirect {
		rules.Content = append(rules.Content, scalarNode("MATCH,DIRECT"))
	}

	// 3) dns
	if spec.Dns != nil {
		if err := applyDNS(root, spec.Dns); err != nil {
			return "", err
		}
	}

	// 4) geo 数据：App 内置 geo 文件 + 镜像 + 自动更新
	setMappingValue(root, "geo-auto-update", boolNode(spec.GeoAutoUpdate))
	interval := spec.GeoInterval
	if interval <= 0 {
		interval = 168
	}
	setMappingValue(root, "geo-update-interval", intNode(interval))
	setMappingValue(root, "geox-url", mapNode(
		"mmdb", scalarNode(geoURLMMDB),
		"geoip", scalarNode(geoURLGeoIP),
		"geosite", scalarNode(geoURLGeosite),
		"asn", scalarNode(geoURLASN),
	))

	// 5) IPv6 / 日志级别 / 进程匹配模式
	if spec.Ipv6 != nil {
		setMappingValue(root, "ipv6", boolNode(*spec.Ipv6))
	}
	if lv := normalizeLogLevel(spec.LogLevel); lv != "" {
		setMappingValue(root, "log-level", scalarNode(lv))
	}
	if spec.FindProcessMode != "" {
		setMappingValue(root, "find-process-mode", scalarNode(spec.FindProcessMode))
	}

	// 6) 关闭手机端不需要的监听端口与 tun/控制器
	for _, k := range neutralizedPortKeys {
		if val, ok := findMappingValue(root, k); ok {
			_ = val
			setMappingValue(root, k, intNode(0))
		}
	}
	for _, k := range removedRootKeys {
		removeMappingKey(root, k)
	}

	var sb strings.Builder
	enc := yaml.NewEncoder(&sb)
	enc.SetIndent(2)
	if err := enc.Encode(&doc); err != nil {
		return "", fmt.Errorf("输出配置失败: %w", err)
	}
	if err := enc.Close(); err != nil {
		return "", fmt.Errorf("输出配置失败: %w", err)
	}
	return sb.String(), nil
}

func applyDNS(root *yaml.Node, d *dnsSpec) error {
	dnsNode, ok := findMappingValue(root, "dns")
	if !ok || dnsNode == nil || isNullNode(dnsNode) {
		dnsNode = &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
		if !ok {
			setMappingValue(root, "dns", dnsNode)
		} else {
			setMappingValue(root, "dns", dnsNode)
		}
	}
	if dnsNode.Kind == yaml.AliasNode && dnsNode.Alias != nil {
		dnsNode = dnsNode.Alias
	}
	if dnsNode.Kind != yaml.MappingNode {
		return errors.New("配置中的 dns 字段不是映射")
	}

	if d.Enable != nil {
		setMappingValue(dnsNode, "enable", boolNode(*d.Enable))
	}
	if len(d.Nameserver) > 0 {
		setMappingValue(dnsNode, "nameserver", strSeq(d.Nameserver))
	}
	if d.SetFakeIp {
		setMappingValue(dnsNode, "enhanced-mode", scalarNode("fake-ip"))
		rangeStr := d.FakeIpRange
		if rangeStr == "" {
			rangeStr = "198.18.0.1/16"
		}
		if _, exists := findMappingValue(dnsNode, "fake-ip-range"); !exists {
			setMappingValue(dnsNode, "fake-ip-range", scalarNode(rangeStr))
		}
	}
	if len(d.Policy) > 0 {
		var policyNode *yaml.Node
		if existing, ok := findMappingValue(dnsNode, "nameserver-policy"); ok && existing != nil && existing.Kind == yaml.MappingNode {
			policyNode = existing
		} else {
			policyNode = &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
			setMappingValue(dnsNode, "nameserver-policy", policyNode)
		}
		keys := make([]string, 0, len(d.Policy))
		for k := range d.Policy {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			setMappingValue(policyNode, k, strSeq(d.Policy[k]))
		}
	}
	if len(d.FakeIpFilter) > 0 {
		setMappingValue(dnsNode, "fake-ip-filter", strSeq(d.FakeIpFilter))
	}
	return nil
}

func normalizeLogLevel(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "debug", "info", "warning", "error", "silent":
		return strings.ToLower(strings.TrimSpace(raw))
	case "off":
		return "silent"
	default:
		return ""
	}
}

// ------------------------------------------------------------------ YAML node helpers

func scalarNode(v string) *yaml.Node {
	return &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: v}
}

func intNode(v int) *yaml.Node {
	return &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!int", Value: strconv.Itoa(v)}
}

func boolNode(v bool) *yaml.Node {
	return &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!bool", Value: strconv.FormatBool(v)}
}

func isNullNode(n *yaml.Node) bool {
	return n == nil || (n.Kind == yaml.ScalarNode && (n.Tag == "!!null" || n.Value == ""))
}

func strSeq(items []string) *yaml.Node {
	seq := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
	for _, s := range items {
		seq.Content = append(seq.Content, scalarNode(s))
	}
	return seq
}

func mapNode(kv ...interface{}) *yaml.Node {
	m := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	for i := 0; i+1 < len(kv); i += 2 {
		key, _ := kv[i].(string)
		val, _ := kv[i+1].(*yaml.Node)
		if val == nil {
			val = scalarNode("")
		}
		m.Content = append(m.Content, scalarNode(key), val)
	}
	return m
}

// findMappingKey 返回 key 节点下标（-1 表示不存在）
func findMappingKey(m *yaml.Node, key string) int {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return i
		}
	}
	return -1
}

func findMappingValue(m *yaml.Node, key string) (*yaml.Node, bool) {
	idx := findMappingKey(m, key)
	if idx < 0 {
		return nil, false
	}
	return m.Content[idx+1], true
}

// setMappingValue 已存在则替换值（继承原注释），不存在则追加到末尾
func setMappingValue(m *yaml.Node, key string, val *yaml.Node) {
	idx := findMappingKey(m, key)
	if idx >= 0 {
		old := m.Content[idx+1]
		if old != nil {
			val.HeadComment = old.HeadComment
			val.LineComment = old.LineComment
			val.FootComment = old.FootComment
		}
		m.Content[idx+1] = val
		return
	}
	m.Content = append(m.Content, scalarNode(key), val)
}

func removeMappingKey(m *yaml.Node, key string) {
	idx := findMappingKey(m, key)
	if idx < 0 {
		return
	}
	m.Content = append(m.Content[:idx], m.Content[idx+2:]...)
}

func getOrCreateSeq(root *yaml.Node, key string) (*yaml.Node, error) {
	val, ok := findMappingValue(root, key)
	if !ok || isNullNode(val) {
		seq := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
		setMappingValue(root, key, seq)
		return seq, nil
	}
	if val.Kind == yaml.AliasNode && val.Alias != nil {
		val = val.Alias
	}
	if val.Kind != yaml.SequenceNode {
		// 例如 `proxies: {}` 或意外类型：替换为空序列（与 mihomo 容错一致）
		if val.Kind == yaml.MappingNode && len(val.Content) == 0 {
			seq := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq"}
			setMappingValue(root, key, seq)
			return seq, nil
		}
		return nil, fmt.Errorf("配置中的 %s 字段不是列表", key)
	}
	return val, nil
}
