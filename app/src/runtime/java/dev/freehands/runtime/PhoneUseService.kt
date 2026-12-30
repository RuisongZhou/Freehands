package dev.freehands.runtime

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import dev.freehands.App
import dev.freehands.access.HandsService
import dev.freehands.control.Hands
import dev.freehands.live.LiveSession
import dev.freehands.live.LiveState
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.HealthStatus
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.service.CapabilityCall
import com.kylinos.ai.capability.service.CapabilityService
import com.kylinos.ai.capability.service.HoldLease
import com.kylinos.ai.capability.spi.SessionRef
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class Refusal(val code: String, message: String) : Exception(message)

internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

class PhoneUseService : CapabilityService() {
    private companion object {
        const val TTL = 90_000L
        val current = AtomicReference<Session?>()
    }

    private class Session(val lease: HoldLease, val access: HandsService) {
        val expires = SystemClock.elapsedRealtime() + TTL
        val step = ReentrantLock()
        lateinit var expected: Screen.Focus
        @Volatile var stopped = false
        var lastScreen: Screen? = null
        val stop: () -> Unit = {
            stopped = true
            App.scope.launch(Dispatchers.IO) { close() }
        }

        private val screenOff = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = stop()
        }

        private val watcher = App.scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            withTimeoutOrNull((expires - SystemClock.elapsedRealtime()).coerceAtLeast(0)) {
                combine(HandsService.service, LiveSession.state) { service, live ->
                    service !== access || live != LiveState.OFF
                }.first { it }
            }
            close()
        }

        fun watch() {
            access.applicationContext.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            watcher.start()
        }

        fun close() {
            stopped = true
            lease.release()
            synchronized(this) {
                if (current.get() !== this) return
                watcher.cancel()
                runCatching { access.applicationContext.unregisterReceiver(screenOff) }
                lastScreen = null
                Hands.release(stop)
                current.compareAndSet(this, null)
            }
        }
    }

    override fun currentHealth() = when {
        HandsService.service.value == null -> HealthStatus.NOT_READY
        Hands.running.value || LiveSession.state.value != LiveState.OFF -> HealthStatus.BUSY
        else -> HealthStatus.READY
    }

    private fun checkCall(call: CapabilityCall) {
        if (call.isCancelled) throw Refusal(ErrorCodes.CANCELLED, "已取消")
        if (System.currentTimeMillis() >= call.deadline.toEpochMilli()) throw Refusal(ErrorCodes.DEADLINE_EXCEEDED, "调用已超时")
    }

    private fun checkScreen(session: Session) {
        if (session.stopped || SystemClock.elapsedRealtime() >= session.expires || HandsService.service.value !== session.access ||
            Hands.only != null || LiveSession.state.value != LiveState.OFF ||
            !getSystemService(PowerManager::class.java).isInteractive || getSystemService(KeyguardManager::class.java).isKeyguardLocked
        ) throw Refusal("USER_INTERRUPTED", "前台已不可用，请重新开始会话")
    }

    override fun onInvoke(call: CapabilityCall) {
        val generation = Hands.generation
        var active: Session? = null
        var dispatched = false
        try {
            checkCall(call)
            val args = call.payload.jsonObject
            if (call.capability.id == "open") return open(call, generation)
            val session = current.get()?.takeIf {
                it.lease.holdId == args.string("controlId") && it.lease.callerId == call.callerId && it.lease.sessionId == call.sessionId
            } ?: throw Refusal(ErrorCodes.PERMISSION_DENIED, "请检查 controlId、调用方和 sessionId 是否与开启时一致")
            if (call.capability.id == "close") {
                session.close()
                call.complete(buildJsonObject { put("closed", true) })
                return
            }
            val lease = call.lease ?: throw Refusal(ErrorCodes.PERMISSION_DENIED, "缺少前台占用")
            if (!session.step.tryLock()) throw Refusal(ErrorCodes.SERVICE_BUSY, "已有操作进行中")
            try {
                active = session
                call.onCancel(session.stop)
                fun check() { checkCall(call); checkScreen(session) }
                val result = lease.use {
                    session.lease.use {
                        check()
                        val screen = Screen.read(session.access, session.expected)
                        check()
                        if (call.capability.id == "read") {
                            session.expected = screen.focus
                            session.lastScreen = screen
                            screen.describe()
                        } else {
                            screen.validate(session.lastScreen, args)
                            session.lastScreen = null
                            screen.act(session.stop, session.access, args) {
                                check()
                                dispatched = true
                                true
                            }
                            session.expected = screen.after(args)
                            buildJsonObject { put("accepted", true) }
                        }
                    }
                }
                check()
                call.complete(result)
            } finally { session.step.unlock() }
        } catch (problem: Refusal) {
            if (problem.code == "USER_INTERRUPTED" || problem.code == ErrorCodes.CANCELLED || problem.code == ErrorCodes.DEADLINE_EXCEEDED) active?.close()
            call.fail(problem.code, problem.message, if (dispatched) null else Execution.NOT_STARTED)
        } catch (_: Exception) {
            active?.close()
            call.fail(ErrorCodes.INTERNAL, "前台操作未完成", if (dispatched) null else Execution.NOT_STARTED)
        }
    }

    private fun open(call: CapabilityCall, generation: Int) {
        val lease = call.lease ?: throw Refusal(ErrorCodes.PERMISSION_DENIED, "缺少前台占用")
        if (lease.sessionId.startsWith(ContractNames.INTERNAL_SESSION_PREFIX)) throw Refusal(ErrorCodes.INVALID_REQUEST, "请指定 sessionId")
        val manager = packageManager
        if (manager.getPermissionInfo(ContractNames.PERMISSION_BIND_CAPABILITY_SERVICE, 0).packageName != ContractNames.RUNTIME_PACKAGE ||
            manager.checkSignatures(packageName, ContractNames.RUNTIME_PACKAGE) != PackageManager.SIGNATURE_MATCH
        ) throw Refusal(ErrorCodes.PERMISSION_DENIED, "需要同签名的 Runtime")
        val access = HandsService.service.value ?: throw Refusal(ErrorCodes.PERMISSION_DENIED, "请先开启 Freehands 无障碍服务")
        val session = Session(lease, access)
        if (!current.compareAndSet(null, session)) throw Refusal(ErrorCodes.SERVICE_BUSY, "前台已被占用")
        try {
            call.onCancel(session.stop)
            lease.use {
                checkCall(call)
                checkScreen(session)
                session.expected = Screen.focus(access)
                if (!Hands.reserve(generation, session.stop)) throw Refusal(ErrorCodes.SERVICE_BUSY, "Freehands 正忙")
                session.watch()
                checkScreen(session)
                checkCall(call)
            }
            val ref = SessionRef().also {
                it.id = lease.holdId
                it.closeCapability = "close"
                it.expiresAtEpochMillis = System.currentTimeMillis() + session.expires - SystemClock.elapsedRealtime()
            }
            checkCall(call)
            checkScreen(session)
            call.complete(buildJsonObject { put("controlId", ref.id) }, session = ref, hold = HoldState.RESERVED)
        } catch (problem: Exception) {
            session.close()
            throw problem
        }
    }
}
