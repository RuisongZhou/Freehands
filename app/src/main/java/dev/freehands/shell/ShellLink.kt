package dev.freehands.shell

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The app's end of the shell helper. */
object ShellLink {
    private val mutable = MutableStateFlow<IShellService?>(null)
    val service: StateFlow<IShellService?> = mutable

    internal fun attach(binder: IBinder) {
        val next = IShellService.Stub.asInterface(binder)
        val old = mutable.value
        if (old?.asBinder() === binder) return
        runCatching { binder.linkToDeath({ mutable.compareAndSet(next, null) }, 0) }.onFailure { return }
        mutable.value = next
        // Two starts in a row: the newer helper wins, the older one leaves.
        if (old != null) runCatching { old.shutdown() }
    }

    fun shutdown() {
        runCatching { mutable.value?.shutdown() }
    }
}

/** Receives the helper's binder. Only the shell user may call it. */
class ShellProvider : ContentProvider() {
    private val alive = Binder()

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Process.SHELL_UID) throw SecurityException("shell only")
        if (method != ShellMain.METHOD_ATTACH) return null
        ShellLink.attach(extras?.getBinder(ShellMain.KEY_BINDER) ?: return null)
        return Bundle().apply { putBinder(ShellMain.KEY_BINDER, alive) }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
