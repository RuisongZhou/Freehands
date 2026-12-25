package dev.freehands.shell

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Process

/**
 * A Context for a bare app_process that runs as the shell user and calls the
 * system as `com.android.shell`. The bootstrap follows scrcpy's Workarounds
 * and FakeContext (Apache-2.0, see NOTICE).
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal class ShellContext private constructor(base: Context) : ContextWrapper(base) {
    override fun getPackageName() = SHELL
    override fun getOpPackageName() = SHELL
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
    override fun getApplicationContext(): Context = this
    override fun createPackageContext(packageName: String?, flags: Int): Context = this

    // Called by the framework; hidden in the SDK on some levels.
    @Suppress("unused")
    override fun getDeviceId() = 0

    override fun getSystemService(name: String): Any? {
        val service = super.getSystemService(name) ?: return null
        if (name == CLIPBOARD_SERVICE || name == ACTIVITY_SERVICE) {
            // These two keep the context they were made with and name its package.
            runCatching {
                service.javaClass.getDeclaredField("mContext").apply { isAccessible = true }.set(service, this)
            }
        }
        return service
    }

    companion object {
        const val SHELL = "com.android.shell"

        fun create(): ShellContext {
            val type = Class.forName("android.app.ActivityThread")
            val thread = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            fun set(name: String, value: Any?) =
                type.getDeclaredField(name).apply { isAccessible = true }.set(thread, value)
            set("sCurrentActivityThread", thread)
            set("mSystemThread", true)

            // Best effort: some vendors read these, plain AOSP does not need them all.
            runCatching {
                val controller = Class.forName("android.app.ConfigurationController")
                    .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"))
                    .apply { isAccessible = true }.newInstance(thread)
                set("mConfigurationController", controller)
            }
            runCatching {
                val bind = Class.forName("android.app.ActivityThread\$AppBindData")
                val data = bind.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                bind.getDeclaredField("appInfo").apply { isAccessible = true }
                    .set(data, ApplicationInfo().apply { packageName = SHELL })
                set("mBoundApplication", data)
            }

            // Media sessions and other module services are looked up through this.
            runCatching { type.getDeclaredMethod("initializeMainlineModules").apply { isAccessible = true }.invoke(null) }

            val system = type.getDeclaredMethod("getSystemContext").invoke(thread) as Context
            val context = ShellContext(system)
            runCatching {
                set("mInitialApplication", Instrumentation.newApplication(Application::class.java, context))
            }
            return context
        }
    }
}
