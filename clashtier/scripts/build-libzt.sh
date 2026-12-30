#!/usr/bin/env bash
# 交叉编译 libzt（用户态 ZeroTier，C API），输出 libzt.so 到 app/src/main/jniLibs/<abi>/
#
# 前置：
#   - ANDROID_NDK_HOME 指向 Android NDK (r26+)
#   - 能访问 GitHub（首次会 clone libzt 及其子模块）
# 用法：
#   ANDROID_NDK_HOME=... ./scripts/build-libzt.sh            # 默认只编 arm64-v8a
#   ABIS="armeabi-v7a x86" ANDROID_NDK_HOME=... ./scripts/build-libzt.sh   # 需要时再加其它 ABI
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CLASHTIER_ROOT="$(cd "$HERE/.." && pwd)"
LIBZT_DIR="$CLASHTIER_ROOT/third_party/libzt"
JNI_LIBS_DIR="$CLASHTIER_ROOT/app/src/main/jniLibs"
ABIS="${ABIS:-arm64-v8a}"
API_LEVEL="${API_LEVEL:-24}"
BUILD_ROOT="${BUILD_ROOT:-$CLASHTIER_ROOT/third_party/.build-libzt}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  echo "请设置 ANDROID_NDK_HOME 指向 Android NDK (r26+)" >&2
  exit 1
fi

# 1. 获取 libzt 及其子模块（ext/ZeroTierOne、ext/lwip、ext/lwip-contrib 为必需）
if [[ ! -f "$LIBZT_DIR/CMakeLists.txt" ]]; then
  echo "[*] 克隆 libzt ..."
  mkdir -p "$CLASHTIER_ROOT/third_party"
  git clone --recursive https://github.com/zerotier/libzt.git "$LIBZT_DIR"
elif [[ -z "$(ls -A "$LIBZT_DIR/ext/ZeroTierOne" 2>/dev/null)" ]]; then
  echo "[*] 初始化 libzt 子模块 ..."
  git -C "$LIBZT_DIR" submodule update --init --recursive
fi

# 2. 让 Android 构建尊重 ZTS_NDK_ONLY（跳过 libzt 自带的 Java 包装，我们用自己的 JNI 层）
python3 - "$LIBZT_DIR/CMakeLists.txt" <<'PY'
import sys
p = sys.argv[1]
s = open(p, encoding="utf-8").read()
# 只改 "Android AAR" 那个分支（文件里还有一处同样的两行在 if(ZTS_ENABLE_JAVA) 下，
# 不能直接 replace 第一次匹配）。用整段作为锚点，避免误伤。
linux = 'if(${CMAKE_SYSTEM_NAME} MATCHES "Android")\n'
start = s.find(linux)
if start < 0:
    print("[!] 未找到 libzt 的 Android 分支，跳过补丁")
else:
    end = s.find("endif()", start)
    block = s[start:end]
    old = ('    set(LANG_WRAPPER_FILE ${LIBZT_SRC_DIR}/bindings/java/*.cxx)\n'
           '    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -DZTS_ENABLE_JAVA=1")\n')
    new = ('    if(NOT ZTS_NDK_ONLY)\n'
           '        set(LANG_WRAPPER_FILE ${LIBZT_SRC_DIR}/bindings/java/*.cxx)\n'
           '        set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -DZTS_ENABLE_JAVA=1")\n'
           '    endif()\n')
    if "if(NOT ZTS_NDK_ONLY)" in block:
        print("[=] libzt CMakeLists 的 Android 分支已打过 ZTS_NDK_ONLY 补丁")
    elif old in block:
        s = s[:start] + block.replace(old, new, 1) + s[end:]
        open(p, "w", encoding="utf-8").write(s)
        print("[+] 已为 libzt CMakeLists 的 Android 分支打上 ZTS_NDK_ONLY 补丁")
    else:
        print("[!] Android 分支内容与预期不一致，跳过补丁（若构建报 JNI 错误请手动检查）")
PY

for abi in $ABIS; do
  echo "[*] 构建 libzt.so for $abi ..."
  build_dir="$BUILD_ROOT/$abi"
  rm -rf "$build_dir"
  cmake -S "$LIBZT_DIR" -B "$build_dir" \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" \
    -DANDROID_PLATFORM="android-$API_LEVEL" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DZTS_NDK_ONLY=ON \
    -DZTS_DISABLE_CENTRAL_API=ON \
    -DZTS_ENABLE_STATS=OFF \
    -DBUILD_HOST_SELFTEST=OFF \
    -DBUILD_HOST_EXAMPLES=OFF
  cmake --build "$build_dir" --target zt-shared -j"$(nproc 2>/dev/null || echo 4)"

  so="$(find "$build_dir" -name 'libzt.so' | head -n 1)"
  if [[ -z "$so" ]]; then
    echo "未找到 libzt.so" >&2
    exit 1
  fi
  mkdir -p "$JNI_LIBS_DIR/$abi"
  cp "$so" "$JNI_LIBS_DIR/$abi/libzt.so"
done

echo "[+] 完成: $JNI_LIBS_DIR"
