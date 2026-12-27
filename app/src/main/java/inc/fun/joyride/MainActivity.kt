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
import android.text.InputType
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.NanoForegroundAgentService
import inc.`fun`.joyride.skydive.OnDeviceLlmBrain
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private val keys by lazy { NvidiaKeyStore(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null || NanoForegroundAgentService.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            keys.brainMode() == NvidiaKeyStore.BrainMode.CLOUD_BYOK && !keys.hasKey -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? NanoSplashView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> NanoSplashView(this) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(if (keys.brainMode() != NvidiaKeyStore.BrainMode.CLOUD_BYOK || keys.hasKey) Page.HOME else Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::promptApiKey) {}
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                if (live) { SkydiveForeground.active?.end(); NanoForegroundAgentService.active?.stopAgent() } else startVoice()
            }, ::options) { browse(Uri.parse(keys.getKeyUrl())) }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.SIGN_IN || next == Page.ACCESS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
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
        if ((page == Page.ACCESS || page == Page.HOME) && keys.brainMode() == NvidiaKeyStore.BrainMode.CLOUD_BYOK && !keys.hasKey && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val provider = keys.activeProvider
                val title = "Connect your AI model"
                val detail = if (keys.hasKey) {
                    "${provider.displayName} connected (model: ${keys.model(provider)}). Tap Continue to finish setup."
                } else {
                    getString(R.string.sharing_notice)
                }
                view.show(title, detail, if (keys.hasKey) "Continue" else "Add API key & model")
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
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

    private fun promptApiKey() {
        val advanceAfterSave = (page == Page.SIGN_IN)
        if (advanceAfterSave && keys.hasKey && dialog == null) {
            // Allow tapping Continue directly once saved, or edit via menu on Home.
            return show(Page.ACCESS)
        }
        showApiKeyDialog(advanceAfterSave)
    }

    private fun showApiKeyDialog(advanceToAccess: Boolean) {
        dialog?.dismiss()
        val providers = NvidiaKeyStore.Provider.entries
        var selectedProvider = keys.activeProvider

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(12), pad, dp(8))
        }
        scroll.addView(layout)

        val providerLabel = TextView(this).apply {
            text = "AI provider:"
            textSize = 13f
            setPadding(0, 0, 0, dp(4))
        }
        val providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                providers.map { it.displayName }
            )
            setSelection(providers.indexOf(selectedProvider).coerceAtLeast(0))
        }

        val hintLabel = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        val keyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val showKeyCheck = CheckBox(this).apply {
            text = "Show API key"
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                val cursor = keyInput.selectionStart
                keyInput.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                keyInput.setSelection(cursor.coerceIn(0, keyInput.text.length))
            }
        }

        val baseUrlLabel = TextView(this).apply {
            text = "Custom / Ollama Base URL:"
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        val baseUrlInput = EditText(this).apply {
            hint = "https://api.example.com/v1"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(keys.customBaseUrl())
        }

        val modelLabel = TextView(this).apply {
            text = "Vision / chat model:"
            textSize = 13f
            setPadding(0, dp(12), 0, dp(4))
        }
        val modelSpinner = Spinner(this)
        val customModel = EditText(this).apply {
            hint = "Optional custom model ID"
            setSingleLine(true)
        }

        val voiceGenders = NvidiaKeyStore.VoiceGender.entries
        val voiceLabel = TextView(this).apply {
            text = "AI voice:"
            textSize = 13f
            setPadding(0, dp(12), 0, dp(4))
        }
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                voiceGenders.map { it.label }
            )
            setSelection(voiceGenders.indexOf(keys.voiceGender()).coerceAtLeast(0))
        }

        val autoModelCheck = CheckBox(this).apply {
            text = "Auto-select free available model if current fails"
            textSize = 12f
            isChecked = keys.autoModelEnabled()
        }

        // Offline speech: the bundled Kokoro model needs a one-time download, then speaks with
        // no network at all. The switch is only offered when the weights are actually installed.
        val engineLabel = TextView(this).apply {
            text = "Speech engine:"
            textSize = 13f
            setPadding(0, dp(12), 0, dp(4))
        }
        val engines = listOf("system" to "System voice (Android TTS)", "offline" to "Offline (Kokoro, no network)")
        val engineSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                engines.map { it.second }
            )
            setSelection(engines.indexOfFirst { it.first == keys.ttsEngine() }.coerceAtLeast(0))
        }
        val offlineVoices = listOf("af_heart", "af_bella", "am_michael", "am_fenrir", "bf_emma", "bm_george")
        val offlineVoiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                offlineVoices.map { it.replace('_', ' ') }
            )
            setSelection(offlineVoices.indexOf(keys.offlineVoice()).coerceAtLeast(0))
        }
        val speechRateLabel = TextView(this).apply {
            text = "Speech pace: 1.0x"
            textSize = 12f
        }
        val speechRate = android.widget.SeekBar(this).apply {
            max = 100
            progress = (keys.voiceSpeed() * 100).toInt()
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                    speechRateLabel.text = "Speech pace: %.1fx".format(0.6f + value / 100f * 1.2f)
                }
                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        }
        speechRateLabel.text = "Speech pace: %.1fx".format(0.6f + speechRate.progress / 100f * 1.2f)
        val downloadButton = Button(this).apply {
            val installed = inc.`fun`.joyride.skydive.KokoroTts.installed(
                this@MainActivity, keys.offlineVoice()
            )
            text = if (installed) "Offline voice installed" else "Download offline voice (90 MB)"
            isEnabled = !installed
            setOnClickListener {
                isEnabled = false
                text = "Downloading…"
                Thread {
                    val ok = inc.`fun`.joyride.skydive.KokoroTts.download(
                        this@MainActivity, keys.offlineVoice()
                    ) { p, msg ->
                        runOnUiThread {
                            text = if (p >= 1f) msg else "$msg ${(p * 100).toInt()}%"
                        }
                    }
                    runOnUiThread {
                        text = if (ok) "Offline voice installed" else "Download failed — tap to retry"
                        isEnabled = !ok
                    }
                }.start()
            }
        }

        val privacyCheck = CheckBox(this).apply {
            text = "Privacy Shield (redact personal data & block sensitive apps)"
            textSize = 12f
            isChecked = keys.privacyShieldEnabled()
        }
        val screenshotCheck = CheckBox(this).apply {
            text = "Send screen images to AI (uncheck for text-only)"
            textSize = 12f
            isChecked = keys.sendScreenshotsEnabled()
        }
        val privacyNote = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(2), 0, dp(6))
        }

        val statusText = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
            visibility = View.GONE
        }
        val testButton = Button(this).apply {
            text = "Test API key"
            isAllCaps = false
        }

        fun bindProvider(p: NvidiaKeyStore.Provider) {
            selectedProvider = p
            hintLabel.text = "Paste your ${p.displayName} API key (encrypted on this device):"
            keyInput.hint = p.keyHint
            keyInput.setText(keys.apiKey(p).orEmpty())

            val isCustom = p == NvidiaKeyStore.Provider.CUSTOM
            baseUrlLabel.visibility = if (isCustom) View.VISIBLE else View.GONE
            baseUrlInput.visibility = if (isCustom) View.VISIBLE else View.GONE
            if (isCustom) baseUrlInput.setText(keys.customBaseUrl())

            val presets = p.presetModels
            modelSpinner.visibility = if (presets.isNotEmpty()) View.VISIBLE else View.GONE
            if (presets.isNotEmpty()) {
                modelSpinner.adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_spinner_dropdown_item,
                    presets
                )
                val saved = keys.model(p)
                val idx = presets.indexOf(saved)
                if (idx >= 0) {
                    modelSpinner.setSelection(idx)
                    customModel.setText("")
                } else {
                    customModel.setText(saved)
                }
            } else {
                customModel.setText(keys.model(p))
            }
            privacyNote.text = NvidiaKeyStore.noTrainingNote(p)
            statusText.visibility = View.GONE
        }

        bindProvider(selectedProvider)

        providerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = providers.getOrNull(position) ?: return
                if (chosen != selectedProvider) bindProvider(chosen)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        fun currentModelChoice(): String =
            customModel.text.toString().trim()
                .ifEmpty {
                    if (modelSpinner.visibility == View.VISIBLE) {
                        modelSpinner.selectedItem?.toString().orEmpty()
                    } else ""
                }
                .ifEmpty { selectedProvider.defaultModel }

        testButton.setOnClickListener {
            val enteredKey = keyInput.text.toString().trim()
            val chosenModel = currentModelChoice()
            val customUrl = baseUrlInput.text.toString().trim()
            val providerSnapshot = selectedProvider

            testButton.isEnabled = false
            testButton.text = "Testing…"
            statusText.visibility = View.VISIBLE
            statusText.setTextColor(Color.DKGRAY)
            statusText.text = "Checking ${providerSnapshot.displayName}…"

            Thread {
                val autoFree = autoModelCheck.isChecked
                val (ok, detail, workingModel) = NvidiaKeyStore.testConnectionAuto(
                    providerSnapshot, enteredKey, chosenModel, customUrl, autoFree
                )
                main.post {
                    testButton.isEnabled = true
                    testButton.text = "Test API key"
                    if (ok && workingModel.isNotEmpty() && workingModel != chosenModel) {
                        val idx = providerSnapshot.presetModels.indexOf(workingModel)
                        if (idx >= 0 && modelSpinner.visibility == View.VISIBLE) {
                            modelSpinner.setSelection(idx)
                            customModel.setText("")
                        } else {
                            customModel.setText(workingModel)
                        }
                    }
                    statusText.setTextColor(if (ok) Color.rgb(0, 128, 0) else Color.rgb(190, 0, 0))
                    statusText.text = detail
                }
            }.start()
        }

        layout.addView(providerLabel)
        layout.addView(providerSpinner)
        layout.addView(hintLabel)
        layout.addView(keyInput)
        layout.addView(showKeyCheck)
        layout.addView(baseUrlLabel)
        layout.addView(baseUrlInput)
        layout.addView(modelLabel)
        layout.addView(modelSpinner)
        layout.addView(customModel)
        layout.addView(autoModelCheck)
        layout.addView(voiceLabel)
        layout.addView(voiceSpinner)
        layout.addView(engineLabel)
        layout.addView(engineSpinner)
        layout.addView(offlineVoiceSpinner)
        layout.addView(speechRateLabel)
        layout.addView(speechRate)
        layout.addView(downloadButton)
        layout.addView(privacyCheck)
        layout.addView(screenshotCheck)
        layout.addView(privacyNote)
        layout.addView(testButton)
        layout.addView(statusText)

        dialog = AlertDialog.Builder(this)
            .setTitle("AI provider, API key & model")
            .setView(scroll)
            .setNeutralButton("Get key") { _, _ ->
                browse(Uri.parse(selectedProvider.getKeyUrl))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Save") { _, _ ->
                val enteredKey = keyInput.text.toString().trim()
                val chosenModel = currentModelChoice()
                val customUrl = baseUrlInput.text.toString().trim()
                if (enteredKey.isEmpty()) {
                    Toast.makeText(this, "API key cannot be empty.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (selectedProvider == NvidiaKeyStore.Provider.CUSTOM &&
                    (!customUrl.startsWith("https://") || chosenModel.isEmpty())
                ) {
                    Toast.makeText(this, "Enter a valid https:// Base URL and model ID.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val chosenVoice = voiceGenders.getOrElse(voiceSpinner.selectedItemPosition) { NvidiaKeyStore.VoiceGender.AUTO }
                keys.saveVoiceGender(chosenVoice)
                keys.saveTtsEngine(engines.getOrElse(engineSpinner.selectedItemPosition) { "system" to "System" }.first)
                keys.saveOfflineVoice(offlineVoices.getOrElse(offlineVoiceSpinner.selectedItemPosition) { "af_heart" })
                keys.saveVoiceSpeed(speechRate.progress / 100f)
                keys.saveAutoModel(autoModelCheck.isChecked)
                keys.savePrivacyShield(privacyCheck.isChecked)
                keys.saveSendScreenshots(screenshotCheck.isChecked)
                keys.save(enteredKey, chosenModel, selectedProvider, customUrl)
                Toast.makeText(this, "Saved ${selectedProvider.displayName} key.", Toast.LENGTH_SHORT).show()
                if (advanceToAccess) show(Page.ACCESS) else refresh()
            }
            .show()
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
            Toast.makeText(this, "Touch and hold nano, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)),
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
        if (pendingStart || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        val session = SkydiveForeground.active
        if (session != null) {
            val current = session.muted ?: return
            options.menu.add(if (current) R.string.unmute_microphone else R.string.mute_microphone).setOnMenuItemClickListener {
                session.setMicrophoneMuted(!current)
                true
            }
            options.setOnDismissListener { popup = null }
            popup = options
            return options.show()
        }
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
        options.menu.add("Set alarm & task").setOnMenuItemClickListener {
            showAlarmTaskDialog()
            true
        }
        options.menu.add("Brain mode & offline model").setOnMenuItemClickListener {
            showBrainModeDialog()
            true
        }
        options.menu.add("Allow background survival").setOnMenuItemClickListener {
            NanoForegroundAgentService.requestBatteryOptimizationExemption(this)
            true
        }
        options.menu.add("Change your name").setOnMenuItemClickListener {
            showNameDialog(required = false)
            true
        }
        options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            showApiKeyDialog(advanceToAccess = false)
            true
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            keys.clear()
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
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        message = ""
        if (keys.brainMode() == NvidiaKeyStore.BrainMode.CLOUD_BYOK && !keys.hasKey) return show(Page.SIGN_IN)
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else if (keys.brainMode() != NvidiaKeyStore.BrainMode.CLOUD_BYOK) startZeroKeyAgent()
        else share()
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
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (keys.brainMode() != NvidiaKeyStore.BrainMode.CLOUD_BYOK) startZeroKeyAgent() else share()
        }
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        // Ignore results from any other request (mic permission, intent chooser) — treating them as
        // a cancelled capture is what bounced the user out of an in-progress start.
        if (code != SCREEN) return
        if (!pendingStart) return
        pendingStart = false
        if (result == RESULT_OK && data != null && keys.hasKey && !live) {
            val ok = try {
                androidx.core.content.ContextCompat.startForegroundService(this,
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("projection", data).putExtra("task", ""))
                true
            } catch (e: Exception) {
                android.util.Log.w("nano", "Session start failed", e)
                false
            }
            if (!ok) message = "Could not start the session. Check the nano Controls accessibility service."
        } else if (result != RESULT_OK) {
            message = "Screen sharing was cancelled — tap Start to try again."
        } else if (live) {
            message = ""
        }
        refresh()
    }

    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    private fun showNameDialog(required: Boolean) {
        dialog?.dismiss()
        val input = EditText(this).apply {
            hint = "Enter your name"
            setText(keys.userName())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine(true)
        }
        val pad = dp(20)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(10), pad, dp(4))
            addView(input)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (required) "Welcome to nano" else "Your name")
            .setMessage("Tell nano what to call you during conversations.")
            .setView(wrap)
            .setCancelable(!required)
            .setPositiveButton("Save", null)
        if (!required) builder.setNegativeButton(android.R.string.cancel, null)
        val d = builder.create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    input.error = "Please enter your name"
                } else {
                    keys.saveUserName(name)
                    d.dismiss()
                    Toast.makeText(this, "Hi $name!", Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog = d
        d.show()
    }

    private fun showAlarmTaskDialog() {
        dialog?.dismiss()
        val picker = TimePicker(this).apply { setIs24HourView(false) }
        val taskInput = EditText(this).apply {
            hint = "Task for nano (e.g. Open YouTube, Check battery)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(true)
        }
        val alsoSystemAlarm = CheckBox(this).apply {
            text = "Also set a phone Clock alarm"
            isChecked = true
        }
        val pad = dp(16)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, dp(4))
            addView(picker)
            addView(taskInput)
            addView(alsoSystemAlarm)
        }
        val scroll = ScrollView(this).apply { addView(layout) }
        dialog = AlertDialog.Builder(this)
            .setTitle("Custom alarm & task")
            .setView(scroll)
            .setPositiveButton("Schedule") { _, _ ->
                val hour = picker.hour
                val minute = picker.minute
                val taskText = taskInput.text.toString().trim()
                val label = taskText.ifEmpty { "nano alarm" }
                // Schedule in-app task alarm via AlarmManager.
                val cal = java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, hour)
                    set(java.util.Calendar.MINUTE, minute)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) {
                        add(java.util.Calendar.DAY_OF_YEAR, 1)
                    }
                }
                val alarmIntent = Intent(this, TaskAlarmReceiver::class.java).apply {
                    putExtra(TaskAlarmReceiver.EXTRA_TASK, taskText)
                    putExtra(TaskAlarmReceiver.EXTRA_LABEL, label)
                }
                val pi = android.app.PendingIntent.getBroadcast(
                    this,
                    (cal.timeInMillis and 0x7fff).toInt(),
                    alarmIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val am = getSystemService(android.app.AlarmManager::class.java)
                runCatching { am?.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi) }

                if (alsoSystemAlarm.isChecked) {
                    val sysAlarm = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                        putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label)
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                    }
                    runCatching { startActivity(sysAlarm) }
                }
                val formatted = String.format(java.util.Locale.getDefault(), "%02d:%02d", hour, minute)
                Toast.makeText(this, "Scheduled \"$label\" for $formatted", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (keys.userName().isBlank() && (dialog == null || dialog?.isShowing != true)) {
            showNameDialog(required = true)
            return
        }
        val alarmTask = intent?.getStringExtra(TaskAlarmReceiver.EXTRA_TASK)?.trim().orEmpty()
        if (alarmTask.isNotEmpty()) {
            intent?.removeExtra(TaskAlarmReceiver.EXTRA_TASK)
            val active = SkydiveForeground.active
            if (active != null) {
                active.runCommand(alarmTask)
            } else {
                message = "Scheduled task: $alarmTask — tap Start to run"
                refresh()
            }
        }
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
        private var message = ""

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }

    private fun startZeroKeyAgent() {
        pendingStart = false
        val ok = try {
            androidx.core.content.ContextCompat.startForegroundService(
                this,
                Intent(this, NanoForegroundAgentService::class.java)
                    .setAction(NanoForegroundAgentService.ACTION_START)
            )
            true
        } catch (e: Exception) {
            android.util.Log.w("nano", "Zero-key agent start failed", e)
            false
        }
        message = if (ok) "Nano is listening hands-free." else "Could not start Nano. Enable Nano Controls in Accessibility."
        refresh()
    }

    private fun showBrainModeDialog() {
        dialog?.dismiss()
        val modes = NvidiaKeyStore.BrainMode.entries
        val labels = modes.map { "${it.label}\n${it.description}" }.toTypedArray()
        val currentIdx = modes.indexOf(keys.brainMode()).coerceAtLeast(0)
        dialog = AlertDialog.Builder(this)
            .setTitle("Choose how Nano thinks")
            .setSingleChoiceItems(labels, currentIdx) { d, which ->
                val chosen = modes[which]
                keys.saveBrainMode(chosen)
                d.dismiss()
                if (chosen == NvidiaKeyStore.BrainMode.OFFLINE_LOCAL_LLM) {
                    showLocalModelDialog()
                } else if (chosen == NvidiaKeyStore.BrainMode.CLOUD_BYOK && !keys.hasKey) {
                    showApiKeyDialog(advanceToAccess = false)
                } else {
                    Toast.makeText(this, "Switched to ${chosen.label}", Toast.LENGTH_SHORT).show()
                }
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLocalModelDialog() {
        dialog?.dismiss()
        val installed = OnDeviceLlmBrain.listInstalledModels(this)
        val presets = OnDeviceLlmBrain.PRESETS
        val items = mutableListOf<String>()
        installed.forEach { items.add("Installed: ${it.name}") }
        presets.forEach { p -> items.add("Download: ${p.displayName} (${p.sizeHint})") }
        dialog = AlertDialog.Builder(this)
            .setTitle("Offline AI Models")
            .setItems(items.toTypedArray()) { _, idx ->
                if (idx < installed.size) {
                    keys.saveLocalModelFile(installed[idx])
                    Toast.makeText(this, "Selected ${installed[idx].name}", Toast.LENGTH_SHORT).show()
                } else {
                    val preset = presets[idx - installed.size]
                    Toast.makeText(this, "Downloading ${preset.displayName}…", Toast.LENGTH_SHORT).show()
                    Thread {
                        val brain = OnDeviceLlmBrain(applicationContext)
                        val file = kotlinx.coroutines.runBlocking {
                            brain.downloadModel(preset.downloadUrl, preset.fileName) { }
                        }
                        runOnUiThread {
                            if (file != null) {
                                keys.saveLocalModelFile(file)
                                Toast.makeText(this, "Ready: ${preset.displayName}", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this, "Download failed — check storage or network.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

}
