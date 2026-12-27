package dev.freehands.control

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import org.json.JSONObject
import java.util.Calendar

/**
 * What every Android phone can be asked for directly, through the system's own
 * public intents: no app has to offer it, and it needs no helper. They are
 * offered to the model beside the functions of apps, and look the same to it.
 */
object Direct {
    const val SYSTEM = "android"

    private val PAGES = linkedMapOf(
        "display" to "android.settings.DISPLAY_SETTINGS", "text_size" to "android.settings.TEXT_READING_SETTINGS", "dark" to "android.settings.DARK_THEME_SETTINGS",
        "sound" to "android.settings.SOUND_SETTINGS", "notifications" to "android.settings.NOTIFICATION_SETTINGS", "do_not_disturb" to "android.settings.ZEN_MODE_SETTINGS",
        "bluetooth" to "android.settings.BLUETOOTH_SETTINGS", "wifi" to "android.settings.WIFI_SETTINGS", "mobile_data" to "android.settings.NETWORK_OPERATOR_SETTINGS",
        "network" to "android.settings.WIRELESS_SETTINGS", "airplane" to "android.settings.AIRPLANE_MODE_SETTINGS", "nfc" to "android.settings.NFC_SETTINGS", "vpn" to "android.settings.VPN_SETTINGS",
        "battery" to "android.intent.action.POWER_USAGE_SUMMARY", "battery_saver" to "android.settings.BATTERY_SAVER_SETTINGS", "storage" to "android.settings.INTERNAL_STORAGE_SETTINGS",
        "apps" to "android.settings.MANAGE_APPLICATIONS_SETTINGS", "location" to "android.settings.LOCATION_SOURCE_SETTINGS", "security" to "android.settings.SECURITY_SETTINGS", "privacy" to "android.settings.PRIVACY_SETTINGS",
        "date" to "android.settings.DATE_SETTINGS", "language" to "android.settings.LOCALE_SETTINGS", "keyboard" to "android.settings.INPUT_METHOD_SETTINGS", "accessibility" to "android.settings.ACCESSIBILITY_SETTINGS",
        "about" to "android.settings.DEVICE_INFO_SETTINGS", "main" to "android.settings.SETTINGS",
    )
    private val STREAMS = linkedMapOf("media" to AudioManager.STREAM_MUSIC, "alarm" to AudioManager.STREAM_ALARM, "ring" to AudioManager.STREAM_RING, "call" to AudioManager.STREAM_VOICE_CALL)

    private fun of(name: String, about: String, vararg parameters: String) = Functions.Function("安卓系统", SYSTEM, name, name, about, parameters.toList())

    val all = listOf(
        of("set_alarm", "设一个新闹钟。直接设好，不用再操作屏幕。", "hour（整数，必填）：0～23", "minute（整数，必填）：0～59", "label（文字）", "days（列表，每一项是整数）：每周重复，1 是星期日，2 是星期一，7 是星期六"),
        of("set_timer", "开始一个倒计时。直接开始，不用再操作屏幕。", "seconds（整数，必填）", "label（文字）"),
        of("set_volume", "调音量。直接调好。", "which（文字，必填）：可选 ${STREAMS.keys.joinToString("/")}", "percent（整数，必填）：0～100"),
        of("flashlight", "开关手电筒。", "on（true/false，必填）"),
        of("open_settings", "直接打开系统设置里的某一页，改设置、查手机信息用。打开以后，在那一页上接着操作屏幕。", "page（文字，必填）：可选 ${PAGES.keys.joinToString("/")}"),
        of("write_message", "写短信：打开短信应用，收件人和内容都已经填好。打开以后还要在屏幕上点发送。", "number（文字，必填）：电话号码", "text（文字，必填）"),
        of("new_contact", "新建联系人：打开通讯录，姓名和电话都已经填好。打开以后还要在屏幕上点保存。", "name（文字，必填）", "phone（文字）"),
        of("dial", "打电话：打开拨号盘，号码已经填好。打开以后还要在屏幕上点拨打。", "number（文字，必填）"),
        of("find_place", "在地图应用里查一个地点，要看路线、导航也从这里开始。打开以后在屏幕上接着操作。", "place（文字，必填）"),
    )

    /** What it says, or an exception with the reason. `from` may start activities while Freehands is not in front; `arrived` waits for the new page. */
    fun run(from: Context, name: String, parameters: JSONObject, arrived: () -> Boolean): String {
        fun start(intent: Intent) = from.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        fun text(key: String) = parameters.optString(key).ifEmpty { error("缺少 $key") }
        fun number(key: String) = if (parameters.has(key)) parameters.getInt(key) else error("缺少 $key")
        when (name) {
            "set_alarm" -> {
                val (hour, minute) = number("hour") to number("minute")
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                parameters.optString("label").takeIf { it.isNotEmpty() }?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                parameters.optJSONArray("days")?.takeIf { it.length() > 0 }?.let { days -> intent.putExtra(AlarmClock.EXTRA_DAYS, ArrayList((0 until days.length()).map(days::getInt))) }
                from.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                val alarms = from.getSystemService(AlarmManager::class.java)
                val until = SystemClock.uptimeMillis() + 1500
                while (SystemClock.uptimeMillis() < until) {
                    val next = alarms.nextAlarmClock?.let { Calendar.getInstance().apply { timeInMillis = it.triggerTime } }
                    if (next != null && next.get(Calendar.HOUR_OF_DAY) == hour && next.get(Calendar.MINUTE) == minute) return "闹钟已经设好，系统的下一个闹钟就是 %d:%02d".format(hour, minute)
                    SystemClock.sleep(50)
                }
                return "已交给时钟应用：%d:%02d。它没有报告结果，下一个响的是别的闹钟".format(hour, minute)
            }
            "set_timer" -> {
                from.startActivity(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, number("seconds")).putExtra(AlarmClock.EXTRA_MESSAGE, parameters.optString("label")).putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return "倒计时已交给时钟应用"
            }
            "set_volume" -> {
                val stream = STREAMS[text("which")] ?: error("which 只能是 ${STREAMS.keys.joinToString("/")}")
                val audio = from.getSystemService(AudioManager::class.java)
                val (least, most) = audio.getStreamMinVolume(stream) to audio.getStreamMaxVolume(stream)
                audio.setStreamVolume(stream, (least + (most - least) * number("percent").coerceIn(0, 100) / 100f).let(Math::round), 0)
                return "现在是 ${audio.getStreamVolume(stream)}，最大是 $most"
            }
            "flashlight" -> {
                val cameras = from.getSystemService(CameraManager::class.java)
                val one = cameras.cameraIdList.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: error("这台手机没有闪光灯")
                cameras.setTorchMode(one, parameters.getBoolean("on"))
                return if (parameters.getBoolean("on")) "手电筒已打开" else "手电筒已关闭"
            }
            "open_settings" -> start(Intent(PAGES[text("page")] ?: error("page 只能是 ${PAGES.keys.joinToString("/")}")))
            "write_message" -> start(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", text("number"), null)).putExtra("sms_body", text("text")))
            "new_contact" -> start(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).putExtra(ContactsContract.Intents.Insert.NAME, text("name")).putExtra(ContactsContract.Intents.Insert.PHONE, parameters.optString("phone")))
            "dial" -> start(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", text("number"), null)))
            "find_place" -> start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(text("place"))}")))
            else -> error("没有这个功能")
        }
        return if (arrived()) "已经打开，接着在屏幕上操作" else "已经交给系统，但还没看到新的一页"
    }
}
