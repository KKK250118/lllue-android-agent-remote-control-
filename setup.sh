#!/usr/bin/env bash
# One-shot setup for AI agents: generate token + keystore, fetch Shizuku AARs,
# build the APK, write the client config. Run from the repo root: ./setup.sh
# Prerequisites: JDK 17+, Android SDK build-tools 34 + platform android-34
# (set ANDROID_SDK_ROOT or TOOLCHAIN if not in default locations).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
CONFIG_DIR="$HOME/.config/lllue-bridge"
ENV_FILE="$CONFIG_DIR/env"
mkdir -p "$CONFIG_DIR" "$ROOT/deps" "$ROOT/dist"
chmod 700 "$CONFIG_DIR"

# 1. Token + keystore password (generated once, kept outside the repo).
if [ ! -f "$ENV_FILE" ]; then
  TOKEN="$(openssl rand -hex 24)"
  PASS="$(openssl rand -hex 16)"
  cat > "$ENV_FILE" <<EOF
BRIDGE_TOKEN=$TOKEN
KEYSTORE_PASS=$PASS
BRIDGE_HOST=
BRIDGE_PORT=18766
EOF
  chmod 600 "$ENV_FILE"
  echo "已生成令牌和签名密码：$ENV_FILE（不要外传）"
else
  echo "已有配置：$ENV_FILE，沿用原令牌"
fi

# 2. Shizuku API AARs from Maven Central.
for a in api provider shared aidl; do
  f="$ROOT/deps/$a-13.1.5.aar"
  if [ ! -f "$f" ]; then
    echo "下载 Shizuku $a ..."
    curl -fsSL -o "$f" "https://repo1.maven.org/maven2/dev/rikka/shizuku/$a/13.1.5/$a-13.1.5.aar"
  fi
done

# 3. Build.
OUT_DIR="$ROOT/dist" "$ROOT/build.sh"

cat <<'NEXT'

构建完成。接下来：
1. 把 dist/bridge.zip（或 dist/lllue-bridge.apk）发给用户，装到平板/手机上。
   注意：APK 内嵌令牌，只能发给设备主人，不要公开。
2. 设备装 Tailscale 并登录与 Agent 同一账号，保持连接。
3. 打开 lllueBridge：开启无障碍、忽略电池优化、允许自启动和后台运行，点「启动服务」。
4. 把服务页显示的 100 开头 IP 填进 ~/.config/lllue-bridge/env 的 BRIDGE_HOST。
5. 验证：./bridge status
NEXT
