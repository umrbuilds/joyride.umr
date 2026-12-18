package inc.`fun`.joyride.skydive

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** STIME v3 user_data_unregistered SEI, inserted before the first coded slice.
 * The peer echoes this NTP millisecond to identify the picture it acted on. */
internal object SkydiveFrames {
    private val header = "0528768bb58b6d65473fa68d5354494d4503".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // Start code, NAL header, escaped 42-byte payload and trailing bits.
    const val HEADROOM = 72

    private fun sliceOffset(sample: ByteBuffer): Int? {
        val cut = (0 until sample.limit() - 3).firstOrNull { i ->
            sample.get(i).toInt() == 0 && sample.get(i + 1).toInt() == 0 && sample.get(i + 2).toInt() == 1 &&
                (sample.get(i + 3).toInt() and 31) in 1..5
        } ?: return null
        return if (cut > 0 && sample.get(cut - 1).toInt() == 0) cut - 1 else cut
    }

    fun hasSlice(input: ByteBuffer): Boolean = sliceOffset(input.slice()) != null

    fun timedSample(input: ByteBuffer, ms: Long, elapsedUs: Long,
                    out: ByteBuffer = ByteBuffer.allocateDirect(input.remaining() + HEADROOM)): ByteBuffer {
        val sample = input.slice()
        val at = sliceOffset(sample) ?: error("Missing H.264 slice")
        val fraction = (((ms % 1000) shl 32) + 999) / 1000
        val payload = ByteBuffer.allocate(42).put(header).putInt((ms / 1000).toInt())
            .putInt(fraction.toInt()).putLong(elapsedUs).putLong(Long.MIN_VALUE).array()
        out.clear()
        out.put(sample.duplicate().apply { limit(at) }).putInt(1).put(6)
        var zeros = 0
        for (b in payload) {
            if (zeros == 2 && (b.toInt() and 255) <= 3) { out.put(3); zeros = 0 }
            out.put(b)
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        out.put(0x80.toByte()).put(sample.apply { position(at) })
        // JNI sees the entire buffer capacity, so never expose a larger frame's tail.
        out.flip()
        return out.slice()
    }
}

private object MediaCodecH264 {
    const val MIME = "video/avc"

    fun candidates(): List<MediaCodecInfo> {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
        }
        val hw = all.filterNot { isSoftware(it.name) }
        val sw = all.filter { isSoftware(it.name) }
        return hw + sw
    }

    private fun isSoftware(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.contains(".sw")
    }

    fun codecInfo(): VideoCodecInfo = VideoCodecInfo(
        "H264",
        mapOf(
            "level-asymmetry-allowed" to "1",
            "packetization-mode" to "1",
            "profile-level-id" to "42e01f",
        ),
        emptyList(),
    )

    fun alignment(): Pair<Int, Int> {
        val info = candidates().firstOrNull() ?: return 2 to 2
        val caps = runCatching { info.getCapabilitiesForType(MIME).videoCapabilities }.getOrNull() ?: return 2 to 2
        return maxOf(2, caps.widthAlignment) to maxOf(2, caps.heightAlignment)
    }
}

/** Direct MediaCodec H.264 encoder for chipsets (e.g. Unisoc/Spreadtrum) omitted from WebRTC's hardware allowlist. */
private class MediaCodecH264Encoder : VideoEncoder {
    private var codec: MediaCodec? = null
    private var callback: VideoEncoder.Callback? = null
    private var width = 0
    private var height = 0
    private var fps = SkydiveVideo.MAX_FPS
    private var bitrateBps = 1_500_000
    private var colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    private var outputThread: Thread? = null
    @Volatile private var running = false
    private var lastPtsUs = -1L
    private var configBytes: ByteArray? = null
    private val timestamps = HashMap<Long, Long>()

    override fun initEncode(settings: VideoEncoder.Settings, encodeCallback: VideoEncoder.Callback): VideoCodecStatus {
        release()
        width = settings.width
        height = settings.height
        fps = settings.maxFramerate.coerceIn(1, SkydiveVideo.MAX_FPS)
        bitrateBps = ((settings.startBitrate.takeIf { it > 0 } ?: 1000) * 1000).coerceIn(250_000, 2_000_000)
        callback = encodeCallback
        configBytes = null
        synchronized(timestamps) { timestamps.clear() }
        lastPtsUs = -1L

        for (info in MediaCodecH264.candidates()) {
            val caps = runCatching { info.getCapabilitiesForType(MediaCodecH264.MIME) }.getOrNull() ?: continue
            val pickedFormat = pickColorFormat(caps.colorFormats) ?: continue
            var candidate: MediaCodec? = null
            try {
                candidate = MediaCodec.createByCodecName(info.name)
                val format = MediaFormat.createVideoFormat(MediaCodecH264.MIME, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, pickedFormat)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                    val encCaps = caps.encoderCapabilities
                    if (encCaps != null && encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    }
                }
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate.start()
                codec = candidate
                colorFormat = pickedFormat
                running = true
                outputThread = Thread({ drainOutputs(candidate, encodeCallback) }, "Skydive-H264-out").apply {
                    isDaemon = true
                    start()
                }
                Log.i("Joyride", "Using AVC encoder ${info.name} ${width}x$height")
                return VideoCodecStatus.OK
            } catch (e: Exception) {
                Log.w("Joyride", "AVC encoder ${info.name} failed at ${width}x$height", e)
                runCatching { candidate?.stop() }
                runCatching { candidate?.release() }
            }
        }
        return VideoCodecStatus.ERROR
    }

    private fun pickColorFormat(formats: IntArray): Int? {
        val preferred = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
        )
        return preferred.firstOrNull { target -> formats.any { it == target } }
    }

    override fun encode(frame: VideoFrame, encodeInfo: VideoEncoder.EncodeInfo): VideoCodecStatus {
        val activeCodec = codec ?: return VideoCodecStatus.UNINITIALIZED
        if (!running) return VideoCodecStatus.UNINITIALIZED
        if (encodeInfo.frameTypes?.any { it == EncodedImage.FrameType.VideoFrameKey } == true) {
            runCatching {
                activeCodec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
        }
        val index = try {
            activeCodec.dequeueInputBuffer(10_000L)
        } catch (_: IllegalStateException) {
            return VideoCodecStatus.ERROR
        }
        if (index < 0) return VideoCodecStatus.NO_OUTPUT

        val i420 = frame.buffer.toI420() ?: return VideoCodecStatus.ERROR
        val queueSize: Int
        try {
            val image = runCatching { activeCodec.getInputImage(index) }.getOrNull()
            if (image != null) {
                queueSize = try {
                    writeImagePlanes(image, i420)
                    width * height * 3 / 2
                } finally {
                    image.close()
                }
            } else {
                val buf = activeCodec.getInputBuffer(index) ?: run {
                    runCatching { activeCodec.queueInputBuffer(index, 0, 0, 0, 0) }
                    return VideoCodecStatus.ERROR
                }
                queueSize = writeRawBuffer(buf, i420)
            }
        } catch (_: Exception) {
            runCatching { activeCodec.queueInputBuffer(index, 0, 0, 0, 0) }
            return VideoCodecStatus.ERROR
        } finally {
            i420.release()
        }

        val rawPts = frame.timestampNs / 1000L
        val ptsUs = if (rawPts > lastPtsUs) rawPts else lastPtsUs + 1L
        lastPtsUs = ptsUs
        synchronized(timestamps) {
            if (timestamps.size > 128) timestamps.clear()
            timestamps[ptsUs] = frame.timestampNs
        }
        return try {
            activeCodec.queueInputBuffer(index, 0, queueSize, ptsUs, 0)
            VideoCodecStatus.OK
        } catch (_: IllegalStateException) {
            VideoCodecStatus.ERROR
        }
    }

    private fun writeImagePlanes(image: android.media.Image, i420: VideoFrame.I420Buffer) {
        val planes = image.planes
        copyPlaneToImage(i420.dataY, i420.strideY, i420.width, i420.height, planes[0])
        val chromaW = (i420.width + 1) / 2
        val chromaH = (i420.height + 1) / 2
        copyPlaneToImage(i420.dataU, i420.strideU, chromaW, chromaH, planes[1])
        copyPlaneToImage(i420.dataV, i420.strideV, chromaW, chromaH, planes[2])
    }

    private fun copyPlaneToImage(src: ByteBuffer, srcStride: Int, w: Int, h: Int, dstPlane: android.media.Image.Plane) {
        val dst = dstPlane.buffer
        val dstRowStride = dstPlane.rowStride
        val dstPixelStride = dstPlane.pixelStride
        val read = src.duplicate()
        for (row in 0 until h) {
            val srcStart = row * srcStride
            val dstStart = row * dstRowStride
            if (dstPixelStride == 1) {
                read.position(srcStart)
                read.limit(srcStart + w)
                dst.position(dstStart)
                dst.put(read)
                read.limit(read.capacity())
            } else {
                for (col in 0 until w) {
                    dst.put(dstStart + col * dstPixelStride, read.get(srcStart + col))
                }
            }
        }
    }

    private fun writeRawBuffer(buf: ByteBuffer, i420: VideoFrame.I420Buffer): Int {
        buf.clear()
        val w = i420.width
        val h = i420.height
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        copyPlaneLinear(i420.dataY, i420.strideY, w, h, buf)
        if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
            val u = i420.dataU.duplicate()
            val v = i420.dataV.duplicate()
            for (row in 0 until ch) {
                val uOff = row * i420.strideU
                val vOff = row * i420.strideV
                for (col in 0 until cw) {
                    buf.put(u.get(uOff + col))
                    buf.put(v.get(vOff + col))
                }
            }
        } else {
            copyPlaneLinear(i420.dataU, i420.strideU, cw, ch, buf)
            copyPlaneLinear(i420.dataV, i420.strideV, cw, ch, buf)
        }
        return buf.position()
    }

    private fun copyPlaneLinear(src: ByteBuffer, srcStride: Int, w: Int, h: Int, dst: ByteBuffer) {
        val read = src.duplicate()
        for (row in 0 until h) {
            val start = row * srcStride
            read.position(start)
            read.limit(start + w)
            dst.put(read)
            read.limit(read.capacity())
        }
    }

    private fun drainOutputs(activeCodec: MediaCodec, encodeCallback: VideoEncoder.Callback) {
        val info = MediaCodec.BufferInfo()
        val codecInfo = VideoEncoder.CodecSpecificInfoH264()
        while (running) {
            val index = try {
                activeCodec.dequeueOutputBuffer(info, 50_000L)
            } catch (_: IllegalStateException) {
                break
            }
            if (index < 0) continue
            try {
                if (info.size <= 0) continue
                val output = activeCodec.getOutputBuffer(index) ?: continue
                output.position(info.offset)
                output.limit(info.offset + info.size)
                val bytes = ByteArray(info.size)
                output.get(bytes)

                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 && !SkydiveFrames.hasSlice(ByteBuffer.wrap(bytes))) {
                    configBytes = bytes
                    continue
                }

                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                val config = configBytes
                val direct = if (isKey && config != null && !startsWithSps(bytes)) {
                    ByteBuffer.allocateDirect(config.size + bytes.size).apply {
                        put(config)
                        put(bytes)
                        flip()
                    }
                } else {
                    ByteBuffer.allocateDirect(bytes.size).apply {
                        put(bytes)
                        flip()
                    }
                }

                val captureNs = synchronized(timestamps) { timestamps.remove(info.presentationTimeUs) }
                    ?: (info.presentationTimeUs * 1000L)
                val encoded = EncodedImage.builder()
                    .setBuffer(direct, null)
                    .setEncodedWidth(width)
                    .setEncodedHeight(height)
                    .setCaptureTimeNs(captureNs)
                    .setRotation(0)
                    .setFrameType(if (isKey) EncodedImage.FrameType.VideoFrameKey else EncodedImage.FrameType.VideoFrameDelta)
                    .createEncodedImage()
                try {
                    encodeCallback.onEncodedFrame(encoded, codecInfo)
                } finally {
                    encoded.release()
                }
            } finally {
                runCatching { activeCodec.releaseOutputBuffer(index, false) }
            }
        }
    }

    private fun startsWithSps(bytes: ByteArray): Boolean {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1 &&
                (bytes[i + 3].toInt() and 31) == 7) return true
        }
        return false
    }

    override fun release(): VideoCodecStatus {
        running = false
        outputThread?.join(500)
        outputThread = null
        val activeCodec = codec
        codec = null
        if (activeCodec != null) {
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
        }
        return VideoCodecStatus.OK
    }

    override fun setRateAllocation(allocation: VideoEncoder.BitrateAllocation, framerate: Int): VideoCodecStatus {
        val activeCodec = codec ?: return VideoCodecStatus.UNINITIALIZED
        val target = allocation.sum.coerceIn(250_000, 2_000_000)
        if (target != bitrateBps) {
            bitrateBps = target
            runCatching {
                activeCodec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target) })
            }
        }
        return VideoCodecStatus.OK
    }

    override fun getScalingSettings() = VideoEncoder.ScalingSettings.OFF
    override fun getImplementationName() = "MediaCodecH264"
}

internal class SkydiveVideo(context: EglBase.Context,
    val generation: () -> Long, val frame: (Long, Long, Int, Int) -> Unit,
    val failed: () -> Unit) : VideoEncoderFactory {
    companion object {
        const val MAX_FPS = 30

        // Keep the same pixel budget in both orientations and even H.264 dimensions.
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
            return if (width > height) longEdge to 540 else 540 to longEdge
        }

        // Align capture dimensions to the active AVC encoder's macroblock requirements (e.g. 16px on Unisoc).
        fun deviceCaptureSize(width: Int, height: Int): Pair<Int, Int> {
            val (baseW, baseH) = captureSize(width, height)
            val (alignW, alignH) = MediaCodecH264.alignment()
            if (alignW <= 2 && alignH <= 2) return baseW to baseH
            val w = maxOf(alignW, (baseW.toDouble() / alignW).roundToInt() * alignW)
            val h = maxOf(alignH, (baseH.toDouble() / alignH).roundToInt() * alignH)
            return w to h
        }

        // Desktop commands use picture coordinates. On a slow connection
        // WebRTC should shed frames before changing the screen geometry.
        fun configure(sender: RtpSender) {
            val params = sender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            params.encodings.forEach { it.maxBitrateBps = 1_500_000 }
            if (!sender.setParameters(params)) Log.w("Joyride", "Using WebRTC default rate control")
        }
    }

    private val factory = DefaultVideoEncoderFactory(context, false, false)
    private val builtInH264 = factory.supportedCodecs.filter { it.name == "H264" }.toTypedArray()
    private val start = System.nanoTime()
    private val ntp = System.currentTimeMillis() + 2_208_988_800_000L

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        if (builtInH264.isNotEmpty()) return builtInH264
        if (MediaCodecH264.candidates().isNotEmpty()) return arrayOf(MediaCodecH264.codecInfo())
        return emptyArray()
    }

    override fun createEncoder(codec: VideoCodecInfo): VideoEncoder? {
        if (codec.name != "H264") return null
        val primary = if (builtInH264.isNotEmpty()) factory.createEncoder(codec) else null
        val fallback = MediaCodecH264Encoder()
        var active: VideoEncoder = primary ?: fallback

        return object : VideoEncoder {
            // Reuse one allocation only after WebRTC releases its last reference.
            // Never block the codec if the previous frame is still in flight.
            private val spare = AtomicReference<ByteBuffer>()
            private val inputs = ConcurrentHashMap<Long, Long>()

            override fun initEncode(settings: VideoEncoder.Settings, callback: VideoEncoder.Callback): VideoCodecStatus {
                val wrappedCallback = VideoEncoder.Callback { image, info ->
                    try {
                        if (!SkydiveFrames.hasSlice(image.buffer)) {
                            callback.onEncodedFrame(image, info)
                            return@Callback
                        }
                        val elapsed = (System.nanoTime() - start) / 1000
                        val stamp = ntp + elapsed / 1000
                        val needed = image.buffer.remaining() + SkydiveFrames.HEADROOM
                        val storage = spare.getAndSet(null)?.takeIf { it.capacity() >= needed }
                            ?: ByteBuffer.allocateDirect(needed)
                        val data = SkydiveFrames.timedSample(image.buffer, stamp, elapsed, storage)
                        val timed = EncodedImage.builder().setBuffer(data) { spare.compareAndSet(null, storage) }
                            .setEncodedWidth(image.encodedWidth).setEncodedHeight(image.encodedHeight)
                            .setCaptureTimeNs(image.captureTimeNs).setRotation(image.rotation)
                            .setFrameType(image.frameType).setQp(image.qp).createEncodedImage()
                        try {
                            val epoch = inputs.remove(image.captureTimeNs / 1_000_000)
                            if (epoch != null && epoch >= 0) frame(epoch, stamp, image.encodedWidth, image.encodedHeight)
                            callback.onEncodedFrame(timed, info)
                        } finally { timed.release() }
                    } catch (_: Exception) { failed() }
                }

                val status = active.initEncode(settings, wrappedCallback)
                if (status != VideoCodecStatus.OK && active !== fallback) {
                    runCatching { active.release() }
                    active = fallback
                    return active.initEncode(settings, wrappedCallback)
                }
                return status
            }

            override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus {
                if (inputs.size > 64) inputs.clear()
                inputs[frame.timestampNs / 1_000_000] = generation()
                return active.encode(frame, info)
            }

            override fun release() = active.release()
            override fun setRateAllocation(allocation: VideoEncoder.BitrateAllocation, framerate: Int) =
                active.setRateAllocation(allocation, framerate)
            override fun getScalingSettings() = active.scalingSettings
            override fun getImplementationName() = active.implementationName
        }
    }
}
