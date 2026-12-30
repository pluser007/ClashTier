#!/usr/bin/env bash
# 编译 mihomo 内核为 libclash.so（每个 ABI 一份），输出到 app/src/main/jniLibs/<abi>/libclash.so
#
# 用法:
#   ANDROID_NDK_HOME=/path/to/ndk ./build.sh            # 默认只编译 arm64-v8a
#   ABIS="armeabi-v7a x86" ANDROID_NDK_HOME=... ./build.sh   # 需要时再加其它 ABI
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CLASHTIER_ROOT="$(cd "$HERE/.." && pwd)"
MIHOMO_DIR="$CLASHTIER_ROOT/third_party/mihomo"
OUT_DIR="${OUT_DIR:-$CLASHTIER_ROOT/app/src/main/jniLibs}"
ABIS="${ABIS:-arm64-v8a}"
API_LEVEL="${API_LEVEL:-24}"
# 1.0.1：裁剪手机端用不到的内核特性以缩小 libclash.so 并降低常驻内存：
#   no_easytier / no_tailscale                 不打包这两种组网协议（ZT 由 App 自带的 libzt 提供）
#   no_naive                                   不打包 naive 出站
#   不启用 with_low_memory：TCP 转发缓冲保持 32K、UDP 16K（低内存标签会减半为 16K/8K，读写系统调用与拷贝次数翻倍）
# 实验（1.0.1-zt-mihomo）：去掉 no_zerotier，启用 mihomo 内置 zerotier 出站以便替代 libzt + SOCKS5 桥
TAGS="${TAGS:-with_gvisor,cmfa,no_easytier,no_tailscale,no_naive}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  echo "请设置 ANDROID_NDK_HOME 指向 Android NDK (r26+)" >&2
  exit 1
fi

# 1. 准备 mihomo 源码（Alpha 分支，与 CMFA 使用的内核一致）
if [[ ! -d "$MIHOMO_DIR/hub" ]]; then
  echo "[*] 拉取 mihomo (Alpha) ..."
  mkdir -p "$CLASHTIER_ROOT/third_party"
  git clone --depth 1 -b Alpha https://github.com/MetaCubeX/mihomo.git "$MIHOMO_DIR"
fi

# 2. 解析 Go 依赖（需要网络；会生成 go.sum）
cd "$HERE"
echo "[*] go mod tidy ..."
go mod tidy

toolchain() {
  local host_tag
  case "$(uname -s)-$(uname -m)" in
    Linux-x86_64)  host_tag="linux-x86_64" ;;
    Linux-aarch64) host_tag="linux-aarch64" ;;
    Darwin-arm64)  host_tag="darwin-arm64" ;;
    Darwin-x86_64) host_tag="darwin-x86_64" ;;
    *) echo "unsupported host: $(uname -s)-$(uname -m)" >&2; exit 1 ;;
  esac
  echo "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host_tag/bin"
}

BIN="$(toolchain)"

build_abi() {
  local abi="$1" goarch cc cxx extra_env=()
  case "$abi" in
    arm64-v8a)   goarch=arm64; cc="$BIN/aarch64-linux-android${API_LEVEL}-clang";   cxx="$BIN/aarch64-linux-android${API_LEVEL}-clang++" ;;
    armeabi-v7a) goarch=arm;   cc="$BIN/armv7a-linux-androideabi${API_LEVEL}-clang"; cxx="$BIN/armv7a-linux-androideabi${API_LEVEL}-clang++" ;;
    x86_64)      goarch=amd64; cc="$BIN/x86_64-linux-android${API_LEVEL}-clang";    cxx="$BIN/x86_64-linux-android${API_LEVEL}-clang++" ;;
    x86)         goarch=386;   cc="$BIN/i686-linux-android${API_LEVEL}-clang";      cxx="$BIN/i686-linux-android${API_LEVEL}-clang++"; extra_env=(GO386=sse2) ;;
    *) echo "unknown abi: $abi" >&2; exit 1 ;;
  esac
  mkdir -p "$OUT_DIR/$abi"
  # CGO_LDFLAGS 同时传两个链接选项（不能拆成两个 -extldflags：Go 只会保留最后一个）：
  #   -static-libstdc++            Go 的 C++ 源（jni_bridge.cpp）否则会 NEEDED libc++_shared.so，
  #                                而 APK 不带这个库，真机上 System.loadLibrary("clash") 直接失败；
  #   -Wl,-z,max-page-size=16384   Android 15+ 的 16KB 页设备要求 ELF LOAD 段 16KB 对齐。
  echo "[*] building libclash.so for $abi ..."
  env CGO_ENABLED=1 GOOS=android GOARCH="$goarch" CC="$cc" CXX="$cxx" \
    CGO_LDFLAGS="-Wl,-z,max-page-size=16384 -static-libstdc++" "${extra_env[@]}" \
    go build -buildmode=c-shared -tags "$TAGS" -trimpath \
      -ldflags "-s -w -checklinkname=0" \
      -o "$OUT_DIR/$abi/libclash.so" .
  rm -f "$OUT_DIR/$abi/libclash.h"
}

for abi in $ABIS; do
  build_abi "$abi"
done

echo "[+] 完成: $OUT_DIR"
