package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.GeminiVoiceRecorder
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    // Only the state-checked loopback request can authenticate the user.
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        if (result.resultCode == AuthTabIntent.RESULT_CANCELED) cancelCallback?.invoke()
    }
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private val login by lazy { ChatLogin(applicationContext) }
    private val bridge by lazy { GeminiBridge(applicationContext) }
    private val hasAccount get() = bridge.connected || login.signedIn
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goBack()
    }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var awaitingLogin = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingTask = ""
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                    val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                    v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    val left = insets.systemWindowInsetLeft
                    @Suppress("DEPRECATION")
                    val top = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    val right = insets.systemWindowInsetRight
                    @Suppress("DEPRECATION")
                    val bottom = insets.systemWindowInsetBottom
                    val pad = ((resources.displayMetrics.widthPixels - left - right - dp(520)) / 2).coerceAtLeast(0)
                    v.setPadding(left + pad, top, right + pad, bottom)
                }
                insets
            }
        }
        onBackPressedDispatcher.addCallback(this, back)
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !hasAccount -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::signIn) {}
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                if (live) SkydiveForeground.active?.end() else startVoice()
            }, ::options) { browse(Uri.parse("https://discord.gg/qYBbGmwBhr")) }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        back.isEnabled = next == Page.SIGN_IN || next == Page.ACCESS
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> { unwrapped = true; show(Page.WELCOME) }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.SIGN_IN)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            pendingStart = false
            controlsWait.deadline = 0L
            awaitingLogin = false
            signInError = null
            offerWidget = false
        }
        if (page == Page.SIGN_IN && awaitingLogin && hasAccount) {
            awaitingLogin = false
            return show(Page.ACCESS)
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !hasAccount && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val title = "I'm powered by Gemini"
                if (finishingLogin) view.show(title, "Connecting…", "Connecting…", busy = true)
                else if (signing) view.show(title, "Finish sign-in in your browser, then return here.",
                    if (browserUrl == null) "Opening sign-in…" else "Continue sign-in", busy = browserUrl == null)
                else view.show(title,
                    if (bridge.isDirect) "Joyride connects directly to Gemini on your device without an external server."
                    else (signInError ?: "Joyride connects directly to Gemini or via your private bridge server."),
                    if (hasAccount) "Continue" else "Connect to Gemini")
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if (accessDenied && !live) {
                    if (!awaitingLogin || signing || signInError != null) {
                        return view.showAccessDenied(signing, finishingLogin, browserUrl != null, signInError, ::signIn)
                    }
                    awaitingLogin = false
                    accessDenied = false
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSignIn(uri: Uri): Boolean {
        val browser = CustomTabsClient.getPackageName(this, null)
        if (browser != null && CustomTabsClient.isAuthTabSupported(this, browser)) {
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            try {
                tab.launch(authTab, uri, ChatLogin.RETURN_SCHEME)
                return true
            } catch (_: RuntimeException) {
                // The browser may not support Auth Tab or changed since the capability check.
            }
        }
        startActivity(Intent(Intent.ACTION_VIEW, uri))
        return false
    }

    private fun signIn() {
        val switching = page == Page.HOME && accessDenied
        if (!switching && hasAccount) return show(Page.ACCESS)
        if (bridge.isDirect) {
            accessDenied = false
            return show(Page.ACCESS)
        }
        showGeminiConnectDialog()
    }

    private fun showGeminiConnectDialog() {
        dialog?.dismiss()
        val pad = dp(20)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(12), pad, 0)
        }
        val urlInput = EditText(this).apply {
            hint = "https://your-joyride-bridge.run.app"
            setText(bridge.serverUrl())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val codeInput = EditText(this).apply {
            hint = "Pairing passcode"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val statusText = TextView(this).apply {
            setTextColor(Color.parseColor("#B91C1C"))
            textSize = 13f
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        layout.addView(TextView(this).apply {
            text = "Bridge Server URL"
            textSize = 13f
        })
        layout.addView(urlInput)
        layout.addView(TextView(this).apply {
            text = "Pairing Passcode"
            textSize = 13f
            setPadding(0, dp(12), 0, 0)
        })
        layout.addView(codeInput)
        layout.addView(statusText)

        val alert = AlertDialog.Builder(this)
            .setTitle("Connect to Gemini Bridge")
            .setView(layout)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Connect", null)
            .create()
        alert.setOnShowListener {
            val btn = alert.getButton(AlertDialog.BUTTON_POSITIVE)
            btn.setOnClickListener {
                val url = urlInput.text.toString().trim()
                val code = codeInput.text.toString().trim()
                if (url.isEmpty() || code.isEmpty()) {
                    statusText.text = "Enter both your bridge URL and pairing passcode."
                    statusText.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                btn.isEnabled = false
                statusText.visibility = View.GONE
                loginScope.launch {
                    val failure = runCatching { bridge.pair(url, code) }.exceptionOrNull()
                    withContext(Dispatchers.Main) {
                        btn.isEnabled = true
                        if (failure == null) {
                            accessDenied = false
                            signInError = null
                            alert.dismiss()
                            if (page == Page.SIGN_IN) show(Page.ACCESS) else refresh()
                        } else {
                            statusText.text = when (failure) {
                                is GeminiBridge.InvalidServerUrl -> "Enter a valid https:// bridge server URL."
                                is GeminiBridge.InvalidPasscode -> "Incorrect pairing passcode."
                                is GeminiBridge.PasscodeNotSetup -> "Open the bridge web page first to set a pairing passcode."
                                is GeminiBridge.ServerNotConfigured -> "GEMINI_API_KEY is not set on the bridge server."
                                is UnknownHostException -> "Could not reach that server URL. Check your internet."
                                else -> failure.message ?: "Could not connect to the bridge."
                            }
                            statusText.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }
        dialog = alert
        alert.show()
    }

    private fun startLegacySignIn() {
        val switching = page == Page.HOME && accessDenied
        if (!switching && login.signedIn) return show(Page.ACCESS)
        awaitingLogin = true
        if (signing) {
            try {
                browserUrl?.let { openSignIn(it) }
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
            }
            return
        }
        signing = true
        signInError = null
        refresh()
        val auth = login
        val app = applicationContext
        val service = Intent(app, SignInService::class.java)
        fun finishCallback() {
            if (cancelCallback == null) return
            cancelCallback = null
            browserUrl = null
            app.stopService(service)
        }
        loginScope.launch {
            val failure = runCatching {
                auth.login(switching = switching, openBrowser = { uri, cancel ->
                    withContext(Dispatchers.Main) {
                        val activity = awaitActivity()
                        activity.startForegroundService(service)
                        cancelCallback = cancel
                        browserUrl = uri
                        activity.openSignIn(uri)
                    }
                }, awaitReturn = {
                    withContext(Dispatchers.Main) {
                        finishCallback()
                        finishingLogin = true
                        visible.value?.refresh()
                        awaitActivity()
                        Unit
                    }
                })
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                finishCallback()
                signing = false
                finishingLogin = false
                signInError = when (failure) {
                    null -> null
                    is ActivityNotFoundException -> "A web browser is required."
                    is ChatLogin.Denied -> "Sign-in didn’t complete. Try again."
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Check your browser and try again."
                }
                if (failure != null) android.util.Log.w("Joyride", "Sign-in failed: " + failure.javaClass.simpleName)
                visible.value?.refresh()
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
            Toast.makeText(this, getString(R.string.controls_hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice()
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (live || pendingStart || signing || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            accessDenied = false
            awaitingLogin = false
            bridge.signOut()
            login.signOut()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || accessDenied || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!hasAccount) return show(Page.SIGN_IN)
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else promptTaskOrShare()
    }

    private fun promptTaskOrShare() {
        if (!bridge.connected) return share()
        if (pendingTask.isNotBlank()) return share()
        dialog?.dismiss()
        val pad = dp(20)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(12), pad, 0)
        }
        val taskInput = EditText(this).apply {
            hint = "e.g. Open Settings and turn on Wi-Fi"
            minLines = 2
            maxLines = 4
        }
        val micStatus = TextView(this).apply {
            text = "Type a command or tap Speak to talk to Joy."
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        val recorder = GeminiVoiceRecorder()
        var isRecording = false
        val micButton = Button(this).apply {
            text = "Speak"
        }
        micButton.setOnClickListener {
            if (!isRecording) {
                if (recorder.start()) {
                    isRecording = true
                    micButton.text = "Done speaking"
                    micStatus.text = "Listening… speak your request now."
                } else {
                    micStatus.text = "Microphone unavailable. Type your request above."
                }
            } else {
                isRecording = false
                micButton.isEnabled = false
                micButton.text = "Transcribing…"
                micStatus.text = "Sending voice to Gemini…"
                val wav = recorder.stop()
                loginScope.launch {
                    val result = runCatching { bridge.transcribe(wav) }
                    withContext(Dispatchers.Main) {
                        micButton.isEnabled = true
                        micButton.text = "Speak"
                        val spoken = result.getOrNull().orEmpty()
                        if (spoken.isNotBlank()) {
                            taskInput.setText(spoken)
                            taskInput.setSelection(spoken.length)
                            micStatus.text = "Ready! Tap Go to run."
                        } else {
                            val err = result.exceptionOrNull()?.message
                            micStatus.text = err ?: "Didn't catch that. Try again or type above."
                        }
                    }
                }
            }
        }
        layout.addView(taskInput)
        layout.addView(micStatus)
        layout.addView(micButton)

        val alert = AlertDialog.Builder(this)
            .setTitle("Ask Joy (Gemini)")
            .setView(layout)
            .setOnCancelListener {
                if (isRecording) recorder.stop()
                pendingStart = false
                refresh()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                if (isRecording) recorder.stop()
                pendingStart = false
                refresh()
            }
            .setPositiveButton("Go", null)
            .create()
        alert.setOnShowListener {
            val goBtn = alert.getButton(AlertDialog.BUTTON_POSITIVE)
            goBtn.setOnClickListener {
                if (isRecording) recorder.stop()
                val text = taskInput.text.toString().trim()
                if (text.isEmpty()) {
                    micStatus.text = "Enter a request or tap Speak first."
                    return@setOnClickListener
                }
                pendingTask = text
                alert.dismiss()
                share()
            }
        }
        alert.setOnDismissListener {
            if (isRecording) {
                recorder.stop()
                isRecording = false
            }
        }
        dialog = alert
        alert.show()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) promptTaskOrShare()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        pendingStart = false
        val taskToRun = pendingTask
        pendingTask = ""
        if (result == RESULT_OK && data != null && hasAccount && !live) {
            if (!connected) message = getString(R.string.controls_timeout)
            else startForegroundService(
                Intent(this, SkydiveForeground::class.java)
                    .putExtra("projection", data)
                    .putExtra("task", taskToRun)
                    .putExtra("gemini", bridge.connected)
            )
        }
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))
        private const val RETURN_TIMEOUT_MS = 180_000L
        private suspend fun awaitActivity() = withTimeout(RETURN_TIMEOUT_MS) { visible.filterNotNull().first() }

        private var finishingLogin = false
        private var signing = false
        private var browserUrl: Uri? = null
        private var cancelCallback: (() -> Unit)? = null
        private var signInError: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
