package com.chatrizz.app.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.chatrizz.app.R
import com.chatrizz.app.data.PrefsManager
import com.chatrizz.app.data.ReplyThemes
import com.chatrizz.app.databinding.ActivityMainBinding
import com.chatrizz.app.network.GroqClient
import com.chatrizz.app.network.GroqResult
import com.chatrizz.app.service.ChatRizzAccessibilityService
import com.google.android.material.chip.Chip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private val groqClient = GroqClient()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)

        setupServiceSection()
        setupGroqSection()
        setupToneSection()
        setupThemeSection()
        setupStyleSection()
    }

    override fun onResume() {
        super.onResume()
        if (prefs.bubbleDismissedUntilAppOpen && prefs.overlayEnabled) {
            prefs.bubbleDismissedUntilAppOpen = false
            Toast.makeText(this, "Floating bubble restored", Toast.LENGTH_SHORT).show()
        }
        ChatRizzAccessibilityService.setMainActivityVisible(true)
        updateServiceStatusUi()
        // Sync selected theme in case user switched it from the floating overlay
        selectActiveThemeChip()
    }

    override fun onPause() {
        ChatRizzAccessibilityService.setMainActivityVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupServiceSection() {
        binding.btnEnableAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnOpenAppInfo.setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        }

        binding.switchOverlay.isChecked = prefs.overlayEnabled
        binding.switchOverlay.setOnCheckedChangeListener { _, isChecked ->
            prefs.overlayEnabled = isChecked
            if (isChecked) {
                prefs.bubbleDismissedUntilAppOpen = false
            }
            ChatRizzAccessibilityService.refreshOverlayVisibility()
        }
    }

    private fun updateServiceStatusUi() {
        val active = ChatRizzAccessibilityService.isRunning()
        if (active) {
            binding.tvServiceBadge.text = "Active"
            binding.tvServiceBadge.setTextColor(getColor(R.color.status_ok))
            binding.tvServiceBadge.setBackgroundColor(getColor(R.color.status_ok_bg))
            binding.btnEnableAccessibility.text = "Manage Accessibility"
            binding.tvServiceHint.text =
                "ChatRizz is ready. Open any chat app (WhatsApp, Instagram, Hinge, etc.) and tap the floating sparkle button."
        } else {
            binding.tvServiceBadge.text = "Not Enabled"
            binding.tvServiceBadge.setTextColor(getColor(R.color.status_warn))
            binding.tvServiceBadge.setBackgroundColor(getColor(R.color.status_warn_bg))
            binding.btnEnableAccessibility.text = "Enable Accessibility"
            binding.tvServiceHint.text =
                "Enable ChatRizz in Accessibility Settings. On Android 13+, if it's grayed out, tap App Info -> 3-dots menu -> Allow restricted settings first."
        }
    }

    private fun setupGroqSection() {
        binding.etApiKey.setText(prefs.groqApiKey)
        binding.etApiKey.doAfterTextChanged { text ->
            prefs.groqApiKey = text?.toString().orEmpty()
        }

        val modelIds = ReplyThemes.groqModels.map { it.first }
        val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, modelIds)
        binding.actvModel.setAdapter(adapter)
        binding.actvModel.setText(prefs.model, false)
        binding.actvModel.doAfterTextChanged { text ->
            val value = text?.toString()?.trim().orEmpty()
            if (value.isNotEmpty()) {
                prefs.model = value
            }
        }

        binding.btnTestKey.setOnClickListener {
            val key = binding.etApiKey.text?.toString().orEmpty().trim()
            val model = binding.actvModel.text?.toString().orEmpty().trim()
            prefs.groqApiKey = key
            if (model.isNotEmpty()) prefs.model = model

            binding.btnTestKey.isEnabled = false
            binding.tvTestStatus.setTextColor(getColor(R.color.text_secondary))
            binding.tvTestStatus.text = "Testing Groq API..."

            uiScope.launch {
                when (val result = groqClient.testConnection(key, prefs.model)) {
                    is GroqResult.Success -> {
                        binding.tvTestStatus.setTextColor(getColor(R.color.status_ok))
                        binding.tvTestStatus.text = "Connected (${result.latencyMs} ms)"
                    }

                    is GroqResult.Error -> {
                        binding.tvTestStatus.setTextColor(getColor(R.color.status_err))
                        binding.tvTestStatus.text = result.message
                    }
                }
                binding.btnTestKey.isEnabled = true
            }
        }
    }

    private fun setupToneSection() {
        binding.etGlobalTonePrompt.setText(prefs.globalTonePrompt)
        binding.etGlobalTonePrompt.doAfterTextChanged { text ->
            prefs.globalTonePrompt = text?.toString().orEmpty()
            updateToneBadge()
        }

        binding.switchToneOverridesTheme.isChecked = prefs.toneOverridesTheme
        binding.switchToneOverridesTheme.setOnCheckedChangeListener { _, checked ->
            prefs.toneOverridesTheme = checked
            updateToneBadge()
        }

        binding.btnClearTone.setOnClickListener {
            binding.etGlobalTonePrompt.setText("")
            prefs.globalTonePrompt = ""
            updateToneBadge()
        }

        updateToneBadge()
    }

    private fun updateToneBadge() {
        val hasPrompt = prefs.globalTonePrompt.isNotBlank()
        if (hasPrompt) {
            binding.tvToneBadge.text = if (prefs.toneOverridesTheme) "Override Active" else "Active"
            binding.tvToneBadge.setTextColor(getColor(R.color.status_ok))
            binding.tvToneBadge.setBackgroundColor(getColor(R.color.status_ok_bg))
            binding.btnClearTone.isEnabled = true
        } else {
            binding.tvToneBadge.text = "Not Set"
            binding.tvToneBadge.setTextColor(getColor(R.color.text_secondary))
            binding.tvToneBadge.setBackgroundColor(getColor(R.color.bg_card))
            binding.btnClearTone.isEnabled = false
        }
    }

    private fun setupThemeSection() {
        val chipGroup = binding.chipGroupThemes
        chipGroup.removeAllViews()

        val chipBgStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.accent), getColor(R.color.bg_card))
        )
        val chipTextStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.text_primary), getColor(R.color.text_secondary))
        )

        ReplyThemes.presets.forEach { theme ->
            val chip = Chip(this).apply {
                id = android.view.View.generateViewId()
                tag = theme.id
                text = theme.label
                isCheckable = true
                chipBackgroundColor = chipBgStates
                setTextColor(chipTextStates)
                chipStrokeWidth = 2f
                chipStrokeColor = ColorStateList.valueOf(getColor(R.color.border_subtle))
            }
            chipGroup.addView(chip)
        }

        chipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = group.findViewById<Chip>(checkedId)
            val themeId = chip?.tag as? String ?: return@setOnCheckedStateChangeListener
            prefs.selectedThemeId = themeId
            updateThemeDescription()
        }

        selectActiveThemeChip()

        binding.etCustomTheme.setText(prefs.customThemePrompt)
        binding.etCustomTheme.doAfterTextChanged { text ->
            prefs.customThemePrompt = text?.toString().orEmpty()
        }
    }

    private fun selectActiveThemeChip() {
        val activeId = prefs.selectedThemeId
        val chipGroup = binding.chipGroupThemes
        for (i in 0 until chipGroup.childCount) {
            val chip = chipGroup.getChildAt(i) as? Chip ?: continue
            if (chip.tag == activeId) {
                if (!chip.isChecked) chip.isChecked = true
                break
            }
        }
        updateThemeDescription()
    }

    private fun updateThemeDescription() {
        binding.tvThemeDescription.text = prefs.getActiveTheme().description
    }

    private fun setupStyleSection() {
        binding.switchShortReplies.isChecked = prefs.shortReplies
        binding.switchShortReplies.setOnCheckedChangeListener { _, checked ->
            prefs.shortReplies = checked
        }

        binding.switchLowercase.isChecked = prefs.useLowercase
        binding.switchLowercase.setOnCheckedChangeListener { _, checked ->
            prefs.useLowercase = checked
        }

        binding.switchEmojis.isChecked = prefs.useEmojis
        binding.switchEmojis.setOnCheckedChangeListener { _, checked ->
            prefs.useEmojis = checked
        }

        binding.switchAutoPaste.isChecked = prefs.autoPasteEnabled
        binding.switchAutoPaste.setOnCheckedChangeListener { _, checked ->
            prefs.autoPasteEnabled = checked
        }

        val initialButtonId = when (prefs.replyCount) {
            2 -> R.id.btnCount2
            4 -> R.id.btnCount4
            else -> R.id.btnCount3
        }
        binding.toggleReplyCount.check(initialButtonId)
        binding.toggleReplyCount.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.replyCount = when (checkedId) {
                R.id.btnCount2 -> 2
                R.id.btnCount4 -> 4
                else -> 3
            }
        }
    }
}
