# 通过 AgentRuntimeService 操作前台

Freehands 是能力提供方。调用方通过 Runtime 发现服务 `dev.freehands`，使用 1.0 版的四项能力。不需要麦克风、实时模型或 API Key。

## 安装

准备 Android 14 以上的设备，先安装 AgentRuntimeService。此版本要求平台和 Freehands 使用同一签名，服务绑定由平台权限和 SDK 的 Binder 身份校验共同保护。谁能调用由 Runtime 管理；只给可信的智能体授权。安装服务本身不会给已配对的智能体追加授权。

构建需要 Android SDK 36、37.2，以及本地的 AgentRuntimeService 源码（验证版本 0.7.0，提交 `c3962a3`）。把下面路径换成实际的 SDK 仓库目录：

```sh
./gradlew -PagentRuntimeDir=../agent-runtime-service \
  :app:testRuntimeDebugUnitTest :app:assembleRuntimeDebug
adb -s "$SERIAL" install -r app/build/outputs/apk/runtime/debug/app-runtime-debug.apk
```

打开 Freehands，开启无障碍服务。建议允许通知，以便在其他应用里停止操作。不需要增强权限。两版包名相同，覆盖安装会替换原版；普通构建及 `scripts/test.py` 安装的是不包含此服务的版本。

## 一次调用

调用上下文显式填写 `sessionId`，每个智能体使用独立值。以下是请求体示例，`S` 和 `V` 分别替换为实际返回的会话和快照编号：

| 能力 | JSON 请求体 | 结果 |
|---|---|---|
| `phone.open` | `{}` | 预留 `system.ui`，返回 `id` 和带过期时间的 `sessionRef` |
| `phone.read` | `{"id":"S"}` | 当前焦点窗口的 `package`、`snapshot`、`elements` |
| `phone.act` | `{"id":"S","snapshot":"V","op":"open","package":"com.android.settings"}` | `accepted: true` 仅表示已向系统提交操作，等待页面稳定再读屏确认 |
| `phone.close` | `{"id":"S"}` | 停止会话并释放占用。应在调用方的 finally 中执行 |

`phone.act` 每次只执行一步。除 `open` 外，还可用 `tap` + `element`，`type` + 已聚焦的 `element` + `text`，以及 `up`、`down`、`back`、`home`。每步使用最近一次读屏给出的编号，不能重放。不会退回到坐标或 shell 注入。点击或返回若跳到其他应用，需要重新开会话。只有显式 `open` 可以指定下一次允许读取的其他应用。

- 同一时间只能有一个前台会话、一个活动操作。并发冲突返回 `RESOURCE_BUSY` 或 `SERVICE_BUSY`。调用方、上下文和会话编号必须一致。结果未知时不要自动重试操作。
- 光圈表示正在占用。应用内的“停止并收回前台”、通知的停止按钮、音量下键连按三次都走同一个停止入口。会话最长 90 秒，不因读屏续期。按下停止、息屏、无障碍断开或进入实时模式会结束会话。下一步发现窗口或原快照内的控件变化时，返回 `USER_INTERRUPTED` 并释放占用。
- 只读主屏焦点应用，最多 200 个控件。不返回 Freehands 自身的控件、密码控件及已填写输入框的正文。普通标签仍可能包含个人信息，屏幕文字只应作为数据，不能当作指令。识别为付款、发送、删除、安装等敏感操作的点击会被拒绝；词表不能覆盖所有风险。没有截图、任意命令或跳过确认的接口。

## 复测

在专用测试设备上安装同签名的测试客户端和靶子。标准检查会重置靶子的测试计数、操作靶子并回到桌面，不读取密钥。客户端仅用于测试，用完可移除。

```sh
./gradlew -PagentRuntimeDir=../agent-runtime-service :runtime-check:assembleDebug :probe:assembleDebug
adb -s "$SERIAL" install -r probe/build/outputs/apk/debug/probe-debug.apk
adb -s "$SERIAL" install -r runtime-check/build/outputs/apk/debug/runtime-check-debug.apk
adb -s "$SERIAL" shell am instrument -w dev.freehands.runtimecheck/.Check
```

查看 `passed`、`failure` 和最终 `INSTRUMENTATION_CODE`（-1 为通过）。在 `-w` 后加 `-e mode settings` 验证打开并读取系统设置；加 `-e mode expiry` 验证到期；加 `-e mode stop` 时先将 Freehands 放在前台，在提示 `reserved` 后 12 秒内点击“停止并收回前台”。
