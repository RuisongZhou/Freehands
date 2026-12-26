package dev.freehands.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * Qwen-Omni-Realtime over WebRTC: it hears the user, and reads the answer out
 * when that is wanted. What to do on the phone is asked of [Driver].
 *
 * Seen with the live service on 2026-12-25, some of it not in its documents:
 * - Manual turns (`turn_detection` null, then commit) work over WebRTC. A
 *   commit alone, without response.create, is written down all the same.
 * - A session that committed by hand cannot go back to server_vad.
 * - It takes about one picture a second from a video, the first that comes, and
 *   sees it only at a commit. So a look after a step cost most of a second.
 * - The service answers on a data channel of its own, `txt`.
 */
object Qwen {
    const val MODEL = "qwen3.8-omni-flash-realtime"
    const val URL = "https://cn-beijing.maas.qianwenaiapi.com/api/v1/webrtc/realtime?model=$MODEL"
    const val CHANNEL = "oai-events"

    fun session(speak: Boolean): JSONObject = JSONObject().put("type", "session.update").put(
        "session",
        JSONObject()
            .put("modalities", JSONArray(if (speak) listOf("text", "audio") else listOf("text")))
            .put("voice", "Tina")
            .put("instructions", "你是手机助手的声音。收到一段文字，就用自然的语气把它原样念出来。不增加，不删减，不回答它，也不评论它。")
            .put("turn_detection", JSONObject.NULL)
            .put("temperature", 0.2)
            .put("input_audio_transcription", JSONObject().put("model", "qwen3-asr-flash-realtime")),
    )

    fun commit() = JSONObject().put("type", "input_audio_buffer.commit")
    fun clear() = JSONObject().put("type", "input_audio_buffer.clear")
    fun respond() = JSONObject().put("type", "response.create")
    fun cancel() = JSONObject().put("type", "response.cancel")

    fun text(text: String) = JSONObject().put("type", "conversation.item.create").put(
        "item",
        JSONObject().put("type", "message").put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", text))),
    )

    /** CNY for one response's usage, at the list price of 2026-12-25. */
    fun cost(usage: JSONObject): Double {
        val input = usage.optJSONObject("input_tokens_details") ?: JSONObject()
        val output = usage.optJSONObject("output_tokens_details") ?: JSONObject()
        val audioIn = input.optInt("audio_tokens")
        val audioOut = output.optInt("audio_tokens")
        return ((usage.optInt("input_tokens") - audioIn) * 1.5 + audioIn * 6.0 +
            (usage.optInt("output_tokens") - audioOut) * 4.5 + audioOut * 12.0) / 1_000_000
    }
}
