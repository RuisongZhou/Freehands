package dev.freehands.adb

import android.content.Context
import dev.freehands.shell.ShellMain

object ShellStarter {
    const val STARTED = "freehands-started"
    const val FAILED = "freehands-failed"

    /**
     * The one command sent over adb. It asks to leave adbd's control group,
     * which older systems allow. Where that is refused (Android 17), the
     * helper ends when all debugging is turned off; see ShellGrant.KEEP_ALIVE.
     * scripts/start-helper.sh does the same from a computer.
     */
    fun command(context: Context): String {
        val apk = context.applicationInfo.sourceDir
        require(apk.none { it == '\'' || it == '\n' })
        val main = ShellMain::class.java.name
        return "for g in /sys/fs/cgroup /dev/cg2_bpf /acct /dev/memcg/apps; do echo \$\$ > \$g/cgroup.procs; done 2>/dev/null; " +
            "(CLASSPATH='$apk' setsid app_process /system/bin --nice-name=freehands_helper $main ${context.packageName} " +
            "</dev/null >/dev/null 2>&1 &); " +
            // Leave only once it runs on its own: closing the stream ends whatever has not detached yet.
            "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do sleep 0.25; " +
            "pidof freehands_helper >/dev/null && { sleep 0.5; echo $STARTED; exit 0; }; done; echo $FAILED"
    }
}
