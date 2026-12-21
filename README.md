# lllueBridge

让云端 AI Agent 通过你已有的 Tailscale 私人网络操控安卓平板/手机主屏。
无障碍读屏 + 按文字点击 + 批量指令本地执行，不走公网中继，不用电脑常开。
闲置手机、平板都能当被控端，插电放家里即可。

**前提**：操控方必须是能跑命令的 AI Agent（如 Muse、Codex、Claude Code 这类
带云电脑/终端的），纯聊天型 AI（网页版豆包、DeepSeek 对话等）用不了。

> **Android remote control for AI agents over Tailscale.** Accessibility-based
> screen reading, zero-screenshot tap-by-text, batched actions executed locally
> on the device, local trigger rules, wake-on-command. No public relay, no
> always-on computer. Any spare Android phone or tablet works as the target.
> Agents: see [AGENT.md](AGENT.md), run `./setup.sh` to build a per-user APK.

## 架构

```
AI Agent（云端/电脑）→ Tailscale 私人网络 → 设备 Tailscale App → lllueBridge（HTTP 服务，端口 18766）
                                                              ↓ 无障碍服务 + Shizuku（可选）
                                                   读屏幕 / 点击 / 滑动 / 输入 / 截图
```

设备是服务端，Agent 主动连过去。不需要开任何入站端口到公网，
只要 Tailscale 在线、lllueBridge 服务在跑、无障碍已开启。

## 特性

- **批量模式**：一串动作打包一次下发，设备本地连着执行，只回传一次紧凑结果，省延迟省 token
- **零截图按文字点击**：本地轮询节点树找按钮文字/描述并点击，普通应用不用截图
- **精简节点树**：只回传有文字/描述的节点，约 1.3KB
- **小图截图**：900px 宽 JPEG，坐标可换算；也可取原图 PNG
- **本地规则引擎**：触发文字出现时设备本地自动执行动作（如跳过广告），带冷却防重复
- **息屏待命**：指令到达自动亮屏执行，空闲后自动息屏；插电常亮可选
- **Shizuku 增强**（可选）：授权后点击/滑动/启动/截图走 shell，更底层；未授权时无障碍照常工作
- **开机自启 + 看门狗**：服务被杀后自动恢复监听

## 安全须知

- **APK 文件本身就是密钥**：访问令牌在构建时嵌入 APK。不要把你自己构建的 APK 发给任何人。
- 服务监听所有网卡，每个请求都要 Bearer 令牌，错了直接 401。只在家里 Wi-Fi + Tailscale 下使用。
- 无障碍权限很强：能读屏幕、能点击输入。只在自己的设备上开，不要在该设备登录银行/支付账号。
- 令牌怀疑泄露：换令牌重新构建重装，旧 APK 作废。

## 下载安装包

仓库不提供公共 APK 下载：APK 内嵌访问令牌，公共包等于所有人共用一把钥匙。
两种拿到自己专属安装包的方法：

- **网页点一下构建**：Fork 本仓库 → Actions 页 → Build APK → Run workflow，
  构建完在该次运行页面下载产物（APK + 配置文件，7 天有效）。产物含你的令牌，别公开分享。
- **让 AI 构建**：把仓库链接发给你的 AI Agent，它跑 `./setup.sh` 生成安装包发给你。

## 给 AI Agent 的一键安装

把本仓库链接发给你的 AI Agent，让它执行：

```sh
git clone https://github.com/KKK250118/lllue-android-agent-remote-control-.git
cd lllue-android-agent-remote-control-
./setup.sh
```

`setup.sh` 自动完成：生成专属令牌和签名密码（存 `~/.config/lllue-bridge/env`，不进仓库）、
从 Maven Central 下载 Shizuku API AAR、构建 APK 到 `dist/`、写好客户端配置，
最后打印设备端安装步骤。Agent 把 `dist/bridge.zip` 发给用户安装即可。

前提：Agent 环境有 JDK 17+ 和 Android SDK（build-tools 34、platform android-34），
路径不在默认位置时设 `ANDROID_SDK_ROOT`。没有的话让 Agent 先装，或用 GitHub Actions 构建。

## 手动构建

需要 JDK 17+、Android SDK（build-tools 34、platform android-34）。

1. 把 Shizuku API 13.1.5 的 `aidl`、`api`、`provider`、`shared` 四个 AAR 放进 `deps/`
   （Maven Central：`dev.rikka.shizuku:<name>:13.1.5`）。
2. 在 `~/.config/lllue-bridge/env` 写 `BRIDGE_TOKEN` 和 `KEYSTORE_PASS`，运行 `./build.sh`。

## 安装与使用

1. 设备装 Tailscale，登录和 Agent 同一账号，保持连接。
2. 安装构建出的 APK，打开 lllueBridge，开启无障碍、忽略电池优化、允许自启动和后台运行。
3. 点「启动服务」，记下页面显示的 100 开头 IP。
4. Agent 侧配置 `~/.config/lllue-bridge/env`（600 权限）：`BRIDGE_TOKEN`、`BRIDGE_HOST`（设备 tailnet IP）、`BRIDGE_PORT=18766`。
5. 用客户端脚本下发指令：

```sh
./bridge status
./bridge flow 'launch com.example.app; tap_text 评论; wait_text 发送'
./bridge tree
./bridge screenshot out.jpg
./bridge rules list
```

`flow` 动词：`launch 包名` / `tap_text 文字` / `wait_text 文字` / `wait 毫秒` /
`key back|home|recents` / `text 文字` / `tap x y` / `swipe x1 y1 x2 y2`。

## 限制

- 锁屏密码会挡住操控，设备需取消锁屏密码才能随时干活。
- 游戏画面无文字节点，只能靠截图识别，实时游戏不适合。
- 设备重启后 Shizuku 需手动重新启动（无线配对机制）。
- ColorOS 17 给 Shizuku 授权：切英文界面，开发者选项底部开
  `Disable system optimization`，授权后切回中文。

## 许可证

MIT。Shizuku API 为其各自许可证，AAR 不随本仓库分发。
