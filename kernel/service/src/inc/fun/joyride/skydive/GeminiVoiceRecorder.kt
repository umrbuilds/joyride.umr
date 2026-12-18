package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Records a short 16 kHz mono WAV clip from the microphone for Gemini transcription. */
internal class GeminiVoiceRecorder {
    private val sampleRate = 16_000
    private val maxBytes = sampleRate * 2 * 15 // 15 seconds max
    @Volatile private var recording = false
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (recording) return false
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufSize = maxOf(minBuf, 4096)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return false
        }
        pcm.reset()
        recorder = rec
        recording = true
        rec.startRecording()
        thread = Thread({
            val chunk = ByteArray(2048)
            while (recording && pcm.size() < maxBytes) {
                val read = rec.read(chunk, 0, chunk.size)
                if (read > 0) pcm.write(chunk, 0, read)
                else if (read < 0) break
            }
        }, "Joyride-VoiceRec").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop(): ByteArray {
        recording = false
        thread?.join(600)
        thread = null
        val rec = recorder
        recorder = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        val audio = pcm.toByteArray()
        return wrapWav(audio, sampleRate)
    }

    private fun wrapWav(pcmData: ByteArray, rate: Int): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = rate * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort()) // PCM
            putShort(1.toShort()) // Mono
            putInt(rate)
            putInt(byteRate)
            putShort(2.toShort())
            putShort(16.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()
        return header + pcmData
    }
}
