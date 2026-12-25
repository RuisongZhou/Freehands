package dev.freehands.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.freehands.control.Hands
import dev.freehands.live.LiveKey
import dev.freehands.live.LiveService
import dev.freehands.live.LiveSession
import dev.freehands.live.LiveState

@Composable
internal fun LiveCard(enhanced: Boolean) {
    val context = LocalContext.current
    val state by LiveSession.state.collectAsState()
    val microphone by LiveSession.microphone.collectAsState()
    val lines by LiveSession.lines.collectAsState()
    val spent by LiveSession.spent.collectAsState()
    var hasKey by remember { mutableStateOf(LiveKey.has(context)) }
    var key by remember { mutableStateOf("") }
    var speak by remember { mutableStateOf(true) }
    var text by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) problem = "实时模式需要麦克风权限。开始后麦克风默认是关的"
        else { problem = ""; LiveService.start(context, speak) }
    }
    Section(
        "实时模式", "说一句或打一句，Qwen 看着屏幕替你操作。处理期间，屏幕画面和控件文字会发给阿里云；麦克风打开后，声音也会一直发送。",
    ) {
        if (!hasKey) {
            OutlinedTextField(
                key, { key = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("阿里云百炼 API Key") },
                visualTransformation = PasswordVisualTransformation(),
            )
            Button({ LiveKey.save(context, key); key = ""; hasKey = LiveKey.has(context) }, enabled = key.isNotBlank()) { Text("保存在这台手机") }
            return@Section
        }
        if (state == LiveState.OFF) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("用语音回答", Modifier.weight(1f))
                Switch(speak, { speak = it })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button({ permission.launch(Manifest.permission.RECORD_AUDIO) }, enabled = enhanced) { Text("开始") }
                TextButton({ LiveKey.clear(context); hasKey = false }) { Text("删除 API Key") }
            }
            if (!enhanced) Text("需要先开启增强权限", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(state.title, color = MaterialTheme.colorScheme.primary)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("麦克风", Modifier.weight(1f))
                Switch(microphone, { LiveSession.listen(it) })
            }
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("要做什么") })
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton({ LiveSession.send(text.trim()); text = "" }, enabled = text.isNotBlank() && state != LiveState.CONNECTING) { Text("发送") }
                OutlinedButton({ Hands.stop("应用里的停止按钮") }) { Text("停止") }
            }
        }
        if (problem.isNotEmpty()) Text(problem)
        lines.takeLast(8).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (spent > 0) Text("这次大约花了 ¥%.3f".format(spent), style = MaterialTheme.typography.bodySmall)
    }
}
