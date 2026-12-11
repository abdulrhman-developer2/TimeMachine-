package com.abdulrhman.timemachine

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

/**
 * Settings for the automatic recording flow, stored in SharedPreferences.
 *
 * - autoResume (default ON): after boot / unlock / an interrupted session,
 *   the app reminds the user to resume recording with one tap on a
 *   notification. That tap opens MainActivity, which asks for the system
 *   screen-capture consent — the user still confirms it himself.
 * - PROJECT_MEDIA pre-grant: checked live via AppOpsManager. When it is
 *   allowed (one ADB command the user runs himself from a computer, see
 *   SetupActivity), createScreenCaptureIntent returns RESULT_OK
 *   immediately with no dialog at all — that is what makes recording
 *   effectively one-tap. Without it, the dialog appears every session.
 *
 * Deliberately NOT here: there is no code that clicks, confirms, or
 * dismisses any system dialog on the user's behalf. No AccessibilityService
 * exists in this app at all.
 */
object Prefs {
    private const val NAME = "timemachine"
    private const val KEY_AUTO_RESUME = "auto_resume"
    private const val KEY_OCR_ENABLED = "ocr_enabled"
    private const val KEY_LANGUAGE_CODE = "language_code"
    private const val KEY_LANGUAGE_CHOSEN = "language_chosen"

    /** 0.1.5: the language the user picked in the first-launch picker
     * (one of LocaleHelper.SUPPORTED codes), or null if they have not
     * picked yet. Stored separately from the code so a saved code is
     * never confused with "no choice made". */
    fun languageCode(context: Context): String? =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_CODE, null)

    fun isLanguageChosen(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LANGUAGE_CHOSEN, false)

    fun setLanguage(context: Context, code: String) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LANGUAGE_CODE, code)
            .putBoolean(KEY_LANGUAGE_CHOSEN, true).apply()
    }

    /** 0.1.4: on-screen text indexing (ML Kit OCR, Latin script only).
     * Default ON — indexing runs in the background when the search
     * screen is opened, and can be switched off here. */
    fun ocrEnabled(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_OCR_ENABLED, true)

    fun setOcrEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_OCR_ENABLED, value).apply()
    }

    fun autoResume(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_RESUME, true)

    fun setAutoResume(context: Context, value: Boolean) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_RESUME, value).apply()
    }

    /** True when `adb shell appops set <pkg> PROJECT_MEDIA allow` was granted. */
    fun projectMediaGranted(context: Context): Boolean = try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        ops.checkOpNoThrow(
            "android:project_media",
            Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    /** The exact ADB command that pre-approves screen capture for this app. */
    fun projectMediaAdbCommand(context: Context): String =
        "adb shell appops set --user 0 ${context.packageName} PROJECT_MEDIA allow"
}
