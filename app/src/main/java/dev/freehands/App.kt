package dev.freehands

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import dev.freehands.access.HandsService
import dev.freehands.adb.AdbLink
import dev.freehands.control.Hands
import dev.freehands.control.StatusService
import dev.freehands.draw.Glow
import dev.freehands.live.Caption
import dev.freehands.live.LiveSession
import dev.freehands.live.LiveState
import dev.freehands.shell.ShellLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Hands.init(this)
        scope.launch { lightLiveWork() }
        Caption.watch(this, scope)
        scope.launch {
            // Show the notification with its Stop button for as long as the helper is on.
            ShellLink.service.collect { if (it != null) StatusService.start(this@App) else StatusService.stop(this@App) }
        }
        scope.launch {
            combine(Hands.running, HandsService.service, ShellLink.service, LiveSession.state) { running, access, shell, live ->
                running && access != null && shell == null && live == LiveState.OFF
            }.distinctUntilChanged().collectLatest { show ->
                if (show) delay(500)
                runCatching { StatusService.basic(this@App, show) }
                    .onFailure { Log.w("Freehands", "basic stop notification", it) }
            }
        }
    }

    /** The model thinks between two lines; the work goes on, and so does the light. */
    private suspend fun lightLiveWork() {
        LiveSession.state.map { it == LiveState.WORKING }.distinctUntilChanged().dropWhile { !it }
            .collect { working -> if (working) Glow.begin() else Glow.end() }
    }

    companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/** After a restart the helper is gone; bring it back when the user allowed that. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !AdbLink.paired(context)) return
        val app = context.applicationContext
        val pending = goAsync()
        App.scope.launch(Dispatchers.IO) {
            try {
                waitForWifi(app)
                Log.i("Freehands", "restore after boot: ${AdbLink.restore(app) ?: "ok"}")
            } finally {
                pending.finish()
            }
        }
    }

    private fun waitForWifi(context: Context) {
        val found = CountDownLatch(1)
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = found.countDown()
        }
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        manager.registerNetworkCallback(wifi, callback)
        try { found.await(20, TimeUnit.SECONDS) } finally { manager.unregisterNetworkCallback(callback) }
    }
}
