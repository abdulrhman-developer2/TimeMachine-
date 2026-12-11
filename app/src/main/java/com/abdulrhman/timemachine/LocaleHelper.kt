package com.abdulrhman.timemachine

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * Language support (0.1.5) — the 10 launch languages.
 *
 * The user's choice is saved in Prefs. Every Activity extends
 * BaseActivity, which wraps its base context with the chosen locale
 * before resources are loaded, so the whole UI — including RTL
 * layout direction for Arabic — follows the choice. Locale.setDefault
 * is also set, so dates, times and numbers (SimpleDateFormat,
 * String.format) format in the chosen language.
 *
 * If the user has not picked yet, the device language is used when it
 * is one of the 10; otherwise English. The first-launch picker
 * (LanguageActivity) is what makes the choice explicit.
 */
object LocaleHelper {

    data class AppLanguage(val code: String, val nativeName: String, val locale: Locale)

    val SUPPORTED: List<AppLanguage> = listOf(
        AppLanguage("ar", "العربية", Locale("ar")),
        AppLanguage("en", "English", Locale.ENGLISH),
        AppLanguage("es", "Español", Locale("es")),
        AppLanguage("fr", "Français", Locale.FRENCH),
        AppLanguage("de", "Deutsch", Locale.GERMAN),
        AppLanguage("pt", "Português", Locale("pt")),
        AppLanguage("ru", "Русский", Locale("ru")),
        AppLanguage("tr", "Türkçe", Locale("tr")),
        AppLanguage("hi", "हिन्दी", Locale("hi")),
        AppLanguage("zh", "中文", Locale.SIMPLIFIED_CHINESE),
    )

    fun forCode(code: String?): AppLanguage =
        SUPPORTED.firstOrNull { it.code == code } ?: SUPPORTED[1] // English

    /** The language to use right now: saved choice, else device, else English. */
    fun current(context: Context): AppLanguage {
        val saved = Prefs.languageCode(context)
        if (saved != null) return forCode(saved)
        val device = Locale.getDefault().language
        return SUPPORTED.firstOrNull { it.code == device } ?: SUPPORTED[1]
    }

    /** Device language if it is one of the 10, for the picker's highlight. */
    fun deviceSuggestion(): AppLanguage? {
        val device = Locale.getDefault().language
        return SUPPORTED.firstOrNull { it.code == device }
    }

    /** Wrap a context so its resources resolve in [language]'s locale. */
    fun wrap(context: Context, language: AppLanguage): Context {
        Locale.setDefault(language.locale)
        val config = Configuration(context.resources.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocale(language.locale)
            config.setLocales(LocaleList(language.locale))
        } else {
            @Suppress("DEPRECATION")
            config.locale = language.locale
        }
        @Suppress("DEPRECATION")
        context.resources.updateConfiguration(config, context.resources.displayMetrics)
        return context.createConfigurationContext(config)
    }

    fun wrapCurrent(context: Context): Context = wrap(context, current(context))
}
