package com.arslan.textgrab

// Entry point + diagnostics for floating mode (v3): shows version and
// permission/capture status, starts the bubble, can trigger a capture
// without the bubble, and shows/copies the floating log. This separates
// "touch never reaches the bubble" from "capture/OCR pipeline fails".

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class FloatingToggleActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { buildUi() } catch (e: Throwable) {
            // Never die silently on launch: show the error on screen.
            runCatching {
                setContentView(TextView(this).apply {
                    textSize = 16f; setPadding(32, 32, 32, 32)
                    text = "Floating screen error:\n" + e.javaClass.simpleName + ": " + e.message
                })
            }
        }
    }

    private fun buildUi() {
        status = TextView(this).apply { textSize = 16f; setPadding(32, 32, 32, 16) }
        logView = TextView(this).apply { textSize = 12f; setPadding(32, 16, 32, 32) }
        fun btn(label: String, action: () -> Unit) = Button(this).apply {
            text = label; setOnClickListener { runCatching { action() }.onFailure { e -> Toast.makeText(this@FloatingToggleActivity, e.javaClass.simpleName + ": " + e.message, Toast.LENGTH_LONG).show() } } }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(btn("Start bubble") { startBubble() })
            addView(btn("Test capture now (no bubble tap)") {
                if (!FloatingService.canDraw(this@FloatingToggleActivity)) { startBubble(); return@btn }
                FloatingService.start(this@FloatingToggleActivity)
                startService(Intent(this@FloatingToggleActivity, FloatingService::class.java)
                    .setAction(FloatingService.ACTION_TEST))
                Toast.makeText(this@FloatingToggleActivity,
                    "Test sent — watch for Capturing screen…", Toast.LENGTH_LONG).show()
            })
            addView(btn("Allow display over other apps") {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            })
            addView(btn("Open Accessibility settings") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(btn("Copy log") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("floating log", logText()))
                Toast.makeText(this@FloatingToggleActivity, "Log copied", Toast.LENGTH_SHORT).show()
            })
            addView(btn("Refresh") { refresh() })
            addView(btn("Open Tata settings (engines / language)") {
                runCatching { startActivity(android.content.Intent(this@FloatingToggleActivity, MainActivity::class.java)) }
            })
            val geminiConfig = EngineSettings.config(this@FloatingToggleActivity, EngineSettings.GEMINI)
            val keyField = EditText(this@FloatingToggleActivity).apply {
                hint = "Gemini API key (stored only on this device)"
                setText(geminiConfig.key); inputType = 129 // password
            }
            val modelField = EditText(this@FloatingToggleActivity).apply {
                hint = "Gemini model"; setText(geminiConfig.model)
            }
            addView(TextView(this@FloatingToggleActivity).apply {
                text = "Translation engine: ML Kit (on-device) or Gemini. Privacy: when Gemini is on, screen text is sent to Google. Key is stored only on this device, never logged. Any Gemini error falls back to ML Kit."
                setPadding(32, 24, 32, 8)
            })
            addView(keyField); addView(modelField)
            addView(btn("Use Gemini") {
                EngineSettings.saveConfig(this@FloatingToggleActivity, EngineSettings.GEMINI,
                    "https://generativelanguage.googleapis.com/v1beta/openai",
                    modelField.text.toString().ifBlank { "gemini-3.5-flash-lite" },
                    keyField.text.toString())
                EngineSettings.select(this@FloatingToggleActivity, EngineSettings.GEMINI)
                Toast.makeText(this@FloatingToggleActivity, "Gemini selected", Toast.LENGTH_SHORT).show(); refresh()
            })
            addView(btn("Use ML Kit (on-device)") {
                EngineSettings.select(this@FloatingToggleActivity, EngineSettings.ON_DEVICE)
                Toast.makeText(this@FloatingToggleActivity, "ML Kit selected", Toast.LENGTH_SHORT).show(); refresh()
            })
            val (reqLimit, tokLimit) = runCatching { GeminiQuota.limits(this@FloatingToggleActivity) }
                .getOrDefault(GeminiQuota.DEFAULT_DAILY_REQUESTS to GeminiQuota.DEFAULT_DAILY_TOKENS)
            val reqLimitField = EditText(this@FloatingToggleActivity).apply {
                hint = "Daily request limit (estimate)"; setText(reqLimit.toString()); inputType = 2
            }
            val tokLimitField = EditText(this@FloatingToggleActivity).apply {
                hint = "Daily token budget (estimate)"; setText(tokLimit.toString()); inputType = 2
            }
            addView(TextView(this@FloatingToggleActivity).apply {
                text = "Gemini daily quota limits (editable estimates; Google free limits vary by model/account):"
                setPadding(32, 24, 32, 8)
            })
            addView(reqLimitField); addView(tokLimitField)
            addView(btn("Save quota limits") {
                GeminiQuota.setLimits(this@FloatingToggleActivity,
                    reqLimitField.text.toString().toLongOrNull() ?: GeminiQuota.DEFAULT_DAILY_REQUESTS,
                    tokLimitField.text.toString().toLongOrNull() ?: GeminiQuota.DEFAULT_DAILY_TOKENS)
                Toast.makeText(this@FloatingToggleActivity, "Quota limits saved", Toast.LENGTH_SHORT).show(); refresh()
            })
            addView(logView)
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() { super.onResume(); if (::status.isInitialized) runCatching { refresh() } }

    private fun startBubble() {
        when {
            !FloatingService.canDraw(this) -> {
                Toast.makeText(this, "Allow TextGrab to display over other apps", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            }
            !ScreenCapture.isEnabled(this) -> {
                Toast.makeText(this, R.string.a11y_not_ready, Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            else -> FloatingService.start(this)
        }
        refresh()
    }

    private fun logText(): String = runCatching {
        File(filesDir, "floating-errors.txt").readText().lines().takeLast(40).joinToString("\n")
    }.getOrDefault("(no log yet)")

    private fun refresh() {
        status.text = "Tata OCR Translator floating ${FloatingService.VERSION}\n" +
            "Engine: ${runCatching { EngineSettings.selectedId(this) }.getOrElse { "error" }}\n" +
            "Display over apps: ${runCatching { FloatingService.canDraw(this) }.getOrElse { "error: " + it.message }}\n" +
            "Capture accessibility enabled: ${runCatching { ScreenCapture.isEnabled(this) }.getOrElse { "error: " + it.message }}\n" +
            "Capture service connected: ${runCatching { CaptureService.instance.value != null }.getOrElse { "error: " + it.message }}\n" +
            runCatching { GeminiQuota.summary(this) }.getOrElse { "Gemini quota: error" }
        logView.text = logText()
    }
}
