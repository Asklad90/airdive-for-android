package com.airdive.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.airdive.agent.R
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.core.SessionBus
import com.airdive.agent.core.SessionState
import com.airdive.agent.data.MemoryStore
import com.airdive.agent.data.PrefsManager
import com.airdive.agent.databinding.ActivityMainBinding
import com.airdive.agent.live.GeminiLiveClient
import com.airdive.agent.live.GeminiLiveProtocol
import com.airdive.agent.service.AirDiveSessionService
import com.airdive.agent.turn.SmartTurnClient
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private var testClient: GeminiLiveClient? = null
    private var activeTab = 0

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshReadinessUi()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AirDiveSessionService.start(
                context = this,
                autoHome = true,
                projectionResultCode = result.resultCode,
                projectionData = result.data
            )
        } else {
            // User declined screen-cast prompt — still start smoothly via Accessibility capture
            AirDiveSessionService.start(this, autoHome = true)
        }
        moveTaskToBack(true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)
        SessionBus.initStorage(filesDir)
        SessionBus.installCrashLogger()
        setupNavigation()
        setupInteractions()
        refreshPreferencesUi()
        observeSessionState()
    }

    override fun onResume() {
        super.onResume()
        refreshReadinessUi()
    }

    override fun onDestroy() {
        testClient?.disconnect()
        super.onDestroy()
    }

    private fun setupNavigation() {
        fun selectTab(index: Int, animate: Boolean = true) {
            activeTab = index
            val pages = listOf(binding.sectionHome, binding.sectionSettings, binding.sectionLogs)
            pages.forEachIndexed { i, page ->
                if (i == index) {
                    page.visibility = View.VISIBLE
                    if (animate) {
                        page.alpha = 0f
                        page.animate().alpha(1f).setDuration(170L).start()
                    }
                } else {
                    page.visibility = View.GONE
                }
            }
            binding.mainScroll.scrollTo(0, 0)

            val activeColor = ContextCompat.getColor(this, R.color.text_primary)
            val mutedColor = ContextCompat.getColor(this, R.color.text_muted)

            val navItems = listOf(
                binding.ivNavHome to binding.tvNavHome,
                binding.ivNavSettings to binding.tvNavSettings,
                binding.ivNavLogs to binding.tvNavLogs
            )
            navItems.forEachIndexed { i, (icon, label) ->
                val color = if (i == index) activeColor else mutedColor
                icon.setColorFilter(color)
                label.setTextColor(color)
            }
        }

        binding.navHome.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            selectTab(0)
        }
        binding.navSettings.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            selectTab(1)
        }
        binding.navLogs.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            selectTab(2)
        }
        selectTab(0, animate = false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addSpringPress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.965f).scaleY(0.965f).setDuration(90L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }
            }
            false
        }
    }

    private fun setupInteractions() {
        addSpringPress(binding.btnToggleSession)

        binding.rowApiKey.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showApiKeySheet()
        }
        binding.rowManageKeyPref.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showApiKeySheet()
        }
        binding.rowMemory.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showMemorySheet()
        }
        binding.rowBackupProvider.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showBackupProviderSheet()
        }

        binding.rowMic.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissionLauncher.launch(perms.toTypedArray())
        }

        binding.rowOverlay.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }

        binding.rowAcc.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.rowSystemSettings.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }

        binding.rowPickEngine.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showOptionPicker(
                title = "Engine Mode",
                subtitle = "Smart Turn uses 0 idle quota and rotates free Flash-Lite / Flash models automatically.",
                options = listOf(
                    PickerOption(
                        PrefsManager.ENGINE_AUTO,
                        "Auto (Live + Free Fallback)",
                        "Recommended • Uses Gemini Live and switches to Smart Turn if Live hits quota"
                    ),
                    PickerOption(
                        PrefsManager.ENGINE_SMART_TURN,
                        "Smart Turn (Max Free Quota)",
                        "0 idle burn • On-device voice + free Flash-Lite/Flash REST rotation"
                    ),
                    PickerOption(
                        PrefsManager.ENGINE_LIVE_ONLY,
                        "Gemini Live Only",
                        "Real-time WebSocket only (tighter 20/day free cap)"
                    )
                ),
                selectedValue = prefs.engineMode
            ) { chosen ->
                prefs.engineMode = chosen
                refreshPreferencesUi()
            }
        }

        binding.rowPickModel.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showOptionPicker(
                title = "Live Model",
                subtitle = "Choose the Gemini Live model powering voice & vision.",
                options = listOf(
                    PickerOption("gemini-4-live", "Gemini 4 Live", "Recommended • Fast GA on Free & Paid tiers"),
                    PickerOption("gemini-live-1", "Gemini Live 1", "Paid API tier • Flagship Live 1 (auto-falls back if free)"),
                    PickerOption("gemini-3.8-live", "Gemini 3.8 Live", "Classic low-latency Live (no thinking mode)")
                ),
                selectedValue = prefs.modelId
            ) { chosen ->
                prefs.modelId = chosen
                refreshPreferencesUi()
            }
        }

        binding.rowPickVoice.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showOptionPicker(
                title = "Voice",
                subtitle = "Select AirDive's speaking voice.",
                options = listOf(
                    PickerOption("Aoede", "Aoede", "Warm & natural"),
                    PickerOption("Puck", "Puck", "Upbeat & crisp"),
                    PickerOption("Kore", "Kore", "Clear & balanced"),
                    PickerOption("Charon", "Charon", "Calm & deep"),
                    PickerOption("Fenrir", "Fenrir", "Confident & resonant"),
                    PickerOption("Zephyr", "Zephyr", "Light & conversational")
                ),
                selectedValue = prefs.voiceName
            ) { chosen ->
                prefs.voiceName = chosen
                refreshPreferencesUi()
            }
        }

        binding.rowPickSpeed.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            showOptionPicker(
                title = "Response Mode",
                subtitle = "Instant Reflex is fastest for live phone control; thinking modes pause longer to plan.",
                options = listOf(
                    PickerOption("MINIMAL", "Instant Reflex", "Recommended • Fastest direct action (~0.4s)"),
                    PickerOption("LOW", "Balanced Thinking", "Slower • Light background reasoning before acting"),
                    PickerOption("MEDIUM", "Deep Reasoning", "Slowest • Heavy planning for complex tasks")
                ),
                selectedValue = prefs.thinkingLevel
            ) { chosen ->
                prefs.thinkingLevel = chosen
                refreshPreferencesUi()
            }
        }

        binding.swSpokenReplies.isChecked = prefs.spokenRepliesEnabled
        binding.swSpokenReplies.setOnCheckedChangeListener { v, isChecked ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            prefs.spokenRepliesEnabled = isChecked
        }

        binding.swAllowAllCommands.isChecked = prefs.allowAllCommands
        binding.swSafety.isChecked = prefs.requireSafetyConfirm

        binding.swAllowAllCommands.setOnCheckedChangeListener { v, isChecked ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            prefs.allowAllCommands = isChecked
            if (isChecked && binding.swSafety.isChecked) {
                binding.swSafety.isChecked = false
            }
        }

        binding.swSafety.setOnCheckedChangeListener { v, isChecked ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            prefs.requireSafetyConfirm = isChecked
            if (isChecked && binding.swAllowAllCommands.isChecked) {
                binding.swAllowAllCommands.isChecked = false
            }
        }

        binding.swAnnotations.isChecked = prefs.showAnnotations
        binding.swAnnotations.setOnCheckedChangeListener { v, isChecked ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            prefs.showAnnotations = isChecked
        }

        binding.swMinimalHud.isChecked = prefs.minimalHudNoOrb
        binding.swMinimalHud.setOnCheckedChangeListener { v, isChecked ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            prefs.minimalHudNoOrb = isChecked
        }

        binding.btnCopyTrace.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val trace = SessionBus.exportTraceText()
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("AirDive Trace", trace))
            Toast.makeText(this, "Session trace copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnShareTrace.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val trace = SessionBus.exportTraceText()
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "AirDive Session Trace")
                putExtra(Intent.EXTRA_TEXT, trace)
            }
            startActivity(Intent.createChooser(share, "Share AirDive Trace"))
        }

        binding.btnClearLog.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            SessionBus.clearLogs()
        }

        binding.btnToggleSession.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val state = SessionBus.snapshot.value.state
            if (state != SessionState.IDLE && state != SessionState.ERROR) {
                AirDiveSessionService.stop(this)
                return@setOnClickListener
            }

            if (prefs.apiKey.isBlank() && prefs.backupApiKey.isBlank()) {
                showApiKeySheet()
                return@setOnClickListener
            }
            if (!hasMicPermission()) {
                binding.rowMic.performClick()
                return@setOnClickListener
            }
            if (!prefs.minimalHudNoOrb && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Allow Floating Orb over other apps (or enable Minimal HUD)", Toast.LENGTH_SHORT).show()
                binding.rowOverlay.performClick()
                return@setOnClickListener
            }
            if (!AirDiveAccessibilityService.isConnected()) {
                Toast.makeText(this, "Turn on AirDive in Accessibility Settings", Toast.LENGTH_SHORT).show()
                binding.rowAcc.performClick()
                return@setOnClickListener
            }

            try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            } catch (_: Exception) {
                AirDiveSessionService.start(this, autoHome = true)
                moveTaskToBack(true)
            }
        }
    }

    private data class PickerOption(
        val value: String,
        val title: String,
        val subtitle: String
    )

    private fun showOptionPicker(
        title: String,
        subtitle: String?,
        options: List<PickerOption>,
        selectedValue: String,
        onSelected: (String) -> Unit
    ) {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_picker, null)
        view.findViewById<TextView>(R.id.tvPickerTitle).text = title
        val subTv = view.findViewById<TextView>(R.id.tvPickerSubtitle)
        if (!subtitle.isNullOrBlank()) {
            subTv.text = subtitle
            subTv.visibility = View.VISIBLE
        }

        val container = view.findViewById<LinearLayout>(R.id.pickerOptionsContainer)
        val density = resources.displayMetrics.density

        options.forEachIndexed { idx, opt ->
            val isSelected = opt.value.equals(selectedValue, ignoreCase = true)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((14 * density).toInt(), (13 * density).toInt(), (14 * density).toInt(), (13 * density).toInt())
                background = ContextCompat.getDrawable(
                    this@MainActivity,
                    if (isSelected) R.drawable.bg_input else android.R.color.transparent
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = (6 * density).toInt()
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = opt.title
                textSize = 15f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            })
            textCol.addView(TextView(this).apply {
                text = opt.subtitle
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            })
            row.addView(textCol)

            if (isSelected) {
                row.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.accent_blue))
                    layoutParams = LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt())
                })
            }

            row.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onSelected(opt.value)
                dialog.dismiss()
            }
            container.addView(row)
        }

        dialog.setContentView(view)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundResource(android.R.color.transparent)
        }
        dialog.show()
    }

    private val memoryStore by lazy { MemoryStore(this) }

    private fun refreshMemoryRow() {
        val n = memoryStore.list().size
        binding.tvPrefMemory.text = if (n == 0) "Empty" else "$n saved"
    }

    private fun showMemorySheet() {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_memory, null)
        val list = view.findViewById<LinearLayout>(R.id.memoryList)
        val etName = view.findViewById<EditText>(R.id.etMemoryName)
        val etText = view.findViewById<EditText>(R.id.etMemoryText)
        val cbSecret = view.findViewById<android.widget.CheckBox>(R.id.cbMemorySecret)
        val btnSave = view.findViewById<TextView>(R.id.btnMemorySave)
        addSpringPress(btnSave)

        fun rebuild() {
            list.removeAllViews()
            memoryStore.list().forEach { e ->
                val row = TextView(this).apply {
                    text = if (e.secret) "\uD83D\uDD12 ${e.name}  \u2022\u2022\u2022\u2022   (tap to edit, hold to delete)"
                    else "${e.name}: ${e.text.take(60)}   (tap to edit, hold to delete)"
                    setTextColor(getColor(R.color.text_primary))
                    textSize = 13.5f
                    setPadding(0, 12, 0, 12)
                    setOnClickListener {
                        etName.setText(e.name)
                        etText.setText(memoryStore.displayText(e))
                        cbSecret.isChecked = e.secret
                    }
                    setOnLongClickListener {
                        memoryStore.delete(e.name)
                        rebuild()
                        refreshMemoryRow()
                        true
                    }
                }
                list.addView(row)
            }
        }
        rebuild()

        btnSave.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val name = etName.text?.toString()?.trim().orEmpty()
            val text = etText.text?.toString()?.trim().orEmpty()
            if (name.isEmpty() || text.isEmpty()) {
                Toast.makeText(this, "Enter a name and what to remember", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            memoryStore.save(name, text, cbSecret.isChecked)
            etName.setText("")
            etText.setText("")
            cbSecret.isChecked = false
            rebuild()
            refreshMemoryRow()
            Toast.makeText(this, "Saved. Applies to your next session.", Toast.LENGTH_SHORT).show()
        }

        dialog.setContentView(view)
        dialog.show()
    }

    private fun showApiKeySheet() {
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_api_key, null)
        val etKey = view.findViewById<EditText>(R.id.etSheetApiKey)
        val btnSave = view.findViewById<TextView>(R.id.btnSheetSaveKey)
        val btnTest = view.findViewById<TextView>(R.id.btnSheetTestKey)
        val btnGet = view.findViewById<TextView>(R.id.btnSheetGetKey)

        etKey.setText(prefs.apiKey)
        addSpringPress(btnSave)

        btnSave.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val key = etKey.text?.toString()?.trim().orEmpty()
            prefs.apiKey = key
            refreshReadinessUi()
            Toast.makeText(this, if (key.isNotEmpty()) "API key saved" else "API key cleared", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        btnGet.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
        }

        btnTest.setOnClickListener {
            val key = etKey.text?.toString()?.trim().orEmpty().ifEmpty { prefs.apiKey }
            if (key.isBlank()) {
                Toast.makeText(this, "Paste your Gemini API key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.apiKey = key
            refreshReadinessUi()
            btnTest.text = "Testing..."
            btnTest.isEnabled = false
            testLiveConnection(key) { success, msg ->
                btnTest.text = "Test Connection"
                btnTest.isEnabled = true
                Toast.makeText(this, msg, if (success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                if (success) dialog.dismiss()
            }
        }

        dialog.setContentView(view)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundResource(android.R.color.transparent)
        }
        dialog.show()
    }

    private fun showBackupProviderSheet() {
        val dialog = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundResource(R.drawable.bg_card)
        }

        root.addView(TextView(this).apply {
            text = "Free Backup Provider (Optional)"
            textSize = 18f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        })
        root.addView(TextView(this).apply {
            text = "Used automatically if all free Gemini models hit quota. Works with OpenRouter (:free) or Groq — no card required."
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            setPadding(0, (6 * density).toInt(), 0, (14 * density).toInt())
        })

        fun makeInput(hintText: String, initial: String, isSecret: Boolean = false): EditText {
            return EditText(this).apply {
                hint = hintText
                setText(initial)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                setBackgroundResource(R.drawable.bg_input)
                setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
                textSize = 14f
                isSingleLine = true
                if (isSecret) {
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
            }
        }

        val etUrl = makeInput("Endpoint URL", prefs.backupBaseUrl)
        val etModel = makeInput("Model ID", prefs.backupModelId)
        val etKey = makeInput("Paste OpenRouter or Groq API Key", prefs.backupApiKey, isSecret = true)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * density).toInt() }
        }
        fun makePresetBtn(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue))
            setBackgroundResource(R.drawable.bg_input)
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = (8 * density).toInt() }
            setOnClickListener { onClick() }
        }
        presetRow.addView(makePresetBtn("OpenRouter Free") {
            etUrl.setText("https://openrouter.ai/api/v1/chat/completions")
            etModel.setText("google/gemma-4-31b-it:free")
        })
        presetRow.addView(makePresetBtn("Groq Free") {
            etUrl.setText("https://api.groq.com/openai/v1/chat/completions")
            etModel.setText("meta-llama/llama-4-scout-17b-16e-instruct")
        })

        val btnSave = TextView(this).apply {
            text = "Save Backup Provider"
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.bg_deep))
            setBackgroundResource(R.drawable.bg_primary_btn)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (48 * density).toInt()
            ).apply { topMargin = (6 * density).toInt() }
            setOnClickListener {
                prefs.backupBaseUrl = etUrl.text?.toString()?.trim().orEmpty()
                prefs.backupModelId = etModel.text?.toString()?.trim().orEmpty()
                prefs.backupApiKey = etKey.text?.toString()?.trim().orEmpty()
                refreshPreferencesUi()
                refreshReadinessUi()
                Toast.makeText(
                    this@MainActivity,
                    if (prefs.backupApiKey.isNotBlank()) "Backup provider saved" else "Backup provider cleared",
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        }

        root.addView(presetRow)
        root.addView(etUrl)
        root.addView(etModel)
        root.addView(etKey)
        root.addView(btnSave)

        dialog.setContentView(root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundResource(android.R.color.transparent)
        }
        dialog.show()
    }

    private fun testLiveConnection(apiKey: String, onResult: (Boolean, String) -> Unit) {
        SessionBus.log("Verifying Gemini API key (0 quota used)...")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                SmartTurnClient().testGeminiKey(apiKey)
            }
            SessionBus.log("Key check: ${res.summary}")
            onResult(res.ok, res.summary)
        }
    }

    private fun refreshPreferencesUi() {
        binding.tvPrefEngine.text = when (prefs.engineMode) {
            PrefsManager.ENGINE_SMART_TURN -> "Smart Turn (Max Free)"
            PrefsManager.ENGINE_LIVE_ONLY -> "Gemini Live Only"
            else -> "Auto (Free Fallback)"
        }
        binding.tvPrefModel.text = when (prefs.modelId) {
            "gemini-live-1" -> "Gemini Live 1"
            "gemini-4-live" -> "Gemini 4 Live"
            "gemini-3.8-live" -> "Gemini 3.8 Live"
            else -> prefs.modelId
        }
        binding.tvPrefVoice.text = prefs.voiceName
        binding.tvPrefSpeed.text = when (prefs.thinkingLevel.uppercase()) {
            "MINIMAL" -> "Instant Reflex"
            "LOW" -> "Balanced Thinking"
            "MEDIUM" -> "Deep Reasoning"
            else -> prefs.thinkingLevel
        }
        refreshMemoryRow()
        binding.tvPrefBackup.text = if (prefs.backupApiKey.isNotBlank()) {
            prefs.backupModelId.substringAfterLast('/').take(20)
        } else {
            "Not set"
        }
    }

    private fun observeSessionState() {
        lifecycleScope.launch {
            SessionBus.snapshot.collect { snap ->
                binding.heroOrb.update(snap.state, SessionBus.micLevel.value)

                val running = snap.state != SessionState.IDLE && snap.state != SessionState.ERROR
                if (running) {
                    binding.btnToggleSession.text = getString(R.string.stop_live_session)
                    binding.btnToggleSession.setBackgroundResource(R.drawable.bg_stop_btn)
                    binding.btnToggleSession.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    binding.tvHeroStatus.text = when (snap.state) {
                        SessionState.LISTENING -> snap.statusText.ifBlank { "Listening live" }
                        SessionState.SPEAKING -> "Speaking"
                        SessionState.ACTING -> snap.statusText
                        SessionState.THINKING -> snap.statusText.ifBlank { "Thinking..." }
                        SessionState.CONNECTING -> snap.statusText
                        SessionState.PAUSED -> "Session paused"
                        else -> snap.statusText
                    }
                } else {
                    binding.btnToggleSession.text = getString(R.string.start_live_session)
                    binding.btnToggleSession.setBackgroundResource(R.drawable.bg_primary_btn)
                    binding.btnToggleSession.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.bg_deep))
                    updateIdleHeroStatus()
                }
            }
        }
        lifecycleScope.launch {
            SessionBus.micLevel.collect { level ->
                binding.heroOrb.update(SessionBus.snapshot.value.state, level)
            }
        }
        lifecycleScope.launch {
            SessionBus.logs.collect { logs ->
                binding.tvLogs.text = if (logs.isEmpty()) {
                    "No session activity yet."
                } else {
                    logs.takeLast(120).joinToString("\n")
                }
            }
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun countReadySteps(): Int {
        var c = 0
        if (prefs.apiKey.isNotBlank() || prefs.backupApiKey.isNotBlank()) c++
        if (hasMicPermission()) c++
        if (Settings.canDrawOverlays(this)) c++
        if (AirDiveAccessibilityService.isConnected()) c++
        return c
    }

    private fun updateIdleHeroStatus() {
        val ready = countReadySteps()
        binding.tvHeroStatus.text = if (ready == 4) {
            "Ready to assist"
        } else {
            val left = 4 - ready
            "$left setup ${if (left == 1) "step" else "steps"} remaining"
        }
    }

    private fun refreshReadinessUi() {
        val emerald = ContextCompat.getColor(this, R.color.accent_emerald)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        val muted = ContextCompat.getColor(this, R.color.text_muted)

        fun applyRowState(
            ok: Boolean,
            statusView: TextView,
            okText: String,
            pendingText: String,
            trailingIcon: ImageView
        ) {
            statusView.text = if (ok) okText else pendingText
            statusView.setTextColor(if (ok) emerald else secondary)
            trailingIcon.setImageResource(if (ok) R.drawable.ic_check else R.drawable.ic_chevron_right)
            trailingIcon.setColorFilter(if (ok) emerald else muted)
        }

        applyRowState(
            prefs.apiKey.isNotBlank(),
            binding.tvKeyStatus,
            "Connected",
            "Add key to connect",
            binding.ivKeyCheck
        )
        applyRowState(
            hasMicPermission(),
            binding.tvMicStatus,
            "Allowed",
            "Allow live voice",
            binding.ivMicCheck
        )
        applyRowState(
            Settings.canDrawOverlays(this),
            binding.tvOverlayStatus,
            "Enabled",
            "Display over apps",
            binding.ivOverlayCheck
        )
        applyRowState(
            AirDiveAccessibilityService.isConnected(),
            binding.tvAccStatus,
            "Active",
            "Enable in Accessibility",
            binding.ivAccCheck
        )
        applyRowState(
            Settings.System.canWrite(this),
            binding.tvSystemSettingsStatus,
            "Full access enabled",
            "Optional • Direct brightness control",
            binding.ivSystemSettingsCheck
        )

        binding.tvSetupFootnote.visibility = if (AirDiveAccessibilityService.isConnected()) View.GONE else View.VISIBLE

        val state = SessionBus.snapshot.value.state
        if (state == SessionState.IDLE || state == SessionState.ERROR) {
            updateIdleHeroStatus()
        }
    }
}
