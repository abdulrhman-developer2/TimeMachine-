package com.abdulrhman.timemachine

import android.app.Activity
import android.content.Context

/**
 * Base for every screen (0.1.5): applies the user's chosen language
 * before any resource is loaded, so layouts, strings, dates and RTL
 * direction all follow the choice.
 */
open class BaseActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapCurrent(newBase))
    }
}
