package inc.`fun`.joyride.skydive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import inc.`fun`.joyride.GeminiBridge
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/** Drives phone screen control using MediaProjection screenshots and Gemini 4 Hydrogen steps. */
internal class GeminiScreenAgent(
    private val owner: SkydiveForeground,
    private val goal: String,
    private val permission: Intent,
    private var screenBounds: Rect,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val bridge = GeminiBridge(owner)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var captureSize = SkydiveVideo.captureSize(screenBounds.width(), screenBounds.height())
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var closed = false

    fun start() {
        tts = TextToSpeech(owner.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                ttsReady = true
            }
        }
        scope.launch {
            try {
                setupProjection()
                main.post { if (!closed) owner.connected(voice = true) }
                runLoop()
            } catch (_: CancellationException) {
                // Normal shutdown when user taps Stop.
            } catch (e: GeminiBridge.AuthExpired) {
                finish("Bridge session expired. Reconnect in Joyride.")
            } catch (e: GeminiBridge.ServerNotConfigured) {
                finish("GEMINI_API_KEY is not configured on the bridge server.")
            } catch (e: GeminiBridge.RateLimited) {
                finish("Gemini rate limit reached. Try again in a moment.")
            } catch (e: Exception) {
                Log.w("Joyride", "Gemini session failed", e)
                finish(e.message?.take(90) ?: "Gemini step failed")
            }
        }
    }

    private fun setupProjection() {
        val mgr = owner.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(Activity.RESULT_OK, permission)
            ?: error("Screen sharing permission unavailable")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = finish(null)
        }, main)
        recreateDisplay(proj)
    }

    private fun recreateDisplay(proj: MediaProjection) {
        val next = SkydiveVideo.captureSize(screenBounds.width(), screenBounds.height())
        captureSize = next
        val oldDisplay = display
        val oldReader = reader
        display = null
        reader = null
        oldDisplay?.release()
        oldReader?.close()

        val density = owner.resources.displayMetrics.densityDpi
        val newReader = ImageReader.newInstance(next.first, next.second, PixelFormat.RGBA_8888, 2)
        reader = newReader
        display = proj.createVirtualDisplay(
            "Joyride-Gemini",
            next.first,
            next.second,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            newReader.surface,
            null,
            main,
        )
    }

    fun resize(nextBounds: Rect) {
        screenBounds = Rect(nextBounds)
        val proj = projection ?: return
        scope.launch {
            if (!closed) runCatching { recreateDisplay(proj) }
        }
    }

    private suspend fun captureJpeg(): Triple<ByteArray, Int, Int>? {
        val deadline = System.currentTimeMillis() + 3_000L
        while (!closed && System.currentTimeMillis() < deadline) {
            val activeReader = reader ?: return null
            val image = runCatching { activeReader.acquireLatestImage() }.getOrNull()
            if (image != null) {
                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val w = image.width
                    val h = image.height
                    val rowPadding = rowStride - pixelStride * w
                    val raw = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                    val cropped = try {
                        raw.copyPixelsFromBuffer(plane.buffer)
                        if (rowPadding == 0) raw else Bitmap.createBitmap(raw, 0, 0, w, h)
                    } finally {
                        if (rowPadding != 0) raw.recycle()
                    }
                    try {
                        val out = ByteArrayOutputStream()
                        cropped.compress(Bitmap.CompressFormat.JPEG, 75, out)
                        return Triple(out.toByteArray(), w, h)
                    } finally {
                        cropped.recycle()
                    }
                } finally {
                    image.close()
                }
            }
            delay(120)
        }
        return null
    }

    private suspend fun runLoop() {
        delay(550)
        val history = mutableListOf<String>()
        var lastOk = true

        for (stepIndex in 0 until MAX_STEPS) {
            if (closed) return
            val frame = captureJpeg() ?: error("Could not read screen image")
            val (jpeg, w, h) = frame
            val fgApp = readForegroundApp()
            val step = bridge.nextStep(
                goal = goal,
                jpegBytes = jpeg,
                width = w,
                height = h,
                foregroundApp = fgApp,
                stepIndex = stepIndex,
                history = history,
                lastActionOk = lastOk,
            )
            if (closed) return

            if (step.speech.isNotBlank()) {
                main.post { if (!closed) owner.geminiAnnounce(step.speech) }
                speak(step.speech)
            }

            if (step.action == "done" || step.action == "ask_user") {
                delay(2_200)
                finish(null)
                return
            }

            lastOk = if (step.action == "wait") {
                delay(1_200)
                true
            } else {
                executeAction(step, w, h)
            }

            val summary = "${step.action}${if (step.reason.isNotBlank()) ": ${step.reason}" else ""} (ok=$lastOk)"
            history.add(summary)
            if (history.size > 10) history.removeAt(0)
            delay(650)
        }
        finish("Reached step limit")
    }

    private suspend fun readForegroundApp(): String {
        val done = CompletableDeferred<String>()
        main.post {
            val pkg = runCatching { SkydiveWindows.instance?.target()?.app }.getOrNull().orEmpty()
            done.complete(pkg)
        }
        return done.await()
    }

    private suspend fun executeAction(step: GeminiBridge.StepAction, w: Int, h: Int): Boolean {
        val method: String
        val params = JSONObject()
        when (step.action) {
            "tap" -> {
                method = "click"
                params.put("x", step.x).put("y", step.y)
            }
            "long_press" -> {
                method = "click"
                params.put("x", step.x).put("y", step.y).put("mouse_button", "right")
            }
            "swipe" -> {
                method = "drag"
                params.put("from_x", step.x).put("from_y", step.y)
                    .put("to_x", step.toX).put("to_y", step.toY)
            }
            "type_text" -> {
                method = "type_text"
                params.put("text", step.text)
            }
            "press_key" -> {
                method = "press_key"
                params.put("key", step.key)
            }
            else -> return false
        }

        val done = CompletableDeferred<Boolean>()
        main.post {
            if (closed) done.complete(false)
            else owner.dispatchGemini(method, params, w, h) { ok -> done.complete(ok) }
        }
        return withTimeoutOrNull(4_000) { done.await() } ?: false
    }

    private fun speak(text: String) {
        if (!ttsReady || closed) return
        runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "joyride-step") }
    }

    private fun finish(reason: String?) {
        main.post { if (!closed) owner.end(reason) }
    }

    override fun close() {
        closed = true
        scope.cancel()
        main.post {
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { projection?.stop() }
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            display = null
            reader = null
            projection = null
            tts = null
        }
    }

    private companion object {
        const val MAX_STEPS = 25
    }
}
