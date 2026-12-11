#!/usr/bin/env bash
#
# 交叉编译 pymumu/smartdns（内核 + Dashboard 插件 + 前端）到 Android，
# 打包成 App 可直接安装的 runtime-<abi>.zip
#
#   用法: ANDROID_NDK_ROOT=... WEBUI_DIR=... scripts/build-runtime.sh <abi> [tag|latest] [outdir]
#
# 关键点（对上上游真实构建方式，不 fork 不打补丁）：
#   * 内核用上游 Makefile，只通过 CC/AR + EXTRA_CFLAGS/EXTRA_LDFLAGS 注入 NDK 工具链和 OpenSSL；
#   * Dashboard 后端 plugin/smartdns-ui 是 Rust cdylib，用 CARGO_BUILD_TARGET 交叉编译；
#   * Dashboard 前端是 Next.js（output: export），CI 里先 npm build 出 out/，通过 WEBUI_DIR 传进来；
#   * 产物放在 zip 根部（bin/ lib/ www/ conf/ VERSION），与 App 的 RuntimeInstaller 约定一致。
#
set -euo pipefail

ABI="${1:?usage: build-runtime.sh <arm64-v8a|x86_64|x86> [tag|latest] [outdir]}"
TAG_INPUT="${2:-latest}"
OUT_DIR="${3:-dist}"

: "${ANDROID_NDK_ROOT:?请设置 ANDROID_NDK_ROOT（NDK r26+）}"

API="${ANDROID_API:-28}"
OPENSSL_VERSION="${OPENSSL_VERSION:-3.3.2}"
JOBS="${JOBS:-$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)}"
WEBUI_DIR="${WEBUI_DIR:-}"

case "$ABI" in
  arm64-v8a)   CLANG_TRIPLE=aarch64-linux-android ; RUST_TARGET=aarch64-linux-android  ; SSL_TARGET=android-arm64  ;;
  armeabi-v7a) CLANG_TRIPLE=armv7a-linux-androideabi ; RUST_TARGET=armv7-linux-androideabi ; SSL_TARGET=android-arm ;;
  x86_64)      CLANG_TRIPLE=x86_64-linux-android ; RUST_TARGET=x86_64-linux-android   ; SSL_TARGET=android-x86_64 ;;
  x86)         CLANG_TRIPLE=i686-linux-android   ; RUST_TARGET=i686-linux-android   ; SSL_TARGET=android-x86 ;;
  *) echo "不支持的 ABI: $ABI" >&2; exit 2 ;;
esac

TC="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$TC" ] || TC="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/darwin-x86_64"
[ -d "$TC" ] || { echo "找不到 NDK 工具链: $ANDROID_NDK_ROOT" >&2; exit 2; }

CC="$TC/bin/${CLANG_TRIPLE}${API}-clang"
AR="$TC/bin/llvm-ar"
RANLIB="$TC/bin/llvm-ranlib"
[ -x "$CC" ] || { echo "找不到编译器: $CC" >&2; exit 2; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# ---------------- 上游 tag ----------------
if [ "$TAG_INPUT" = "latest" ]; then
  TAG="$(curl -fsSL https://api.github.com/repos/pymumu/smartdns/releases/latest \
        | grep -m1 '"tag_name"' | cut -d'"' -f4)"
else
  TAG="$TAG_INPUT"
fi
[ -n "$TAG" ] || { echo "无法确定上游 tag" >&2; exit 3; }
echo ">> smartdns=$TAG  abi=$ABI  api=$API  rust=$RUST_TARGET"

# ---------------- OpenSSL ----------------
echo ">> 编译 OpenSSL $OPENSSL_VERSION ($SSL_TARGET)"
SSL_URL1="https://www.openssl.org/source/openssl-${OPENSSL_VERSION}.tar.gz"
SSL_URL2="https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz"
curl -fsSL "$SSL_URL1" -o "$WORK/openssl.tgz" 2>/dev/null || curl -fsSL "$SSL_URL2" -o "$WORK/openssl.tgz"

mkdir -p "$WORK/ssl-src"
tar -xzf "$WORK/openssl.tgz" -C "$WORK/ssl-src" --strip-components=1

(
  cd "$WORK/ssl-src"
  # OpenSSL 的 android target 用 `which(clang)` 判断 NDK，必须让 NDK 的 clang 排在 PATH 最前，
  # 否则它会退回去找早已不存在的 <triple>-gcc
  export PATH="$TC/bin:$PATH"
  ./Configure "$SSL_TARGET" -D__ANDROID_API__="$API" \
      CC="$CC" AR="$AR" RANLIB="$RANLIB" \
      --prefix="$WORK/ssl" --openssldir="$WORK/ssl" \
      no-tests no-apps no-docs no-legacy shared >/dev/null
  make -j"$JOBS" build_libs >/dev/null
  make install_sw >/dev/null
)

# ---------------- smartdns 源码 ----------------
echo ">> 拉取 smartdns 源码"
git clone --depth 1 --branch "$TAG" https://github.com/pymumu/smartdns.git "$WORK/smartdns" 2>/dev/null \
  || git clone --depth 1 https://github.com/pymumu/smartdns.git "$WORK/smartdns"
SRC="$WORK/smartdns"

# 上游把 WebUI 的 Terminal（pty 双向转发）写成了 Linux 专用：
# 函数体带 #[cfg(target_os = "linux")]，但路由处无条件调用，Android 上会直接编不过。
# 这里只在编译期把「路由调用」关掉，Terminal 页面在手机上本来也没有意义。
if grep -q 'serve_term(websocket)' "$SRC/plugin/smartdns-ui/src/http_server_api.rs" 2>/dev/null; then
  before="$(cksum "$SRC/plugin/smartdns-ui/src/http_server_api.rs")"
  perl -0pi -e 's/(\n(\s*))if let Err\(e\) = http_server_stream::serve_term\(websocket\)\.await \{/$1#[cfg(not(target_os = "android"))]$1if let Err(e) = http_server_stream::serve_term(websocket).await {/' \
    "$SRC/plugin/smartdns-ui/src/http_server_api.rs"
  after="$(cksum "$SRC/plugin/smartdns-ui/src/http_server_api.rs")"
  if [ "$before" = "$after" ]; then
    echo "!! Terminal 路由补丁未生效（上游结构可能已变），插件大概率编不过" >&2
  else
    echo ">> 已在编译期关闭 Android 上的 WebUI Terminal 路由"
  fi
fi

# 安卓 app 的 seccomp 白名单里没有 setuid/setgid/capset，被调用时内核直接 SIGSYS 杀掉进程。
# smartdns 启动流程里无条件调用 drop_root_privilege()，在手机上必挂（日志：
# Fatal signal 31 (SIGSYS), SYS_SECCOMP, syscall 106 = setgid）。
# 我们以普通 uid 运行，本来就没有 root 可降，编译期把这一次调用去掉。
if grep -q '^[[:space:]]*drop_root_privilege();' "$SRC/src/smartdns.c" 2>/dev/null; then
  before="$(cksum "$SRC/src/smartdns.c")"
  perl -0pi -e 's/^([ \t]*)drop_root_privilege\(\);/$1#ifndef __ANDROID__\n$1drop_root_privilege();\n$1#endif/m' \
    "$SRC/src/smartdns.c"
  after="$(cksum "$SRC/src/smartdns.c")"
  if [ "$before" = "$after" ]; then
    echo "!! drop_root_privilege 补丁未生效（上游结构可能已变），Android 上会被 SIGSYS 杀掉" >&2
  else
    echo ">> 已在编译期跳过 Android 上的 drop_root_privilege（setuid/setgid 被 seccomp 禁止）"
  fi
fi

# ---------------- 内核 ----------------
echo ">> 编译内核 src/smartdns"
COMPAT="$(cd "$(dirname "$0")" && pwd)/android-compat.h"
# bionic 没有独立的 libpthread，pthread 符号在 libc 里；用链接脚本补一个空壳给 -lpthread
mkdir -p "$WORK/stub"
printf 'INPUT(-lc)\n' > "$WORK/stub/libpthread.so"
make -C "$SRC/src" -j"$JOBS" \
  CC="$CC" AR="$AR" RANLIB="$RANLIB" \
  NO_GIT_VER=1 \
  EXTRA_CFLAGS="-I$WORK/ssl/include -O2 -include $COMPAT" \
  EXTRA_LDFLAGS="-L$WORK/ssl/lib -L$WORK/stub"
[ -f "$SRC/src/smartdns" ] || { echo "内核编译失败：缺少 src/smartdns" >&2; exit 4; }
"$TC/bin/llvm-strip" "$SRC/src/smartdns" || true

# ---------------- Dashboard 后端（Rust 插件） ----------------
echo ">> 编译 Dashboard 插件 plugin/smartdns-ui"
if [ -d "$SRC/plugin/smartdns-ui" ]; then
  # 包一层 CC：NDK 的 clang 用 --print-sysroot 拿不到 sysroot，
  # 而插件的 build.rs 正好靠它给 bindgen 传 --sysroot，所以这里补上
  CCWRAP="$WORK/cc-android.sh"
  cat > "$CCWRAP" <<EOF
#!/bin/sh
if [ "\$1" = "--print-sysroot" ]; then echo "$TC/sysroot"; exit 0; fi
exec "$CC" "\$@"
EOF
  chmod +x "$CCWRAP"

  (
    cd "$SRC/plugin/smartdns-ui"
    export CC="$CCWRAP" AR="$AR" RANLIB="$RANLIB"
    export CARGO_TARGET_DIR="$PWD/target"
    export BINDGEN_EXTRA_CLANG_ARGS="--sysroot=$TC/sysroot --target=${CLANG_TRIPLE}${API}"
    export RUSTFLAGS="-C linker=$CCWRAP -C link-arg=-Wl,--allow-shlib-undefined"
    export PATH="$PATH:$HOME/.cargo/bin"
    cargo build --release --target "$RUST_TARGET" --features build-release
    cp "target/$RUST_TARGET/release/libsmartdns_ui.so" "target/smartdns_ui.so"
  ) || { echo "!! Dashboard 插件编译失败" >&2; exit 5; }
else
  echo "!! 上游源码里没有 plugin/smartdns-ui，跳过 Dashboard" >&2
fi

# ---------------- 收集产物 ----------------
STAGE="$WORK/stage"
mkdir -p "$STAGE"/bin "$STAGE"/lib "$STAGE"/www "$STAGE"/conf

install -m 0755 "$SRC/src/smartdns" "$STAGE/bin/smartdns"

# OpenSSL 动态库：保留真实文件名（libssl.so.3 之类），解引用软链接
for f in "$WORK"/ssl/lib/lib*.so*; do
  [ -e "$f" ] || continue
  cp -L "$f" "$STAGE/lib/$(basename "$f")"
done

# Dashboard 插件
UI_SO="$(find "$SRC/plugin/smartdns-ui" -maxdepth 4 -type f -name 'smartdns_ui.so' 2>/dev/null | head -1)"
if [ -z "$UI_SO" ]; then
  UI_SO="$(find "$SRC/plugin/smartdns-ui" -maxdepth 6 -type f -name 'libsmartdns_ui.so' 2>/dev/null | head -1)"
fi
if [ -n "$UI_SO" ]; then
  echo ">> 插件: $UI_SO"
  "$TC/bin/llvm-strip" "$UI_SO" 2>/dev/null || true
  install -m 0644 "$UI_SO" "$STAGE/lib/smartdns_ui.so"
else
  echo "!! 没找到 smartdns_ui.so" >&2
fi

# Dashboard 前端
if [ -n "$WEBUI_DIR" ] && [ -d "$WEBUI_DIR" ]; then
  cp -a "$WEBUI_DIR"/. "$STAGE/www/"
  [ -f "$STAGE/www/index.html" ] || echo "!! 前端目录里没有 index.html" >&2
else
  echo "!! 未提供 WEBUI_DIR，Dashboard 无前端页面" >&2
fi

echo "$TAG" > "$STAGE/VERSION"
cp "$(dirname "$0")/../app/src/main/assets/smartdns.conf" "$STAGE/conf/smartdns.conf.default"

# CA 证书包：Android 上没有 /etc/ssl/certs，DoH/DoT 会因为找不到 CA 而静默关闭证书校验
APP_CA="$(dirname "$0")/../app/src/main/assets/cacert.pem"
if [ -f "$APP_CA" ]; then
  cp "$APP_CA" "$STAGE/conf/cacert.pem"
  echo ">> CA 证书: $(wc -c < "$STAGE/conf/cacert.pem") 字节"
else
  echo "!! 缺少 app/src/main/assets/cacert.pem，DoH/DoT 将不校验证书" >&2
fi

# ---------------- 打包 ----------------
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
OUT_ZIP="$OUT_DIR/runtime-$ABI.zip"
rm -f "$OUT_ZIP"
( cd "$STAGE" && zip -qr -y "$OUT_ZIP" bin lib www conf VERSION )

echo ">> 产物: $OUT_ZIP"
ls -lh "$OUT_ZIP"
( cd "$OUT_DIR" && (sha256sum "runtime-$ABI.zip" 2>/dev/null || shasum -a 256 "runtime-$ABI.zip") )