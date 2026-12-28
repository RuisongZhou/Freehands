# 结构

为什么这样设计，见 [design.md](design.md)。

```mermaid
flowchart TD
  L[一行命令] --> P[ActionParser 解析]
  P --> H[Hands 统一入口]
  H --> S{SafetyRules 要不要先提示}
  S -->|直接做，或提示后没有取消| T{哪一档可用}
  T -->|增强| E[ShellService<br/>shell 身份的助手进程]
  T -->|基础| A[HandsService<br/>无障碍服务]
  E --> D[主屏幕或后台屏幕]
  A --> D
```

| 目录 | 内容 |
|---|---|
| `action/` | 命令格式。纯 Kotlin，不依赖安卓 |
| `safety/` | 哪些操作要先提示用户。纯 Kotlin |
| `control/` | `Hands` 是唯一能操作屏幕的入口 |
| `access/` | 无障碍服务和控件匹配 |
| `shell/` | 助手进程，以及应用与它的连接 |
| `live/` | 实时模式，见 [realtime.md](realtime.md) |
| `web/` | 内置浏览器，页面里的脚本是 `assets/web_agent.js` |
| `media/` | 截图存取、剪贴板图片、朗读 |
| `draw/` | 屏幕标注，执行时的光圈 |
| `adb/` | 在手机上配对、启动和恢复助手 |
| `check/` | 自检 |
| `probe/` | 靶子应用，记录自己真正收到了什么 |

## AgentRuntimeService 接入

上图是本地命令的处理路径。只有构建时指定 `agentRuntimeDir`，才会加入 `app/src/runtime/` 和平台 SDK。普通版不声明 `PhoneUseService`。调用方通过 Runtime 发现服务，不直接绑定 Freehands。配置和调用示例见[接入指南](runtime.md)。

1. [服务声明](../app/src/runtime/assets/agent/service.json)列出四项能力和各自的请求格式。`phone.open` 向 Runtime 预留 `system.ui`，让其他调用方在读屏与操作的间隔也不能抢占前台。
2. [PhoneUseService](../app/src/runtime/java/dev/freehands/runtime/PhoneUseService.kt) 核对平台签名、无障碍状态和调用方身份，用 `Hands.reserve` 与本地操作互斥。会话内的读屏和操作串行执行。
3. [Screen](../app/src/runtime/java/dev/freehands/runtime/Screen.kt) 读取主屏焦点窗口，生成快照和控件编号。操作前重新比较应用、窗口和控件，再通过 `Hands.run` 执行受限的 `Action`。这条路径不经过实时模型或 shell 助手。
4. `phone.close`、超时和用户停止都会释放前台占用并清除快照。用户不必等智能体响应才能接管设备。

## 助手进程

助手以 `shell` 身份（uid 2000）运行，代码来自已安装的 Freehands APK，由 `app_process` 启动。

- 它把 Binder 交给应用的 `ShellProvider`。应用只接受 `shell` 的调用，助手只接受 Freehands 自己 uid 的调用。
- 接口里没有"执行任意命令"。每一项都是有边界的操作，可开启的权限是固定的几项。
- 应用退出后，助手释放所有屏幕并等待，应用再打开时自动接回。应用更新或卸载后，助手自行退出。

## 停止

每行命令执行前先取一张"票"。停止会让之前的票全部作废，所以正在读屏幕、手势还没发出的命令也会被拒绝。

## 踩过的坑

- **输入焦点**：每个窗口都记着自己的焦点。收起的通知回复框仍会声称有焦点，所以只看真正拥有输入焦点的窗口。
- **选中文字**：先选中再删除会弹出"剪切/复制"浮条，盖住旁边的控件。
- **键盘**：滚动要避开键盘占用的区域。
- **动画中的位置**：窗口动画期间控件位置最多滞后约 450 毫秒，窗口变化后要安静 500 毫秒才可信。
- **小米：互相唤醒**：应用不能唤起没在运行的应用；第一次打开某个应用时系统会询问用户。
- **小米：删除键**：输入法可能接走按键却不处理，所以先直接编辑输入框。
- **网页里的点击**：无障碍点击会回报成功，网页却没有反应，所以网页控件用真实触控。
- **重复全选**：已经全选时再全选，系统会返回失败，要先看当前选区。
- **小米：息屏冻结**：息屏后系统会冻结后台屏幕里新启动的应用（日志里是 `GreezeManager: FZ`）。
- **列表怎么滚**：很多列表只声明"向前""向后"，不声明"向上""向下"，左右滑的列表也一样，要一起判断。
- **设置里的开关**：行末的开关没有名字，自己也点不了，能点的是整行。只收有名字的控件，就看不出它是开是关。
- **启动中的应用**：控件能读到时，窗口可能还不能接收触摸，要等它拿到焦点。
- **Android 17 的 cgroup**：助手无法脱离调试服务的进程组，全部调试关闭时会一起结束。
- **Android 17 的屏幕分组**：虚拟屏幕总是归入主屏幕分组（`DisplayGroupAllocator`），会随手机一起息屏。
- **`ACCESS_COMPUTER_CONTROL`**：Android 17 源码的 Shell 清单里声明了它，模拟器上没有授予，小米 14（澎湃 OS 4）上授予了。
- **自己画的 Surface**：用 `lockHardwareCanvas` 时，窗口拆除后渲染线程可能还在用它，Android 17 模拟器上会崩溃。光圈改用自己的 `HardwareRenderer`，在 `surfaceDestroyed` 里先停掉再放手。
- **让窗口不进截图**：系统只允许对 Surface 这样标记，拿不到普通窗口自己的 Surface。悬浮条的控件留在窗口里接收触控，画面另画到一个标记过的 `SurfaceView` 上。
- **按住不动的手势**：无障碍手势按住时完全不动，系统会当作立刻完成，长按不会触发。所以长按拖放在按住期间移动 1 像素。
- **等悬浮层真的消失**：改了透明度后，系统何时生效并不固定，要用 `addTransactionCommittedListener` 等确认，并且只认本轮的确认。
- **触控让路**：给窗口加上"不接收触控"后要等系统生效。生效后它会从无障碍窗口列表里消失，以此为准。
