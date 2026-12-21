# 给 AI Agent 的使用说明

你是云端/电脑上的 AI Agent，用户让你操控他的安卓手机或平板主屏时，用本项目。

## 安装（一次性）

1. 克隆本仓库，运行 `./setup.sh`：自动生成专属令牌、下载依赖、构建 APK 到 `dist/`。
   前提：你的环境有 JDK 17+、Android SDK build-tools 34、platform android-34；
   没有就先装，或设 `ANDROID_SDK_ROOT` 指向已有 SDK。
2. 把 `dist/bridge.zip` 发给用户安装到被控设备。APK 内嵌令牌，只能发给设备主人。
3. 让用户在被控设备：装 Tailscale 登录同一账号保持连接；打开 lllueBridge
   开启无障碍、忽略电池优化、允许自启动和后台运行；点「启动服务」；
   把页面显示的 100 开头 IP 告诉你。
4. 把 IP 填进 `~/.config/lllue-bridge/env` 的 `BRIDGE_HOST`，运行 `./bridge status` 验证。

## 日常操控

- 默认批量模式：`./bridge flow 'launch 包名; tap_text 按钮文字; wait_text 目标文字'`
  一次下发、设备本地连着执行、只回传一次紧凑结果。不要一步一问。
- 普通应用零截图：靠节点树文字找按钮。`./bridge tree` 看当前页面文字节点。
- 截图只用于游戏、图片、陌生视觉布局：`./bridge screenshot out.jpg`（900px 小图）。
- 固定场景（跳广告、关弹窗）用本地规则：`./bridge rules` 查看，规则在设备本地触发。
- 付款、删除、发送、发布等危险动作不要放进批量，单独向用户确认后再执行。
- 用户说停立刻停；默认不抢用户正在用的主屏，闲置设备随意。

## 边界

- 锁屏密码会挡住操控；设备重启后 Shizuku 需手动重启。
- 实时游戏不适合：画面无文字节点，截图识别慢且易错。
- 令牌只存在 `~/.config/lllue-bridge/env` 和用户设备里，不要写进仓库或发给第三方。
