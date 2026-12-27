package dev.freehands.control

import android.content.Context
import android.content.Intent

/** Launchable apps by package or by the name under their icon. */
object Apps {
    data class App(val packageName: String, val label: String)

    fun names(context: Context) = all(context).map { it.label }.distinct()

    fun resolve(context: Context, wanted: String): List<App> = pick(all(context), wanted.trim())

    private fun all(context: Context): List<App> {
        val manager = context.packageManager
        return manager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { App(it.activityInfo.packageName, it.loadLabel(manager).toString()) }.distinctBy { it.packageName }
    }

    /** Package, then exact name, then a name containing it. Several are returned, never guessed. */
    fun pick(apps: List<App>, wanted: String): List<App> =
        apps.filter { it.packageName == wanted }
            .ifEmpty { apps.filter { it.label.equals(wanted, ignoreCase = true) } }
            .ifEmpty { apps.filter { it.label.contains(wanted, ignoreCase = true) } }
}
