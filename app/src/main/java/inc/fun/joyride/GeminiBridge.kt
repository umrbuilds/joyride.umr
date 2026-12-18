package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/** Direct Gemini REST API client or encrypted pairing credentials for Joyride. */
class GeminiBridge(context: Context) {
    class InvalidServerUrl : Exception()
    class InvalidPasscode : Exception()
    class PasscodeNotSetup : Exception()
    class ServerNotConfigured : Exception()
    class AuthExpired : Exception()
    class RateLimited : Exception()
    class BridgeError(val status: Int, override val message: String) : Exception(message)

    data class StepAction(
        val action: String,
        val x: Int,
        val y: Int,
        val toX: Int,
        val toY: Int,
        val text: String,
        val key: String,
        val speech: String,
        val reason: String,
    )

    private val store = context.getSharedPreferences("gemini_bridge", Context.MODE_PRIVATE)
    private val alias = "joyride.gemini"

    val isDirect: Boolean get() = BuildConfig.GEMINI_API_KEY.isNotBlank()
    val connected: Boolean get() = isDirect || store.contains("session")

    fun serverHost(): String {
        if (isDirect) return "generativelanguage.googleapis.com (Direct)"
        val session = readSession() ?: return ""
        return runCatching { URL(session.optString("serverUrl")).host }.getOrDefault("")
    }

    fun serverUrl(): String {
        if (isDirect) return "Direct Gemini API"
        return readSession()?.optString("serverUrl").orEmpty()
    }

    fun signOut() {
        store.edit().clear().apply()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
    }

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun saveSession(serverUrl: String, token: String) {
        val payload = JSONObject()
            .put("serverUrl", serverUrl)
            .put("token", token)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(payload.toString().toByteArray(Charsets.UTF_8))
        check(store.edit().putString("session", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
    }

    private fun readSession(): JSONObject? {
        val encoded = store.getString("session", null) ?: return null
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            JSONObject(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
        }.getOrNull()
    }

    fun pair(rawUrl: String, passcode: String) {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (!trimmed.startsWith("https://")) throw InvalidServerUrl()
        val parsed = runCatching { URL(trimmed) }.getOrNull() ?: throw InvalidServerUrl()
        if (parsed.host.isNullOrBlank()) throw InvalidServerUrl()

        val body = JSONObject().put("passcode", passcode.trim())
        val result = postJson("$trimmed/api/pair", body, token = null, readTimeoutMs = 15_000)
        val token = result.optString("token")
        if (token.isEmpty()) throw BridgeError(500, "Server did not issue a session token.")
        if (!result.optBoolean("geminiConfigured", true)) throw ServerNotConfigured()
        saveSession(trimmed, token)
    }

    fun transcribe(wavBytes: ByteArray): String {
        if (isDirect) {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent?key=${BuildConfig.GEMINI_API_KEY}"
            val body = JSONObject().put(
                "contents", JSONArray().put(
                    JSONObject().put(
                        "parts", JSONArray()
                            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", Base64.encodeToString(wavBytes, Base64.NO_WRAP))))
                            .put(JSONObject().put("text", "Transcribe the spoken phone command cleanly into plain text. Return only the words spoken, or EMPTY if silent."))
                    )
                )
            ).put("generation_config", JSONObject().put("thinking_config", JSONObject().put("thinking_level", "low")))

            val res = postJson(endpoint, body, token = null, readTimeoutMs = 25_000)
            val candidates = res.optJSONArray("candidates")
            val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            val text = parts?.optJSONObject(0)?.optString("text", "").orEmpty().trim()
            return if (text == "EMPTY") "" else text
        }

        val session = readSession() ?: throw AuthExpired()
        val url = session.getString("serverUrl")
        val token = session.getString("token")
        val body = JSONObject()
            .put("audioBase64", Base64.encodeToString(wavBytes, Base64.NO_WRAP))
            .put("mimeType", "audio/wav")
        val res = postJson("$url/api/gemini/transcribe", body, token = token, readTimeoutMs = 25_000)
        return res.optString("text").trim()
    }

    fun nextStep(
        goal: String,
        jpegBytes: ByteArray,
        width: Int,
        height: Int,
        foregroundApp: String,
        stepIndex: Int,
        history: List<String>,
        lastActionOk: Boolean,
    ): StepAction {
        if (isDirect) {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent?key=${BuildConfig.GEMINI_API_KEY}"
            val contextPrompt = buildString {
                appendLine("User goal: $goal")
                appendLine("Step: ${stepIndex + 1}")
                appendLine("Screenshot dimensions: ${width}x${height} pixels")
                appendLine("Foreground app package: ${foregroundApp.ifEmpty { "unknown" }}")
                appendLine("Previous action succeeded: ${if (lastActionOk) "yes" else "no (adjust or recover)"}")
                if (history.isNotEmpty()) {
                    appendLine("Recent steps:")
                    history.takeLast(10).forEachIndexed { i, l -> appendLine("${i + 1}. $l") }
                }
                appendLine("Inspect the screenshot carefully and return the next JSON action.")
            }

            val schema = JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("action", JSONObject().put("type", "STRING").put("enum", JSONArray(listOf("tap", "long_press", "swipe", "type_text", "press_key", "wait", "done", "ask_user"))))
                    .put("x", JSONObject().put("type", "INTEGER"))
                    .put("y", JSONObject().put("type", "INTEGER"))
                    .put("to_x", JSONObject().put("type", "INTEGER"))
                    .put("to_y", JSONObject().put("type", "INTEGER"))
                    .put("text", JSONObject().put("type", "STRING"))
                    .put("key", JSONObject().put("type", "STRING").put("enum", JSONArray(listOf("back", "home", "enter", "tab", "backspace", "spotlight", "recents"))))
                    .put("speech", JSONObject().put("type", "STRING"))
                    .put("reason", JSONObject().put("type", "STRING"))
                )
                .put("required", JSONArray(listOf("action", "speech", "reason")))

            val systemPrompt = "You are Joy, an Android phone automation assistant looking at a live screenshot of the user's Android screen.\n" +
                "Your job is to pick the single best next action to accomplish the user's goal safely and accurately.\n" +
                "Coordinate system: (0, 0) is top-left corner; (${width}, ${height}) is bottom-right.\n" +
                "- Return tap(x, y) on the visual center of buttons, icons, links, or text fields.\n" +
                "- Use swipe(x, y, to_x, to_y) to scroll lists or pages.\n" +
                "- Only use type_text when an input field is already focused; otherwise tap the input field first.\n" +
                "- Use press_key with key='spotlight' to open the app drawer, or key='home' / key='back' / key='enter'.\n" +
                "- When the goal is complete, return action='done'.\n" +
                "- Keep speech short, natural, and conversational."

            val reqBody = JSONObject()
                .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                    .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))))
                    .put(JSONObject().put("text", contextPrompt))
                )))
                .put("generation_config", JSONObject()
                    .put("response_mime_type", "application/json")
                    .put("response_schema", schema)
                    .put("thinking_config", JSONObject().put("thinking_level", "low"))
                )

            val res = postJson(endpoint, reqBody, token = null, readTimeoutMs = 30_000)
            val candidates = res.optJSONArray("candidates")
            val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            val rawJson = parts?.optJSONObject(0)?.optString("text", "{}").orEmpty()
            val parsed = JSONObject(rawJson)

            val clampX = { n: Int -> n.coerceIn(0, width - 1) }
            val clampY = { n: Int -> n.coerceIn(0, height - 1) }
            return StepAction(
                action = parsed.optString("action", "wait"),
                x = clampX(parsed.optInt("x", 0)),
                y = clampY(parsed.optInt("y", 0)),
                toX = clampX(parsed.optInt("to_x", 0)),
                toY = clampY(parsed.optInt("to_y", 0)),
                text = parsed.optString("text", ""),
                key = parsed.optString("key", ""),
                speech = parsed.optString("speech", "").take(140),
                reason = parsed.optString("reason", "").take(180),
            )
        }

        val session = readSession() ?: throw AuthExpired()
        val url = session.getString("serverUrl")
        val token = session.getString("token")
        val historyJson = JSONArray().apply { history.forEach { put(it) } }
        val body = JSONObject()
            .put("goal", goal)
            .put("screenshotBase64", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
            .put("screenWidth", width)
            .put("screenHeight", height)
            .put("foregroundApp", foregroundApp)
            .put("stepIndex", stepIndex)
            .put("history", historyJson)
            .put("lastActionOk", lastActionOk)

        val res = postJson("$url/api/gemini/step", body, token = token, readTimeoutMs = 30_000)
        return StepAction(
            action = res.optString("action", "wait"),
            x = res.optInt("x", 0),
            y = res.optInt("y", 0),
            toX = res.optInt("to_x", 0),
            toY = res.optInt("to_y", 0),
            text = res.optString("text", ""),
            key = res.optString("key", ""),
            speech = res.optString("speech", ""),
            reason = res.optString("reason", ""),
        )
    }

    private fun postJson(endpoint: String, body: JSONObject, token: String?, readTimeoutMs: Int): JSONObject {
        val conn = URL(endpoint).openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            if (!token.isNullOrEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $token")
            }
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }

            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { String(readBounded(it, 262_144), Charsets.UTF_8) }.orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            val errMsg = json?.optString("error")?.takeIf { it.isNotBlank() }
                ?: json?.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: "Server returned HTTP $status"

            if (status !in 200..299) {
                when (status) {
                    400 -> if (errMsg.contains("API_KEY_INVALID", ignoreCase = true) || errMsg.contains("api key", ignoreCase = true)) {
                        throw ServerNotConfigured()
                    } else if (token == null && !isDirect) {
                        throw InvalidPasscode()
                    } else {
                        throw BridgeError(status, errMsg)
                    }
                    401 -> if (token == null && !isDirect) throw InvalidPasscode() else throw AuthExpired()
                    409 -> throw PasscodeNotSetup()
                    403, 503 -> throw ServerNotConfigured()
                    429 -> throw RateLimited()
                    else -> throw BridgeError(status, errMsg)
                }
            }
            return json ?: JSONObject()
        } finally {
            conn.disconnect()
        }
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < limit) {
            val n = stream.read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
