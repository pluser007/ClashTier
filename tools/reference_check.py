#!/usr/bin/env python3
"""
ClashTier 路由优先级引擎的参考实现 + 测试向量。

用途：
  * 在没有任何 Android/JVM 工具链的环境下验证 CIDR 运算、冲突判定、CIDR 差集拆分、
    以及注入 mihomo 的规则序列是否符合预期；
  * Android 侧 Kotlin 实现（routing/Cidr.kt、routing/PriorityResolver.kt）的单元测试
    与本文件 TEST_VECTORS 中的期望值逐字一致，方便交叉核对。

运行： python3 tools/reference_check.py
"""
from __future__ import annotations

import ipaddress
import sys
from dataclasses import dataclass, field
from typing import List, Optional, Sequence, Tuple


# --------------------------------------------------------------------------- #
# CIDR（与 Kotlin 的 io.clashtier.app.routing.Cidr 一一对应）
# --------------------------------------------------------------------------- #
@dataclass(frozen=True)
class Cidr:
    family: int       # 4 or 6
    network: int      # 主机位已清零
    prefix: int

    @property
    def bits(self) -> int:
        return 32 if self.family == 4 else 128

    @property
    def text(self) -> str:
        packed = self.network.to_bytes(self.bits // 8, "big")
        return f"{ipaddress.ip_address(packed)}/{self.prefix}"

    @staticmethod
    def parse(text: str) -> "Cidr":
        s = text.strip()
        if "/" in s:
            addr, p = s.split("/", 1)
            prefix = int(p)
        else:
            addr, prefix = s, None
        ip = ipaddress.ip_address(addr)
        family = 4 if ip.version == 4 else 6
        bits = 32 if family == 4 else 128
        if prefix is None:
            prefix = bits
        if prefix < 0 or prefix > bits:
            raise ValueError(f"bad prefix: {text}")
        net = int(ip) & (((1 << bits) - 1) ^ ((1 << (bits - prefix)) - 1))
        return Cidr(family, net, prefix)

    def contains(self, other: "Cidr") -> bool:
        return (
            self.family == other.family
            and other.prefix >= self.prefix
            and (other.network & self._mask()) == self.network
        )

    def overlaps(self, other: "Cidr") -> bool:
        return self.family == other.family and (self.contains(other) or other.contains(self))

    def intersect(self, other: "Cidr") -> Optional["Cidr"]:
        if not self.overlaps(other):
            return None
        return other if other.prefix >= self.prefix else self

    def _mask(self) -> int:
        return (((1 << self.bits) - 1) ^ ((1 << (self.bits - self.prefix)) - 1))

    def subtract(self, ex: "Cidr") -> List["Cidr"]:
        """self - ex，返回互不相交的 CIDR 列表（按前缀从窄到宽）。"""
        if self.family != ex.family or not self.overlaps(ex):
            return [self]
        if ex.contains(self):
            return []
        out: List[Cidr] = []
        node = self
        while node.prefix < ex.prefix:
            bit = node.bits - 1 - node.prefix
            ex_bit = (ex.network >> bit) & 1
            flip = 1 << bit
            other = node.network | (0 if ex_bit else flip)   # 不含 ex 的那一半
            out.append(Cidr(self.family, other, node.prefix + 1))
            node = Cidr(self.family, node.network | (flip if ex_bit else 0), node.prefix + 1)
        return out


def collapse(cidrs: Sequence[Cidr]) -> List[Cidr]:
    """去重并去掉被更宽前缀覆盖的项，输出顺序稳定：v4 先于 v6，前缀短者先。"""
    out: List[Cidr] = []
    for c in sorted(cidrs, key=lambda x: (x.family, x.prefix, x.network)):
        if any(k.contains(c) for k in out):
            continue
        out.append(c)
    return out


# --------------------------------------------------------------------------- #
# 数据模型
# --------------------------------------------------------------------------- #
PREFER_ZT = "ZERO_TIER"
PREFER_CLASH = "CLASH"


@dataclass
class ClashIpRule:
    cidr: Cidr
    target: str
    raw: str


@dataclass
class PolicyRule:
    kind: str            # "CIDR" | "DOMAIN" | "DOMAIN_SUFFIX"
    value: str
    target: str          # "ZERO_TIER" | "CLASH"
    clash_target: Optional[str] = None
    enabled: bool = True


def normalize_domain(v: str) -> str:
    v = v.strip().lower().rstrip(".")
    for p in ("+.", "*.", "."):
        if v.startswith(p):
            v = v[len(p):]
    return v


def scan_clash_rules(rules: Sequence[str]) -> List[ClashIpRule]:
    out: List[ClashIpRule] = []
    for raw in rules:
        parts = [p.strip() for p in raw.split(",")]
        if len(parts) < 3:
            continue
        typ = parts[0].upper()
        if typ not in ("IP-CIDR", "IP-CIDR6"):
            continue
        try:
            out.append(ClashIpRule(Cidr.parse(parts[1]), parts[2], raw))
        except ValueError:
            continue
    return out


# --------------------------------------------------------------------------- #
# 解析：ZT 网段 × Clash 规则 × 用户策略 → 注入规则
# --------------------------------------------------------------------------- #
@dataclass
class Resolved:
    zt_auto: List[Cidr]
    conflicts: List[Tuple[Cidr, ClashIpRule, str]]   # (重叠区, clash 规则, 生效方)
    rules: List[str]
    warnings: List[str] = field(default_factory=list)


def _policy_cidr(p: PolicyRule) -> Optional[Cidr]:
    try:
        return Cidr.parse(p.value)
    except ValueError:
        return None


def resolve(
    zt_cidrs: Sequence[Cidr],
    clash_rules: Sequence[ClashIpRule],
    policies: Sequence[PolicyRule],
    default_priority: str,
    zt_proxy: str = "ZT",
) -> Resolved:
    warnings: List[str] = []
    zt = collapse([c for c in zt_cidrs if c.prefix > 0])
    for c in zt_cidrs:
        if c.prefix == 0:
            warnings.append(f"忽略默认路由 {c.text}（不能把全部流量送进 ZeroTier）")

    pols = [p for p in policies if p.enabled]

    manual_zt: List[Cidr] = []
    manual_clash: List[Cidr] = []
    for p in pols:
        if p.kind != "CIDR":
            continue
        c = _policy_cidr(p)
        if c is None:
            warnings.append(f"无效 CIDR 策略: {p.value}")
        elif p.target == PREFER_ZT:
            manual_zt.append(c)
        else:
            manual_clash.append(c)

    # ---- 自动冲突判定 ----
    conflicts: List[Tuple[Cidr, ClashIpRule, str]] = []
    clash_win: List[Cidr] = []
    for z in zt:
        for cr in clash_rules:
            if not z.overlaps(cr.cidr):
                continue
            inter = z.intersect(cr.cidr)
            assert inter is not None
            winner = default_priority
            for p in pols:
                if p.kind != "CIDR":
                    continue
                pc = _policy_cidr(p)
                if pc is not None and pc.overlaps(inter):
                    winner = p.target
                    break
            conflicts.append((inter, cr, winner))
            if winner == PREFER_CLASH:
                clash_win.append(cr.cidr)

    # ---- ZT 自动网段 = ZT 网段 − (Clash 胜出网段 ∪ 手动 CLASH 网段 ∪ 手动 ZT 网段) ----
    subtract_set = collapse(clash_win + manual_clash + manual_zt)
    zt_auto: List[Cidr] = []
    for z in zt:
        pieces = [z]
        for s in subtract_set:
            nxt: List[Cidr] = []
            for pc in pieces:
                nxt.extend(pc.subtract(s))
            pieces = nxt
        zt_auto.extend(pieces)
    zt_auto = collapse(zt_auto)

    # ---- 生成注入规则 ----
    rules: List[str] = []

    def cidr_kind(c: Cidr) -> str:
        return "IP-CIDR" if c.family == 4 else "IP-CIDR6"

    for p in pols:
        if p.kind == "CIDR":
            c = _policy_cidr(p)
            if c is None:
                continue
            if p.target == PREFER_ZT:
                rules.append(f"{cidr_kind(c)},{c.text},{zt_proxy}")
            elif p.clash_target:
                rules.append(f"{cidr_kind(c)},{c.text},{p.clash_target}")
            # target=CLASH 且无 clashTarget：只做“从 ZT 网段里剔除”，交给用户原规则处理
        else:
            dom = normalize_domain(p.value)
            if not dom:
                continue
            typ = "DOMAIN-SUFFIX" if p.kind == "DOMAIN_SUFFIX" else "DOMAIN"
            if p.target == PREFER_ZT:
                rules.append(f"{typ},{dom},{zt_proxy}")
            elif p.clash_target:
                rules.append(f"{typ},{dom},{p.clash_target}")
            else:
                warnings.append(f"策略 {typ},{dom} 选择走 Clash 但未指定 clashTarget，无法生成规则")

    zt_auto_sorted = sorted(zt_auto, key=lambda c: (c.family, c.prefix, c.network))
    for c in zt_auto_sorted:
        rules.append(f"{cidr_kind(c)},{c.text},{zt_proxy}")

    return Resolved(zt_auto=zt_auto_sorted, conflicts=conflicts, rules=rules, warnings=warnings)


# --------------------------------------------------------------------------- #
# 测试向量（Kotlin 单测使用同一组期望值）
# --------------------------------------------------------------------------- #
def _c(*xs: str) -> List[Cidr]:
    return [Cidr.parse(x) for x in xs]


def test_vectors() -> List[Tuple[str, bool, str]]:
    results: List[Tuple[str, bool, str]] = []

    def check(name: str, got, want) -> None:
        ok = got == want
        results.append((name, ok, f"got={got!r}\n      want={want!r}" if not ok else ""))

    # --- Cidr 基础 ---
    check("parse+text v4", Cidr.parse("10.147.3.9/16").text, "10.147.0.0/16")
    check("contains", Cidr.parse("10.147.0.0/16").contains(Cidr.parse("10.147.1.0/24")), True)
    check("overlaps false", Cidr.parse("10.147.0.0/16").overlaps(Cidr.parse("10.148.0.0/16")), False)
    check(
        "subtract /16 - /24",
        [c.text for c in Cidr.parse("10.147.0.0/16").subtract(Cidr.parse("10.147.1.0/24"))],
        [
            "10.147.128.0/17", "10.147.64.0/18", "10.147.32.0/19", "10.147.16.0/20",
            "10.147.8.0/21", "10.147.4.0/22", "10.147.2.0/23", "10.147.0.0/24",
        ],
    )
    check("subtract self", Cidr.parse("10.0.0.0/8").subtract(Cidr.parse("10.0.0.0/8")), [])
    check("subtract disjoint", [c.text for c in Cidr.parse("10.0.0.0/8").subtract(Cidr.parse("11.0.0.0/8"))], ["10.0.0.0/8"])
    check("v6 parse", Cidr.parse("fd00:dead:beef::1/48").text, "fd00:dead:beef::/48")
    check("v6 overlap", Cidr.parse("fd00::/8").overlaps(Cidr.parse("fd00:dead::/32")), True)
    check("v6 subtract", [c.text for c in Cidr.parse("fd00::/16").subtract(Cidr.parse("fd00:1::/32"))],
          ["fd00:8000::/17", "fd00:4000::/18", "fd00:2000::/19", "fd00:1000::/20",
           "fd00:800::/21", "fd00:400::/22", "fd00:200::/23", "fd00:100::/24",
           "fd00:80::/25", "fd00:40::/26", "fd00:20::/27", "fd00:10::/28",
           "fd00:8::/29", "fd00:4::/30", "fd00:2::/31", "fd00::/32"])

    # --- V1: 默认优先 ZT，冲突区归 ZT ---
    r = resolve(
        zt_cidrs=_c("10.147.0.0/16", "172.22.0.0/16", "10.147.5.0/24"),
        clash_rules=scan_clash_rules(["IP-CIDR,10.147.1.0/24,ProxyA,no-resolve", "DOMAIN-SUFFIX,google.com,ProxyA"]),
        policies=[],
        default_priority=PREFER_ZT,
    )
    check("V1 zt_auto", [c.text for c in r.zt_auto], ["10.147.0.0/16", "172.22.0.0/16"])
    check("V1 rules", r.rules, ["IP-CIDR,10.147.0.0/16,ZT", "IP-CIDR,172.22.0.0/16,ZT"])
    check("V1 conflicts", [(c.text, cr.target, w) for c, cr, w in r.conflicts], [("10.147.1.0/24", "ProxyA", PREFER_ZT)])

    # --- V2: 默认优先 Clash，重叠区从 ZT 网段中拆掉 ---
    r = resolve(
        zt_cidrs=_c("10.147.0.0/16", "172.22.0.0/16"),
        clash_rules=scan_clash_rules(["IP-CIDR,10.147.1.0/24,ProxyA,no-resolve"]),
        policies=[],
        default_priority=PREFER_CLASH,
    )
    check("V2 conflicts", [(c.text, w) for c, _, w in r.conflicts], [("10.147.1.0/24", PREFER_CLASH)])
    check(
        "V2 rules",
        r.rules,
        [
            "IP-CIDR,172.22.0.0/16,ZT", "IP-CIDR,10.147.128.0/17,ZT",
            "IP-CIDR,10.147.64.0/18,ZT", "IP-CIDR,10.147.32.0/19,ZT",
            "IP-CIDR,10.147.16.0/20,ZT", "IP-CIDR,10.147.8.0/21,ZT",
            "IP-CIDR,10.147.4.0/22,ZT", "IP-CIDR,10.147.2.0/23,ZT",
            "IP-CIDR,10.147.0.0/24,ZT",
        ],
    )

    # --- V3: 手动规则压过默认；CLASH 方向无 clashTarget 时只做剔除 ---
    r = resolve(
        zt_cidrs=_c("10.147.0.0/16", "10.200.0.0/16"),
        clash_rules=scan_clash_rules(["IP-CIDR,10.200.1.0/24,ProxyX"]),
        policies=[
            PolicyRule("CIDR", "10.147.0.0/16", PREFER_CLASH),          # 手动：整段走 clash 原规则
            PolicyRule("CIDR", "192.168.50.0/24", PREFER_ZT, clash_target=None),   # 手动：额外强制 ZT
        ],
        default_priority=PREFER_ZT,
    )
    check("V3 conflicts", [(c.text, w) for c, _, w in r.conflicts], [("10.200.1.0/24", PREFER_ZT)])
    check(
        "V3 rules",
        r.rules,
        [
            "IP-CIDR,192.168.50.0/24,ZT",
            "IP-CIDR,10.200.0.0/16,ZT",   # 10.200.0.0/16 只与手动 CLASH 的 10.147.0.0/16 无关，且默认 ZT 胜出
        ],
    )
    check("V3 warnings", r.warnings, [])

    # --- V4: 手动规则与默认冲突时的胜者 + 域名策略 + clashTarget ---
    r = resolve(
        zt_cidrs=_c("10.147.0.0/16"),
        clash_rules=scan_clash_rules(["IP-CIDR,10.147.0.0/16,ProxyA"]),
        policies=[
            PolicyRule("DOMAIN_SUFFIX", "+.corp.internal", PREFER_ZT),
            PolicyRule("DOMAIN", "git.corp.internal", PREFER_CLASH, clash_target="ProxyB"),
            PolicyRule("CIDR", "10.147.2.0/24", PREFER_CLASH, clash_target="ProxyB"),
        ],
        default_priority=PREFER_CLASH,
    )
    # 默认 clash：整段 ZT 网段先被 clash 规则摘掉；再叠加手动 policy（CIDR 与 clash 规则同为 10.147.0.0/16）
    check("V4 winner", [w for _, _, w in r.conflicts], [PREFER_CLASH])
    check(
        "V4 rules",
        r.rules,
        [
            "DOMAIN-SUFFIX,corp.internal,ZT",
            "DOMAIN,git.corp.internal,ProxyB",
            "IP-CIDR,10.147.2.0/24,ProxyB",
        ],
    )
    check("V4 zt_auto empty", r.zt_auto, [])

    # --- V5: 手动 ZT 策略压过默认 Clash ---
    r = resolve(
        zt_cidrs=_c("10.147.0.0/16"),
        clash_rules=scan_clash_rules(["IP-CIDR,10.147.0.0/16,ProxyA"]),
        policies=[PolicyRule("CIDR", "10.147.0.0/16", PREFER_ZT)],
        default_priority=PREFER_CLASH,
    )
    check("V5 winner", [w for _, _, w in r.conflicts], [PREFER_ZT])
    check("V5 rules", r.rules, ["IP-CIDR,10.147.0.0/16,ZT"])

    # --- V6: 默认路由被忽略 ---
    r = resolve(zt_cidrs=_c("0.0.0.0/0", "10.9.0.0/16"), clash_rules=[], policies=[], default_priority=PREFER_ZT)
    check("V6 rules", r.rules, ["IP-CIDR,10.9.0.0/16,ZT"])
    check("V6 warning count", len(r.warnings), 1)

    # --- V7: IPv6 ---
    r = resolve(
        zt_cidrs=_c("fd00:1::/32", "fd00:2::/32"),
        clash_rules=scan_clash_rules(["IP-CIDR6,fd00:1:2::/48,ProxyV6"]),
        policies=[],
        default_priority=PREFER_CLASH,
    )
    check(
        "V7 rules",
        r.rules,
        [
            "IP-CIDR6,fd00:2::/32,ZT",
            "IP-CIDR6,fd00:1:8000::/33,ZT", "IP-CIDR6,fd00:1:4000::/34,ZT",
            "IP-CIDR6,fd00:1:2000::/35,ZT", "IP-CIDR6,fd00:1:1000::/36,ZT",
            "IP-CIDR6,fd00:1:800::/37,ZT", "IP-CIDR6,fd00:1:400::/38,ZT",
            "IP-CIDR6,fd00:1:200::/39,ZT", "IP-CIDR6,fd00:1:100::/40,ZT",
            "IP-CIDR6,fd00:1:80::/41,ZT", "IP-CIDR6,fd00:1:40::/42,ZT",
            "IP-CIDR6,fd00:1:20::/43,ZT", "IP-CIDR6,fd00:1:10::/44,ZT",
            "IP-CIDR6,fd00:1:8::/45,ZT", "IP-CIDR6,fd00:1:4::/46,ZT",
            "IP-CIDR6,fd00:1::/47,ZT", "IP-CIDR6,fd00:1:3::/48,ZT",
        ],
    )

    # --- V8: 包含关系不同的前缀：策略覆盖时按“最先命中的手动规则” ---
    r = resolve(
        zt_cidrs=_c("10.0.0.0/8"),
        clash_rules=scan_clash_rules(["IP-CIDR,10.1.0.0/16,ProxyA"]),
        policies=[
            PolicyRule("CIDR", "10.1.0.0/16", PREFER_ZT),   # 该 /16 内强制回 ZT
        ],
        default_priority=PREFER_CLASH,
    )
    # clash 胜出 → 10.0.0.0/8 减去 10.1.0.0/16；手动 ZT 规则单独注入在最前
    check("V8 winner", [w for _, _, w in r.conflicts], [PREFER_ZT])
    check("V8 first rule", r.rules[0], "IP-CIDR,10.1.0.0/16,ZT")
    check("V8 no duplicate /16", any(x == "IP-CIDR,10.1.0.0/16,ZT" for x in r.rules[1:]), False)
    check("V8 count", len(r.rules), 1 + 8)

    return results


def main() -> int:
    failed = 0
    for name, ok, detail in test_vectors():
        print(f"[{'PASS' if ok else 'FAIL'}] {name}")
        if not ok:
            failed += 1
            print("      " + detail)
    print(f"\n{len(test_vectors()) - failed}/{len(test_vectors())} passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
