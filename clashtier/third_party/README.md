# third_party

构建脚本会自动把依赖放到这里（已加入 `.gitignore`）：

| 目录 | 来源 | 用途 |
| --- | --- | --- |
| `mihomo/` | `https://github.com/MetaCubeX/mihomo`（`Alpha` 分支） | Clash 内核（libclash.so），`core/build.sh` 自动克隆 |
| `libzt/` | `https://github.com/zerotier/libzt`（含 `ZeroTierOne`/`lwip` 子模块） | 用户态 ZeroTier（libzt.so），`scripts/build-libzt.sh` 自动克隆 |

也可以手动准备：

```bash
git clone --depth 1 -b Alpha https://github.com/MetaCubeX/mihomo.git third_party/mihomo
git clone --recursive https://github.com/zerotier/libzt.git third_party/libzt
```
