package org.webrtc

import android.media.MediaCodecInfo
import android.media.MediaCodecList

/**
 * WebRTC's encoders, plus Android's own software H.264 where a device has no
 * hardware one (the emulators, for example): Qwen takes nothing but H.264.
 * In this package because the encoder class is not public.
 *
 * Retired: see [dev.freehands.live.Recording].
 */
@Deprecated("Not used now: the model gets the list of controls and single screenshots, no video. See RETIRED-VIDEO in the code.")
class ScreenEncoders(private val egl: EglBase.Context) : VideoEncoderFactory {
    private val usual = DefaultVideoEncoderFactory(egl, true, true)
    private val software: MediaCodecInfo? =
        if (usual.supportedCodecs.any { it.name == H264 }) null
        else MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.isEncoder && !it.isAlias && MIME in it.supportedTypes }

    override fun getSupportedCodecs(): Array<VideoCodecInfo> =
        usual.supportedCodecs + if (software == null) emptyArray() else arrayOf(VideoCodecInfo(H264, H264Utils.getDefaultH264Params(false), emptyList()))

    override fun createEncoder(info: VideoCodecInfo): VideoEncoder? {
        if (software == null || info.name != H264) return usual.createEncoder(info)
        val colors = software.getCapabilitiesForType(MIME)
        return HardwareVideoEncoder(
            MediaCodecWrapperFactoryImpl(), software.name, VideoCodecMimeType.H264,
            MediaCodecUtils.selectColorFormat(MediaCodecUtils.TEXTURE_COLOR_FORMATS, colors),
            MediaCodecUtils.selectColorFormat(MediaCodecUtils.ENCODER_COLOR_FORMATS, colors),
            info.params, KEY_FRAME_S, 0, BaseBitrateAdjuster(), egl as? EglBase14.Context,
        )
    }

    private companion object {
        const val H264 = "H264"
        const val MIME = "video/avc"
        const val KEY_FRAME_S = 10
    }
}
