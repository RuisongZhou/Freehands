# 命令

每行一条。坐标是目标屏幕的像素，文字放在英文双引号里，`#N` 是最近一次读取时的编号。

## 触控和文字

| 命令 | 作用 |
|---|---|
| `tap X Y`、`tap "文字"`、`tap #N` | 点击。网页里的控件用真实触控 |
| `double X Y` | 双击 |
| `long X Y [毫秒]` | 长按 |
| `swipe X1 Y1 X2 Y2 [毫秒]` | 滑动 |
| `drag X1 Y1 X2 Y2 [毫秒]` | 按住，等它浮起后再移动 |
| `scroll up\|down\|left\|right [X Y]` | 滚动，可以指定从哪里开始 |
| `zoom in\|out` | 双指缩放 |
| `type "文字"`、`type #N "文字"` | 输入 |
| `press 按键` | `back` `home` `recents` `enter` `delete` `tab` `space` `escape` `up` `down` `left` `right` `page_up` `page_down` `notifications` `volume_up` `volume_down` `select_all` `copy` `cut` `paste` |

## 打开和等待

| 命令 | 作用 |
|---|---|
| `open "应用名或包名"` | 打开应用 |
| `open "https://…"`、`open "mailto:…"` | 用系统默认应用打开 |
| `call "包名/功能编号" {"参数":值}` | 直接调用应用自己提供的功能，不打开它。需要增强权限和支持 AppFunctions 的系统 |
| `wait 毫秒`、`wait "文字" [毫秒]` | 等一段时间，或等文字出现 |

## 图片和媒体

| 命令 | 作用 |
|---|---|
| `inspect X Y 宽 高` | 按原始分辨率查看一块区域 |
| `copy X Y 宽 高` | 把一块区域作为图片放进剪贴板 |
| `photo save`、`photo open` | 截图存进相册；用系统相册打开最近存的一张 |
| `media status\|play\|pause\|next\|previous ["应用"]` | 查看或控制正在播放的媒体。没有增强权限时不能查看状态，也只能控制最近播放的那个 |
| `media seek 秒 ["应用"]` | 跳到某一秒，需要增强权限 |
| `say "文字"` | 用系统语音朗读 |

## 内置浏览器

| 命令 | 作用 |
|---|---|
| `web open "网址"` | 打开网页。断线会自动重试一次 |
| `web read` | 读出正文和带编号的控件 |
| `web click #N\|"文字"` | 点击 |
| `web type #N\|"名称" "文字"` | 填写输入框、下拉选项 |
| `web submit` | 提交表单，搜索以外的先提示 3 秒，可以取消 |
| `web scroll up\|down`、`web back\|forward\|reload` | 滚动、后退、前进、刷新 |
| `web wait "文字" [毫秒]` | 等网页里出现文字 |
| `web play\|pause`、`web seek 秒` | 控制网页视频 |

内置浏览器用系统 WebView，与你自己的浏览器分开，登录状态也分开。网页不能借它打开别的应用。

## 在屏幕上标注

| 命令 | 作用 |
|---|---|
| `box`、`highlight`，后接 `X Y 宽 高` 或 `#N`，可加 `"说明"` | 画框、高亮 |
| `circle X Y 半径 ["说明"]` | 画圆 |
| `arrow X1 Y1 X2 Y2 ["说明"]` | 画箭头 |
| `label X Y "文字"`、`step 序号 X Y ["说明"]` | 标签、步骤序号 |
| `answer "文字"` | 回答卡片 |
| `clear` | 清除标注 |

标注需要无障碍服务，不挡操作，30 秒后自动消失。
