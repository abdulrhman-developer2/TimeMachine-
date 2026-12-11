package com.abdulrhman.timemachine

import android.app.Activity
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * One-screen setup for the closest-to-automatic recording flow the
 * platform allows.
 *
 * The honest order of what makes recording automatic, strongest first:
 *  1. PROJECT_MEDIA pre-grant via ADB (one command the user runs himself
 *     from a computer; it survives reboots on most builds, HyperOS may
 *     reset it after a reboot — re-run it then). With it, the system
 *     consent dialog never appears at all.
 *  2. Battery-optimisation exemption + Xiaomi autostart + locking the app
 *     in recents, so the system does not kill the recording service.
 *  3. Auto-resume (default ON): after boot/unlock the app posts a
 *     notification that opens MainActivity and starts recording.
 *
 * Nothing here can make recording fully silent: on Android 15 a
 * mediaProjection service cannot start from BOOT_COMPLETED, consent is
 * per session, and the screen lock stops a session. What this screen
 * does is reduce the flow to a single tap on the resume notification,
 * plus the system consent dialog — unless the ADB pre-grant in step 1
 * is in place, in which case the dialog does not appear.
 *
 * There is no auto-confirmation of any system dialog in this app:
 * no AccessibilityService, no code that clicks "Start now" for the user.
 */
class SetupActivity : BaseActivity() {

    private lateinit var projectMediaStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var notificationStatus: TextView
    private lateinit var autoResumeSwitch: Switch
    private lateinit var notifAccessStatus: TextView
    private lateinit var usageAccessStatus: TextView
    private lateinit var phoneStateStatus: TextView
    private lateinit var fullScreenStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        projectMediaStatus = findViewById(R.id.projectMediaStatus)
        batteryStatus = findViewById(R.id.batteryStatus)
        notificationStatus = findViewById(R.id.notificationStatus)
        autoResumeSwitch = findViewById(R.id.autoResumeSwitch)
        notifAccessStatus = findViewById(R.id.notifAccessStatus)
        usageAccessStatus = findViewById(R.id.usageAccessStatus)
        phoneStateStatus = findViewById(R.id.phoneStateStatus)
        fullScreenStatus = findViewById(R.id.fullScreenStatus)

        autoResumeSwitch.isChecked = Prefs.autoResume(this)
        fullScreenStatus.text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            if (nm.canUseFullScreenIntent()) {
                getString(R.string.full_screen_on)
            } else {
                getString(R.string.full_screen_off)
            }
        } else {
            getString(R.string.full_screen_on)
        }
        autoResumeSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.setAutoResume(this, checked)
        }

        findViewById<Button>(R.id.copyAdbButton).setOnClickListener {
            val command = Prefs.projectMediaAdbCommand(this)
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("adb", command))
            Toast.makeText(this, R.string.adb_copied, Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.batteryButton).setOnClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }.onFailure {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                })
            }
        }
        findViewById<Button>(R.id.autostartButton).setOnClickListener {
            openXiaomiAutostart()
        }
        findViewById<Button>(R.id.doneButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.notificationButton).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4,
                )
            } else {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                    )
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                }
            }
        }
        findViewById<Button>(R.id.fullScreenButton).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                }
            }
        }

        // 0.1.3: marker permissions — each opens its own Settings screen.
        // Granting is entirely the user's choice; without a grant that
        // marker type is simply skipped.
        findViewById<Button>(R.id.notifAccessButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<Button>(R.id.usageAccessButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        findViewById<Button>(R.id.phoneStateButton).setOnClickListener {
            requestPermissions(
                arrayOf(android.Manifest.permission.READ_PHONE_STATE),
                3,
            )
        }

        // 0.1.5: change the app language (same picker as first launch).
        findViewById<Button>(R.id.languageButton).setOnClickListener {
            startActivity(Intent(this, LanguageActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        projectMediaStatus.text = if (Prefs.projectMediaGranted(this)) {
            getString(R.string.project_media_granted)
        } else {
            getString(R.string.project_media_missing)
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryStatus.text = if (pm.isIgnoringBatteryOptimizations(packageName)) {
            getString(R.string.battery_exempt)
        } else {
            getString(R.string.battery_not_exempt)
        }
        val notificationsEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .areNotificationsEnabled()
        } else {
            true
        }
        notificationStatus.text = if (notificationsEnabled) {
            getString(R.string.notifications_on)
        } else {
            getString(R.string.notifications_off)
        }
        autoResumeSwitch.isChecked = Prefs.autoResume(this)

        // 0.1.3 marker permissions.
        notifAccessStatus.text = if (MarkerListenerService.isEnabled(this)) {
            getString(R.string.notif_access_on)
        } else {
            getString(R.string.notif_access_off)
        }
        val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val usageMode = runCatching {
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
        }.getOrDefault(AppOpsManager.MODE_ERRORED)
        usageAccessStatus.text = if (usageMode == AppOpsManager.MODE_ALLOWED) {
            getString(R.string.usage_access_on)
        } else {
            getString(R.string.usage_access_off)
        }
        phoneStateStatus.text = if (checkSelfPermission(
                android.Manifest.permission.READ_PHONE_STATE,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            getString(R.string.phone_state_on)
        } else {
            getString(R.string.phone_state_off)
        }
    }

    /** Xiaomi/HyperOS autostart screen; falls back to the app details page. */
    private fun openXiaomiAutostart() {
        val xiaomi = Intent().apply {
            component = android.content.ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            )
        }
        val opened = runCatching { startActivity(xiaomi); true }.getOrDefault(false)
        if (!opened) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }
}
