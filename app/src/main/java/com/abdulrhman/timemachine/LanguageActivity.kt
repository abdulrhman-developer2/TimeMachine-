package com.abdulrhman.timemachine

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * First-launch language picker (0.1.5).
 *
 * Shown before Setup when the user has not picked a language yet.
 * Lists all 10 languages in their own native names — those names are
 * proper nouns, so they are the same in every language and are built
 * in code, not translated. The title/subtitle come from string
 * resources, so they show in the device language (or the Arabic
 * default) until a choice is made.
 *
 * The device language is highlighted with a ✓ when it is one of the
 * 10; otherwise nothing is pre-highlighted and English is the
 * fallback. One tap saves the choice, applies it immediately, and
 * opens the main screen in the new language. The same screen is
 * reused from Settings ("Change language") — recordings are files on
 * disk and are untouched by a language change.
 */
class LanguageActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_language)

        val title = findViewById<TextView>(R.id.languageTitle)
        title.text = getString(R.string.language_title)
        val subtitle = findViewById<TextView>(R.id.languageSubtitle)
        subtitle.text = getString(R.string.language_subtitle)

        val suggestion = LocaleHelper.deviceSuggestion()
        if (suggestion != null) {
            val hint = findViewById<TextView>(R.id.languageDeviceHint)
            hint.text = getString(R.string.language_device_suggestion, suggestion.nativeName)
            hint.visibility = android.view.View.VISIBLE
        }

        val container = findViewById<LinearLayout>(R.id.languageList)
        val current = LocaleHelper.current(this)
        for (lang in LocaleHelper.SUPPORTED) {
            val button = Button(this).apply {
                val mark = if (lang.code == suggestion?.code) " ✓" else ""
                val here = if (Prefs.isLanguageChosen(this@LanguageActivity) &&
                    lang.code == current.code
                ) " ●" else ""
                text = lang.nativeName + mark + here
                textSize = 18f
                gravity = Gravity.CENTER
                setOnClickListener { choose(lang.code) }
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 16 }
            container.addView(button, params)
        }
    }

    private fun choose(code: String) {
        Prefs.setLanguage(this, code)
        // Recreate the whole task in the new language: the main screen
        // is rebuilt from scratch, so every string, date and layout
        // direction follows the choice.
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
    }
}
