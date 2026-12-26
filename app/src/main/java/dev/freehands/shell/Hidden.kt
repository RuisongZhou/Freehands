package dev.freehands.shell

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.InputEvent
import android.view.Surface
import android.view.SurfaceControl

/** Every hidden framework call the shell helper makes, in one place. */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object Hidden {
    private val inputType = Class.forName(
        if (Build.VERSION.SDK_INT >= 34) "android.hardware.input.InputManagerGlobal"
        else "android.hardware.input.InputManager",
    )
    private val input = checkNotNull(inputType.getMethod("getInstance").invoke(null))
    private val injectMethod =
        inputType.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    private val setDisplayId = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)

    /** Mode 1 waits for the dispatcher's verdict, so false means nobody got the event. */
    fun inject(event: InputEvent, displayId: Int): Boolean {
        setDisplayId.invoke(event, displayId)
        return injectMethod.invoke(input, event, 1) == true
    }

    private val displays = checkNotNull(
        Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null),
    )

    class DisplayFacts(val width: Int, val height: Int, val dpi: Int)

    fun display(id: Int): DisplayFacts? {
        val info = displays.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(displays, id)
            ?: return null
        fun int(name: String) = info.javaClass.getDeclaredField(name).getInt(info)
        return DisplayFacts(int("logicalWidth"), int("logicalHeight"), int("logicalDensityDpi"))
    }

    fun newDisplay(context: Context, name: String, w: Int, h: Int, dpi: Int, surface: Surface, flags: Int): VirtualDisplay {
        val manager = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        return manager.createVirtualDisplay(name, w, h, dpi, surface, flags)
    }

    /** A live copy of an existing display, without the recording dialog. */
    fun mirror(name: String, w: Int, h: Int, displayId: Int, surface: Surface): VirtualDisplay {
        val int = Int::class.javaPrimitiveType
        return DisplayManager::class.java
            .getMethod("createVirtualDisplay", String::class.java, int, int, int, Surface::class.java)
            .invoke(null, name, w, h, displayId, surface) as VirtualDisplay
    }

    fun skipInCaptures(surface: SurfaceControl) = SurfaceControl.Transaction().use {
        it.javaClass.getMethod("setSkipScreenshot", SurfaceControl::class.java, Boolean::class.javaPrimitiveType).invoke(it, surface, true)
        it.apply()
    }

    private fun service(name: String, stub: String): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, name) as IBinder
        return checkNotNull(Class.forName("$stub\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder))
    }

    /** 0 local, 1 on the main display, 2 no keyboard for this display. */
    fun setImePolicy(displayId: Int, policy: Int) {
        val wm = service("window", "android.view.IWindowManager")
        val int = Int::class.javaPrimitiveType
        wm.javaClass.getMethod("setDisplayImePolicy", int, int).invoke(wm, displayId, policy)
    }

    /** Calls the app's provider as the shell user; this is how it receives our binder. */
    fun callProvider(context: Context, authority: String, method: String, extras: Bundle, token: IBinder): Bundle? {
        val am = service("activity", "android.app.IActivityManager")
        val int = Int::class.javaPrimitiveType
        val user = android.os.Process.myUid() / 100_000  // UserHandle.PER_USER_RANGE
        val holder = am.javaClass
            .getMethod("getContentProviderExternal", String::class.java, int, IBinder::class.java, String::class.java)
            .invoke(am, authority, user, token, "freehands") ?: return null
        try {
            val provider = holder.javaClass.getDeclaredField("provider").apply { isAccessible = true }.get(holder)
                ?: return null
            val call = Class.forName("android.content.IContentProvider").getMethod(
                "call", android.content.AttributionSource::class.java, String::class.java, String::class.java,
                String::class.java, Bundle::class.java,
            )
            return call.invoke(provider, context.attributionSource, authority, method, null, extras) as Bundle?
        } finally {
            am.javaClass.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, int)
                .invoke(am, authority, token, user)
        }
    }
}
