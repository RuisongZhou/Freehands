package dev.freehands.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.os.SystemClock
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One WebRTC connection: the voice goes up, a voice and events come back. */
class Peer(private val context: Context, private val heard: (ShortArray, Int, Boolean) -> Unit, private val event: (JSONObject) -> Unit, private val lost: (String) -> Unit) {
    /** While muted, silence is sent: the service needs an unbroken audio stream. */
    @Volatile var muted = true
    /** Sound sent in place of the microphone, for tests. */
    val instead = ConcurrentLinkedQueue<ShortArray>()
    @Volatile private var speakingUntil = 0L
    @Volatile private var closed = false
    @Volatile private var link: PeerConnection.PeerConnectionState? = null
    private val later = android.os.Handler(android.os.Looper.getMainLooper())

    // RETIRED-VIDEO private val egl = EglBase.create()
    private val audio: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private val connection: PeerConnection
    // RETIRED-VIDEO private val video: org.webrtc.VideoSource
    private val microphone: org.webrtc.AudioSource
    private val ours: DataChannel
    @Volatile private var theirs: DataChannel? = null
    private val gathered = CountDownLatch(1)

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        audio = JavaAudioDeviceModule.builder(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioBufferCallback { buffer, format, channels, rate, bytes, time -> captured(buffer, format, channels, rate, bytes); time }
            .setPlaybackSamplesReadyCallback { samples ->
                if (samples.data.indices.step(64).any { it % 2 == 0 && kotlin.math.abs(samples.data[it + 1].toInt()) > 2 }) speakingUntil = SystemClock.uptimeMillis() + 300
            }
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(audio)
            // RETIRED-VIDEO .setVideoEncoderFactory(ScreenEncoders(egl.eglBaseContext))
            // RETIRED-VIDEO .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        connection = factory.createPeerConnection(config, Observer())!!
        microphone = factory.createAudioSource(MediaConstraints())
        connection.addTrack(factory.createAudioTrack("voice", microphone), listOf("phone"))
        /* RETIRED-VIDEO
        video = factory.createVideoSource(true)
        connection.addTransceiver(
            factory.createVideoTrack("screen", video),
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("phone")),
        ).sender.apply {
            parameters = parameters.apply {
                degradationPreference = org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                encodings.forEach { it.minBitrateBps = 600_000; it.maxBitrateBps = 2_500_000 }
            }
        }
        */
        ours = connection.createDataChannel(Qwen.CHANNEL, DataChannel.Init().apply { ordered = true }).also(::listen)
    }

    // RETIRED-VIDEO for ScreenFeed: val eglContext: EglBase.Context get() = egl.eglBaseContext
    // RETIRED-VIDEO for ScreenFeed: val screen: CapturerObserver get() = video.capturerObserver

    /** Blocking. Null when connected, else why not. */
    fun connect(key: String): String? {
        val offer = CompletableFuture<SessionDescription>()
        connection.createOffer(Sdp({ offer.complete(it) }, { offer.completeExceptionally(Exception(it)) }), MediaConstraints())
        val mine = offer.get(10, TimeUnit.SECONDS)
        await { connection.setLocalDescription(it, mine) }
        gathered.await(3, TimeUnit.SECONDS)
        val http = URL(Qwen.URL).openConnection() as HttpURLConnection
        val answer = try {
            http.requestMethod = "POST"
            http.connectTimeout = 10_000
            http.readTimeout = 15_000
            http.doOutput = true
            http.instanceFollowRedirects = false  // the key goes to this address only
            http.setRequestProperty("Authorization", "Bearer $key")
            http.setRequestProperty("Content-Type", "application/sdp")
            http.outputStream.use { it.write(connection.localDescription.description.toByteArray()) }
            when (val code = http.responseCode) {
                200 -> http.inputStream.bufferedReader().readText()
                401, 403 -> return "密钥不对，或没有开通这个模型"
                429 -> return "请求太频繁或额度用完了"
                else -> return "服务拒绝了连接（$code）${http.errorStream?.bufferedReader()?.readText().orEmpty().take(160)}"
            }
        } finally {
            http.disconnect()
        }
        await { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        return null
    }

    fun send(message: JSONObject): Boolean {
        val channel = ours.takeIf { it.state() == DataChannel.State.OPEN } ?: theirs ?: return false
        return channel.send(DataChannel.Buffer(ByteBuffer.wrap(message.toString().toByteArray()), false))
    }

    fun quiet(on: Boolean) = audio.setSpeakerMute(on)

    /** What WebRTC counts for one direction: "inbound-rtp" of "audio", for example. */
    fun stats(type: String, kind: String): Map<String, Any> {
        val answer = CompletableFuture<Map<String, Any>>()
        connection.getStats { report -> answer.complete(report.statsMap.values.firstOrNull { it.type == type && it.members["kind"] == kind }?.members.orEmpty()) }
        return runCatching { answer.get(2, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
    }

    fun close() {
        if (closed) return
        closed = true
        connection.dispose()
        // RETIRED-VIDEO video.dispose()
        microphone.dispose()
        factory.dispose()
        audio.release()
        // RETIRED-VIDEO egl.release()
    }

    /** Runs on the recording thread, before anything is sent. */
    private fun captured(buffer: ByteBuffer, format: Int, channels: Int, rate: Int, bytes: Int) {
        if (format != AudioFormat.ENCODING_PCM_16BIT) return
        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { position(0); limit(bytes) }.asShortBuffer()
        val frames = view.remaining() / channels
        val samples = ShortArray(frames)
        val test = instead.poll()
        for (i in 0 until frames) samples[i] = when {
            test != null -> test.getOrElse(i * test.size / frames) { 0 }  // one 10 ms block, whatever its rate
            muted -> 0
            else -> view.get(i * channels)
        }
        if (test != null || muted) for (i in 0 until frames) for (c in 0 until channels) view.put(i * channels + c, samples[i])
        heard(samples, rate, test == null && SystemClock.uptimeMillis() < speakingUntil)
    }

    private fun listen(channel: DataChannel) = channel.registerObserver(object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) = Unit
        override fun onStateChange() {
            if (channel === theirs && channel.state() == DataChannel.State.CLOSED && !closed) lost("连接被关闭")
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
            runCatching { JSONObject(String(bytes)) }.getOrNull()?.let(event)
        }
    })

    private fun await(step: (SdpObserver) -> Unit) {
        val done = CompletableFuture<Unit>()
        step(Sdp({ done.complete(Unit) }, { done.completeExceptionally(Exception(it)) }))
        done.get(10, TimeUnit.SECONDS)
    }

    private class Sdp(private val ok: (SessionDescription?) -> Unit, private val failed: (String) -> Unit) : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription?) = ok(description)
        override fun onSetSuccess() = ok(null)
        override fun onCreateFailure(error: String?) = failed(error.orEmpty())
        override fun onSetFailure(error: String?) = failed(error.orEmpty())
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {
            link = state
            if (closed) return
            if (state == PeerConnection.PeerConnectionState.FAILED) lost("网络断开")
            // It may still come back by itself, for example when Wi-Fi hands over.
            if (state == PeerConnection.PeerConnectionState.DISCONNECTED) later.postDelayed({
                if (!closed && link == PeerConnection.PeerConnectionState.DISCONNECTED) lost("网络断开")
            }, 4000)
        }
        override fun onDataChannel(channel: DataChannel) { theirs = channel; listen(channel) }
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onRenegotiationNeeded() = Unit
    }
}
