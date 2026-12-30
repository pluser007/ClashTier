package io.clashtier.app.vpn

import io.clashtier.app.routing.RuleConflict

/** UI 展示用的单个 ZT 网络视图状态 */
data class ZtNetworkView(
    val networkId: Long,
    val hexId: String,
    val name: String,
    val statusText: String,
    val authorized: Boolean,
    val addresses: List<String>,
    val routes: List<String>,
)

/** VPN 会话状态（由 ClashTierVpnService 发布，UI 用 collectAsState 订阅） */
data class VpnStatus(
    val running: Boolean = false,
    val phase: String = "已停止",
    val nodeId: String = "",
    val online: Boolean = false,
    val ztSocksPort: Int = 0,
    val ztNetworks: List<ZtNetworkView> = emptyList(),
    val ztProxyName: String = "ZT",
    val injectedRules: List<String> = emptyList(),
    val conflicts: List<RuleConflict> = emptyList(),
    val warnings: List<String> = emptyList(),
    val error: String? = null,
)
