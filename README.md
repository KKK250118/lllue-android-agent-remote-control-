# lllueBridge

让云端 AI Agent 通过你已有的 Tailscale 私人网络操控安卓平板/手机主屏。
无障碍读屏 + 按文字点击 + 批量指令本地执行，不走公网中继，不用电脑常开。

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

## 构建

需要 JDK 17+、Android SDK（build-tools、platform android-35+）、Shizuku API AAR。

1. 从 [Shizuku 官方仓库](https://github.com/RikkaApps/Shizuku-API) 下载 13.1.5 版
   `aidl`、`api`、`provider`、`shared` 四个 AAR 放进 `deps/`。
2. 生成自己的令牌和签名密钥，设置环境变量后运行构建脚本：

```sh
export BRIDGE_TOKEN="$(openssl rand -hex 24)"
export KEYSTORE_PASS="你的签名密码"
# build.sh 会在 ~/workspace/android-toolchain 下找工具链，可按需修改路径
./build.sh
```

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
