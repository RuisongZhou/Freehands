package dev.freehands.ui

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.freehands.access.HandsService
import dev.freehands.adb.AdbLink
import dev.freehands.adb.PairingService
import dev.freehands.check.SelfCheck
import dev.freehands.control.Granted
import dev.freehands.control.Hands
import dev.freehands.control.Outcome
import dev.freehands.control.StatusService
import dev.freehands.live.Caption
import dev.freehands.shell.ShellGrant
import dev.freehands.shell.ShellLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        Caption.home(isTopResumedActivity)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val green = Color(0xFF0B6E5F)
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF7FD8C7), onPrimary = Color(0xFF00382F)) else lightColorScheme(primary = green)) {
                Surface(Modifier.fillMaxSize()) { Home() }
            }
        }
    }
}

@Composable
private fun Home() {
    val access by HandsService.service.collectAsState()
    val shell by ShellLink.service.collectAsState()
    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Freehands", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        val status = when {
            shell != null -> "增强权限已开启"
            access != null -> "基础权限已开启"
            else -> "还不能操作手机，先开启下面任意一项"
        }
        Text(status, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        val occupied by Hands.occupied.collectAsState()
        if (occupied) {
            Section("Runtime 正在使用前台", "停止后，当前会话将不能再读取或操作界面。") {
                Button({ Hands.stop("应用里的停止按钮") }) { Text("停止并收回前台") }
            }
            return@Column
        }
        LiveCard(access != null, shell != null)
        BasicCard(access, shell != null)
        EnhancedCard(shell != null)
        if (shell != null) GrantsCard()
        CheckCard(access != null, shell != null)
        TryCard()
    }
}

@Composable
internal fun Section(title: String, note: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun BasicCard(access: HandsService?, enhanced: Boolean) {
    val context = LocalContext.current
    val on = access != null
    val note = when {
        access == null -> "开启无障碍服务，就能读控件、点击、滑动、输入和截图。"
        !enhanced && access.controlsOnly -> "可读控件、点击、滚动、输入和截图。系统不支持无障碍手势，拖动、缩放等操作需要增强权限。"
        else -> "无障碍服务已开启：可以读控件、点击、滑动、输入和截图。"
    }
    Section("基础权限", note) {
        if (!on) Button({
            val name = ComponentName(context, HandsService::class.java).flattenToString()
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).putExtra(":settings:fragment_args_key", name))
        }) { Text("去开启") }
        if (on && !enhanced) {
            var allowed by remember { mutableStateOf(false) }
            var blocked by remember { mutableStateOf(false) }
            LifecycleResumeEffect(Unit) {
                allowed = Granted.has(context, ShellGrant.NOTIFICATIONS)
                blocked = StatusService.channelBlocked(context)
                onPauseOrDispose { }
            }
            var denied by remember { mutableStateOf(false) }
            val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it; denied = !it }
            if (!allowed) OutlinedButton({
                if (denied) context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                else notify.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }) {
                Text(if (denied) "打开应用通知设置" else "允许从通知栏停止操作")
            } else if (blocked) OutlinedButton({
                context.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, StatusService.CHANNEL))
            }) { Text("开启运行状态通知") }
        }
    }
}

@Composable
private fun EnhancedCard(on: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pairing by PairingService.status.collectAsState()
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            PairingService.start(context)
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless"))
        } else message = "配对码要在通知里输入，请允许通知后再试"
    }
    Section(
        "增强权限",
        if (on) "系统级触控、按键和截图已可用，还能在后台屏幕里操作应用、直接调用应用提供的功能。手机重启后需要恢复。"
        else "用手机自带的无线调试授权，不需要电脑，也不需要 root。连上 Wi-Fi 后，在“开发者选项 → 无线调试”里选“使用配对码配对设备”（小米叫“输入配对码配对设备”），窗口别关，下拉展开 Freehands 的通知，填入 6 位码。",
    ) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val text = message.ifEmpty { if (on) "" else pairing }
        if (text.isNotEmpty()) Text(text, color = MaterialTheme.colorScheme.primary)
        if (on) OutlinedButton({ ShellLink.shutdown() }) { Text("关闭增强权限") }
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (AdbLink.paired(context)) Button({
                busy = true
                scope.launch {
                    message = withContext(Dispatchers.IO) { AdbLink.restore(context) }.orEmpty()
                    busy = false
                }
            }, enabled = !busy) { Text("恢复") }
            FilledTonalButton({ message = ""; notify.launch(android.Manifest.permission.POST_NOTIFICATIONS) }, enabled = !busy) { Text("开始配对") }
        }
    }
}

@Composable
private fun GrantsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val results = remember { mutableStateListOf<Pair<ShellGrant, String>>() }
    fun grant(items: List<ShellGrant>) = scope.launch {
        for (item in items) {
            val answer = withContext(Dispatchers.IO) {
                runCatching { ShellLink.service.value?.grant(item.name) ?: "增强权限已断开" }.getOrElse { it.message ?: "失败" }
            }
            results.removeAll { it.first == item }
            results += item to answer
        }
    }
    Section("补齐其他权限", "逐项开启，或一次全部开启。之后都能在系统设置里关掉。") {
        for (item in ShellGrant.here) Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(item.title)
                val answer = results.firstOrNull { it.first == item }?.second
                Text(
                    if (answer.isNullOrEmpty()) item.why else "没有成功：$answer",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val done = Granted.has(context, item) || results.any { it.first == item && it.second.isEmpty() }
            TextButton({ grant(listOf(item)) }, enabled = !done) { Text(if (done) "已开启" else "开启") }
        }
        val missing = ShellGrant.here.filterNot { Granted.has(context, it) || results.any { r -> r.first == it && r.second.isEmpty() } }
        if (missing.isNotEmpty()) Button({ grant(missing) }) { Text("全部开启") }
    }
}

@Composable
private fun CheckCard(basic: Boolean, enhanced: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val steps = remember { mutableStateListOf<String>() }
    var running by remember { mutableStateOf(false) }
    Section("自检", "操作“Freehands 靶子”应用，并以它实际收到的内容为准。需要先装好靶子，并开启无障碍。") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (mode in SelfCheck.Mode.entries) FilledTonalButton({
                running = true
                steps.clear()
                scope.launch(Dispatchers.IO) {
                    SelfCheck(context.applicationContext) { step ->
                        scope.launch { steps += "${if (step.ok) "✓" else "✗"} ${step.name}  ${step.ms} ms  ${step.detail}" }
                    }.run(mode)
                    withContext(Dispatchers.Main) { running = false }
                }
            }, enabled = !running && basic && (enhanced || mode == SelfCheck.Mode.BASIC)) { Text(mode.title) }
        }
        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
        steps.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun TryCard() {
    val scope = rememberCoroutineScope()
    var line by remember { mutableStateOf("open \"设置\"") }
    var result by remember { mutableStateOf<Outcome?>(null) }
    val stopped by Hands.lastStop.collectAsState()
    Section("试一条命令", "例如 open \"设置\"、tap \"网络\"、scroll down、type \"你好\"、press back") {
        OutlinedTextField(line, { line = it }, Modifier.fillMaxWidth(), singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // Written by the user, so nothing to announce.
            Button({ scope.launch { result = withContext(Dispatchers.IO) { Hands.run(line, confirmed = true) } } }) { Text("执行") }
            OutlinedButton({ Hands.stop("应用里的停止按钮") }) { Text("停止") }
        }
        result?.let { Text(if (it.ok) "完成（${it.via}）${it.detail}" else "没有执行：${it.detail}") }
        stopped?.let { Text("上次停止：$it", style = MaterialTheme.typography.bodySmall) }
    }
    Spacer(Modifier.height(24.dp))
}
