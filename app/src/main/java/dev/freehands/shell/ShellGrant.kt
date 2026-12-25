package dev.freehands.shell

/** What the user can let the helper switch on for Freehands. Nothing else can be granted. */
enum class ShellGrant(val title: String, val why: String, private val xiaomiOnly: Boolean = false) {
    ACCESSIBILITY("无障碍服务", "读取控件、按文字点击，并在增强权限失效时继续操作"),
    SECURE_SETTINGS("修改安全设置", "重启后自动恢复增强权限，不用重新配对"),
    KEEP_ALIVE("离开 Wi-Fi 后不掉线", "保持“USB 调试”打开，增强权限才不会随无线调试一起断开。电脑要连接仍需你单独同意"),
    NOTIFICATIONS("通知", "显示运行状态和停止按钮"),
    MICROPHONE("麦克风", "实时模式用语音指挥。只在你打开麦克风开关后才发送声音"),
    OVERLAY("悬浮显示", "为后续屏幕标注准备"),
    BATTERY("不受电池优化限制", "避免长任务中途被系统结束"),
    AUTOSTART("自启动（小米）", "重启后才能自动恢复增强权限", xiaomiOnly = true),
    BACKGROUND_START("后台弹出界面（小米）", "只用基础权限时，才能从后台打开应用", xiaomiOnly = true);

    val available get() = !xiaomiOnly || XIAOMI

    companion object {
        /** Xiaomi's own app ops, the same two switches as in its app settings. */
        const val OP_AUTOSTART = 10008
        const val OP_BACKGROUND_START = 10021
        private val XIAOMI = android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)

        /** What this phone knows. */
        val here get() = entries.filter { it.available }
    }
}
