package profile

import (
	"encoding/json"
	"strings"
	"testing"

	yaml "go.yaml.in/yaml/v3"
)

func mustSpec(t *testing.T, spec injectSpec) string {
	t.Helper()
	b, err := json.Marshal(spec)
	if err != nil {
		t.Fatalf("marshal spec: %v", err)
	}
	return string(b)
}

func decodeProfile(t *testing.T, text string) (tree map[string]any, doc string) {
	t.Helper()
	var out map[string]any
	if err := yaml.Unmarshal([]byte(text), &out); err != nil {
		t.Fatalf("unmarshal output: %v\n%s", err, text)
	}
	return out, text
}

const sampleProfile = `# 顶部注释：保留我
mixed-port: 7890
port: 7891
mode: rule
log-level: debug
external-controller: 127.0.0.1:9090
tun:
  enable: true
  stack: gvisor
dns:
  enable: true
  enhanced-mode: fake-ip
  fake-ip-range: 198.18.0.1/16
  nameserver:
    - 223.5.5.5
  nameserver-policy:
    "+.google.com": 8.8.8.8
x-base: &base
  type: ss
  cipher: aes-128-gcm
proxies:
  - name: ProxyA
    <<: *base
    server: 1.2.3.4
    port: 8388
    password: x
proxy-groups:
  - name: PROXY
    type: select
    proxies:
      - ProxyA
rules:
  - DOMAIN-SUFFIX,google.com,PROXY # 行尾注释
  - MATCH,PROXY
`

func TestComposeProfileInjectsWithoutLosingCommentsOrAnchors(t *testing.T) {
	spec := mustSpec(t, injectSpec{
		ZtProxyName:       "ZT",
		ZtSocksPort:       10808,
		ZtSocksUdp:        true,
		PrependRules:      []string{"IP-CIDR,10.147.0.0/16,ZT", "IP-CIDR,fd00:1::/64,ZT"},
		AppendMatchDirect: false,
		Dns: &dnsSpec{
			Nameserver:   []string{"192.168.1.1", "223.5.5.5"},
			Policy:       map[string][]string{"+.corp.internal": {"tcp://10.147.0.1#ZT"}},
			FakeIpFilter: []string{"+.corp.internal"},
		},
		Ipv6:            boolPtr(false),
		LogLevel:        "off",
		GeoAutoUpdate:   true,
		GeoInterval:     168,
		FindProcessMode: "off",
	})
	out, err := Compose(sampleProfile, spec)
	if err != nil {
		t.Fatalf("composeProfile: %v", err)
	}

	// 注释 / 锚点 / 别名的文本必须原样保留（yaml.v3 节点树改写，不经过重新序列化）
	if !strings.Contains(out, "# 顶部注释：保留我") {
		t.Errorf("top comment lost:\n%s", out)
	}
	if !strings.Contains(out, "&base") || !strings.Contains(out, "*base") {
		t.Errorf("anchor/alias lost:\n%s", out)
	}

	root, _ := decodeProfile(t, out)

	// 端口归零；tun / 控制器移除
	for _, k := range []string{"mixed-port", "port"} {
		if v, _ := root[k].(int); v != 0 {
			t.Errorf("%s should be 0, got %v", k, root[k])
		}
	}
	for _, k := range []string{"tun", "external-controller"} {
		if _, ok := root[k]; ok {
			t.Errorf("%s should be removed", k)
		}
	}

	// 全局项
	if root["log-level"] != "silent" {
		t.Errorf("log-level = %v, want silent", root["log-level"])
	}
	if root["ipv6"] != false {
		t.Errorf("ipv6 = %v, want false", root["ipv6"])
	}
	if root["find-process-mode"] != "off" {
		t.Errorf("find-process-mode = %v, want off", root["find-process-mode"])
	}
	if root["geo-auto-update"] != true {
		t.Errorf("geo-auto-update = %v, want true", root["geo-auto-update"])
	}
	if v, _ := root["geo-update-interval"].(int); v != 168 {
		t.Errorf("geo-update-interval = %v, want 168", root["geo-update-interval"])
	}
	if geox, ok := root["geox-url"].(map[string]any); !ok || geox["mmdb"] == "" {
		t.Errorf("geox-url missing mmdb: %v", root["geox-url"])
	}

	// proxies：原有节点保留（含 merge key），末尾追加 socks5+udp
	proxies, _ := root["proxies"].([]any)
	if len(proxies) != 2 {
		t.Fatalf("proxies len = %d, want 2", len(proxies))
	}
	zt, _ := proxies[1].(map[string]any)
	if zt["name"] != "ZT" || zt["type"] != "socks5" || zt["server"] != "127.0.0.1" {
		t.Errorf("unexpected zt proxy: %v", zt)
	}
	if v, _ := zt["port"].(int); v != 10808 {
		t.Errorf("zt port = %v, want 10808", zt["port"])
	}
	if zt["udp"] != true {
		t.Errorf("zt udp = %v, want true", zt["udp"])
	}

	// rules：注入规则在前，原规则顺序不变
	rules, _ := root["rules"].([]any)
	wantRules := []string{
		"IP-CIDR,10.147.0.0/16,ZT",
		"IP-CIDR,fd00:1::/64,ZT",
		"DOMAIN-SUFFIX,google.com,PROXY",
		"MATCH,PROXY",
	}
	if len(rules) != len(wantRules) {
		t.Fatalf("rules = %v", rules)
	}
	for i, w := range wantRules {
		if rules[i] != w {
			t.Errorf("rule[%d] = %v, want %s", i, rules[i], w)
		}
	}

	// dns：nameserver 覆盖，policy 合并（保留原 "+.google.com"），fake-ip-filter 写入
	dns, _ := root["dns"].(map[string]any)
	ns, _ := dns["nameserver"].([]any)
	if len(ns) != 2 || ns[0] != "192.168.1.1" {
		t.Errorf("nameserver = %v", dns["nameserver"])
	}
	policy, _ := dns["nameserver-policy"].(map[string]any)
	if policy["+.google.com"] != "8.8.8.8" {
		t.Errorf("existing policy lost: %v", policy)
	}
	ztPolicy, _ := policy["+.corp.internal"].([]any)
	if len(ztPolicy) != 1 || ztPolicy[0] != "tcp://10.147.0.1#ZT" {
		t.Errorf("zt policy = %v", policy["+.corp.internal"])
	}
	filter, _ := dns["fake-ip-filter"].([]any)
	if len(filter) != 1 || filter[0] != "+.corp.internal" {
		t.Errorf("fake-ip-filter = %v", dns["fake-ip-filter"])
	}
}

func TestComposeProfileAppendsMatchDirectAndCreatesDns(t *testing.T) {
	profile := `proxies:
  - name: P
    type: ss
    server: 1.1.1.1
    port: 443
rules:
  - DOMAIN-SUFFIX,a.com,P
`
	spec := mustSpec(t, injectSpec{
		ZtProxyName:       "ZT",
		ZtSocksPort:       12345,
		PrependRules:      []string{"IP-CIDR,10.147.0.0/16,ZT"},
		AppendMatchDirect: true,
		Dns: &dnsSpec{
			Enable:      boolPtr(true),
			Nameserver:  []string{"192.168.1.1", "223.5.5.5"},
			SetFakeIp:   true,
			FakeIpRange: "198.18.0.1/16",
		},
		Ipv6:          boolPtr(true),
		LogLevel:      "info",
		GeoAutoUpdate: true,
	})
	out, err := Compose(profile, spec)
	if err != nil {
		t.Fatalf("composeProfile: %v", err)
	}
	root, _ := decodeProfile(t, out)
	rules, _ := root["rules"].([]any)
	if len(rules) != 3 || rules[2] != "MATCH,DIRECT" {
		t.Errorf("rules = %v", rules)
	}
	dns, ok := root["dns"].(map[string]any)
	if !ok {
		t.Fatalf("dns not created: %v", out)
	}
	if dns["enable"] != true || dns["enhanced-mode"] != "fake-ip" || dns["fake-ip-range"] != "198.18.0.1/16" {
		t.Errorf("dns fields = %v", dns)
	}
	if root["ipv6"] != true {
		t.Errorf("ipv6 = %v, want true", root["ipv6"])
	}
	// 未指定 find-process-mode 时不应凭空写入
	if _, exists := root["find-process-mode"]; exists {
		t.Errorf("find-process-mode should be absent when not specified")
	}
	// log-level 写在根上（原配置里没有）
	if root["log-level"] != "info" {
		t.Errorf("log-level = %v", root["log-level"])
	}
}

func TestComposeProfileRejectsInvalidInput(t *testing.T) {
	badSpec := `{"ztProxyName":"ZT","ztSocksPort":70000}`
	if _, err := Compose(sampleProfile, badSpec); err == nil {
		t.Error("expected error for port 70000")
	}
	if _, err := Compose("   ", mustSpec(t, injectSpec{ZtProxyName: "ZT", ZtSocksPort: 1080})); err == nil {
		t.Error("expected error for empty profile")
	}
	if _, err := Compose("- a\n- b\n", mustSpec(t, injectSpec{ZtProxyName: "ZT", ZtSocksPort: 1080})); err == nil {
		t.Error("expected error for non-mapping root")
	}
	if _, err := Compose(sampleProfile, "{not json"); err == nil {
		t.Error("expected error for malformed spec json")
	}
}

func TestNormalizeLogLevel(t *testing.T) {
	cases := map[string]string{
		"debug":   "debug",
		"INFO":    "info",
		"warning": "warning",
		"off":     "silent",
		"silent":  "silent",
		"bogus":   "",
		"":        "",
	}
	for in, want := range cases {
		if got := normalizeLogLevel(in); got != want {
			t.Errorf("normalizeLogLevel(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestComposeProfileWithMihomoZeroTierOutbound(t *testing.T) {
	spec := mustSpec(t, injectSpec{
		ZtProxyName:       "ZT",
		ZtSocksUdp:        true,
		PrependRules:      []string{"IP-CIDR,10.147.0.0/16,ZT"},
		AppendMatchDirect: false,
		ZtMihomo: &ztMihomoSpec{
			Planet: "/data/planet.custom",
			Orbit:  []ztMihomoOrbit{{World: "deadbeefdeadbeef", Seed: "0123456789"}},
			Networks: []ztMihomoNetwork{
				{Network: "8056c2e21c000001", ProxyName: "ZT", StateDir: "/data/zt-mihomo/8056c2e21c000001"},
				{Network: "8056c2e21c000002", ProxyName: "ZT-2", StateDir: "/data/zt-mihomo/8056c2e21c000002"},
			},
		},
		GeoAutoUpdate: true,
		GeoInterval:   168,
	})
	out, err := Compose(sampleProfile, spec)
	if err != nil {
		t.Fatalf("Compose: %v", err)
	}
	root, _ := decodeProfile(t, out)
	proxies, ok := root["proxies"].([]any)
	if !ok || len(proxies) != 3 {
		t.Fatalf("proxies = %#v, want original ProxyA + 2 zerotier", root["proxies"])
	}
	var zt map[string]any
	for _, p := range proxies {
		if m, ok := p.(map[string]any); ok && (m["name"] == "ZT" || m["name"] == "ZT-2") {
			if m["type"] != "zerotier" {
				t.Errorf("proxy %v type = %v, want zerotier", m["name"], m["type"])
			}
			if m["type"] == "socks5" {
				t.Errorf("unexpected socks5 outbound in mihomo mode")
			}
			if m["name"] == "ZT" {
				zt = m
			}
		}
	}
	if zt == nil {
		t.Fatalf("ZT zerotier proxy not found in %#v", proxies)
	}
	if zt["network"] != "8056c2e21c000001" || zt["state-dir"] != "/data/zt-mihomo/8056c2e21c000001" {
		t.Errorf("zt proxy fields = %#v", zt)
	}
	if zt["planet"] != "/data/planet.custom" {
		t.Errorf("planet = %v", zt["planet"])
	}
	if zt["udp"] != true {
		t.Errorf("udp = %v", zt["udp"])
	}
	orbit, ok := zt["orbit"].([]any)
	if !ok || len(orbit) != 1 {
		t.Fatalf("orbit = %#v", zt["orbit"])
	}
	if _, hasPort := zt["port"]; hasPort {
		t.Errorf("zerotier proxy should not carry socks port")
	}
	rules, _ := root["rules"].([]any)
	if len(rules) == 0 || rules[0] != "IP-CIDR,10.147.0.0/16,ZT" {
		t.Errorf("rules[0] = %v", rules)
	}
}

func TestComposeProfileMihomoRequiresNetworks(t *testing.T) {
	spec := mustSpec(t, injectSpec{ZtProxyName: "ZT", ZtMihomo: &ztMihomoSpec{}})
	if _, err := Compose(sampleProfile, spec); err == nil {
		t.Error("expected error for ztMihomo without networks")
	}
}

func TestComposeProfileClashOnlyWhenNoZeroTier(t *testing.T) {
	spec := mustSpec(t, injectSpec{ZtProxyName: "ZT", ZtSocksPort: 0})
	out, err := Compose(sampleProfile, spec)
	if err != nil {
		t.Fatalf("clash-only compose failed: %v", err)
	}
	var root map[string]interface{}
	if err := yaml.Unmarshal([]byte(out), &root); err != nil {
		t.Fatalf("unmarshal output: %v", err)
	}
	proxies, _ := root["proxies"].([]interface{})
	for _, p := range proxies {
		if m, ok := p.(map[string]interface{}); ok {
			if m["type"] == "socks5" || m["type"] == "zerotier" {
				t.Errorf("unexpected ZT outbound in clash-only mode: %v", m)
			}
		}
	}
	rules, _ := root["rules"].([]interface{})
	if len(rules) == 0 {
		t.Errorf("rules missing in clash-only mode")
	}
	for _, r := range rules {
		if s, ok := r.(string); ok && strings.HasPrefix(s, "IP-CIDR") && strings.Contains(s, ",ZT") {
			t.Errorf("unexpected ZT-injected rule in clash-only mode: %s", s)
		}
	}
}

func boolPtr(v bool) *bool { return &v }
