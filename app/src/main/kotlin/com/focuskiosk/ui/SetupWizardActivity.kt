package com.focuskiosk.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.focuskiosk.BuildConfig
import com.focuskiosk.R
import com.focuskiosk.alarm.AlarmItem
import com.focuskiosk.alarm.AlarmStore
import com.focuskiosk.alarm.ExtremeAlarmActivity
import com.focuskiosk.alarm.ExtremeAlarmManager
import com.focuskiosk.databinding.ActivitySetupWizardBinding
import com.focuskiosk.policy.KioskRestoreManager
import com.focuskiosk.policy.PolicyEnforcer
import com.focuskiosk.policy.WorkWindowScheduler
import com.focuskiosk.storage.SecureStorage
import com.focuskiosk.ui.ios.Ios
import com.focuskiosk.ui.ios.IosAlert
import com.focuskiosk.ui.ios.IosForm
import com.focuskiosk.ui.ios.IosHud
import com.focuskiosk.ui.ios.IosPill
import com.focuskiosk.ui.ios.IosProgressBar
import com.focuskiosk.ui.ios.IosRow
import com.focuskiosk.ui.ios.IosSection
import com.focuskiosk.ui.ios.IosStepper
import com.focuskiosk.ui.ios.IosSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SetupWizardActivity
 * -------------------
 * The whole app on one iOS Settings-style screen.
 *
 * Setup mode: lock duration, allowed apps, upload window schedule, protection switches,
 * alarms and PC portal login, with a pinned "Start Focus Lock" button.
 * Locked mode: live countdown, upload window status (with "I'm Done — Lock Now"),
 * alarms and portal settings.
 */
open class SetupWizardActivity : AppCompatActivity() {

    private lateinit var b: ActivitySetupWizardBinding
    private lateinit var form: IosForm
    private val handler = Handler(Looper.getMainLooper())
    private var bottomInset = 0

    private var lockedUntil = 0L
    private var durationMins = 60

    // Live-updating pieces of the current render
    private var updateRow: IosRow? = null
    private var updateBusy = false
    private var updateValue: String? = null
    private var updateSubtitle: String? = null
    private var focusSection: IosSection? = null
    private var heroCountdown: TextView? = null
    private var heroProgress: IosProgressBar? = null
    private var windowStatusRow: IosRow? = null
    private var windowDoneRow: IosRow? = null
    private var emergencyStatusRow: IosRow? = null
    private var antigravityGateStatusRow: IosRow? = null
    private var lastWindowSync = 0L
    private var renderedWindowOpen = false
    private var renderedEmergencyOpen = false
    private var renderedFullDeactivated = false
    private var renderedAntigravityOpen = false
    private var renderedAntigravityInstalled = false
    private var renderedRinging = false

    private val ticker = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, 1000L)
        }
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { isGranted -> Log.i("SetupWizard", "POST_NOTIFICATIONS granted=$isGranted") }

    private fun ensureNotificationPermission() {
        PolicyEnforcer.grantNotificationPermissionSilently(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Force-enable all launcher components to recover from any previous disabled states
        runCatching {
            listOf("com.focuskiosk.MainActivity", "com.focuskiosk.ui.SetupWizardActivity").forEach {
                packageManager.setComponentEnabledSetting(
                    android.content.ComponentName(this, it),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }

        if (!PolicyEnforcer.isDeviceOwner(this)) {
            showOwnerError()
            return
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        b = ActivitySetupWizardBinding.inflate(layoutInflater)
        setContentView(b.root)
        form = IosForm(this, b.form)
        durationMins = SecureStorage.getInt(this, SecureStorage.KEY_LAST_DURATION_MINS, 60).coerceAtLeast(1)

        setupChrome()
        ensureNotificationPermission()

        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { InstalledApps.load(this@SetupWizardActivity) } }
            delay(1200L)
            triggerUpdateFlow()
        }

        // Enforce install restrictions if strictly locked; unblock otherwise
        PolicyEnforcer.syncInstallRestriction(this)
        PolicyEnforcer.unrestrictSettingsSilently(this)
        PolicyEnforcer.reassertPermanentNotificationMutes(this)
    }

    override fun onResume() {
        super.onResume()
        if (!::b.isInitialized) return
        com.focuskiosk.policy.EmergencyUnlockManager.checkAndSync(this)
        com.focuskiosk.policy.AntigravityInstallGate.checkAndSync(this)
        PolicyEnforcer.syncInstallRestriction(this)
        PolicyEnforcer.unrestrictSettingsSilently(this)
        render()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    // ── Chrome: insets, collapsing large title, primary button ────────────────

    private fun setupChrome() {
        b.tvVersionFooter.text = "Focus Kiosk ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        val blue = Ios.color(this, R.color.ios_blue)
        b.btnPrimary.background = StateListDrawable().apply {
            setExitFadeDuration(150)
            addState(intArrayOf(android.R.attr.state_pressed),
                Ios.rounded(ColorUtils.blendARGB(blue, Color.BLACK, 0.18f), Ios.dpf(this@SetupWizardActivity, 14f)))
            addState(intArrayOf(), Ios.rounded(blue, Ios.dpf(this@SetupWizardActivity, 14f)))
        }
        b.btnPrimary.typeface = Ios.font(this, Ios.Weight.SEMIBOLD)
        b.btnPrimary.setOnClickListener { confirmActivation() }

        val navBg = ColorDrawable(Ios.color(this, R.color.ios_nav_bar)).apply { alpha = 0 }
        b.navBar.background = navBg

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            b.navBar.setPadding(0, bars.top, 0, 0)
            b.bottomBar.setPadding(0, 0, 0, bars.bottom)
            bottomInset = bars.bottom
            b.content.setPadding(0, bars.top + Ios.dp(this, 44f), 0, b.content.paddingBottom)
            updateBottomPadding()
            insets
        }

        b.scroll.setOnScrollChangeListener { _: View, _: Int, scrollY: Int, _: Int, _: Int ->
            val title = b.tvLargeTitle
            val start = title.top - b.content.paddingTop
            val p = ((scrollY - start).toFloat() / title.height.coerceAtLeast(1)).coerceIn(0f, 1f)
            b.tvNavTitle.alpha = p
            b.navHairline.alpha = p
            navBg.alpha = (p * 255).toInt()
            title.alpha = 1f - p * 0.9f
        }
    }

    private fun updateBottomPadding() {
        val extra = if (b.bottomBar.visibility == View.VISIBLE) Ios.dp(this, 77f) else Ios.dp(this, 12f)
        b.content.setPadding(0, b.content.paddingTop, 0, bottomInset + extra)
    }

    // ── Rendering ─────────────────────────────────────────────────────────────

    private fun readLockState(): Pair<Boolean, Long> {
        val sp = createDeviceProtectedStorageContext().getSharedPreferences("focus_kiosk_prefs", Context.MODE_PRIVATE)
        val epochTime = sp.getLong("unlock_epoch_time", 0L)
        val secureTs = runCatching { SecureStorage.getUnlockTimestampMs(this) }.getOrDefault(0L)
        val unlockEpoch = if (epochTime > 0L) epochTime else secureTs
        val isLocked = sp.getBoolean("lock_active", false) || runCatching { SecureStorage.isLockActive(this) }.getOrDefault(false)
        return isLocked to unlockEpoch
    }

    private fun render() {
        // One-time clean-slate reset for this release
        if (!SecureStorage.getBoolean(this, com.focuskiosk.storage.SecureStorage.KEY_CLEAN_SLATE_DONE, false)) {
            SecureStorage.putBoolean(this, com.focuskiosk.storage.SecureStorage.KEY_CLEAN_SLATE_DONE, true)
            KioskRestoreManager.restoreAllApps(this, launchMain = false)
            WorkWindowScheduler.resetAllWindows(this)
            renderSetup()
            return
        }

        val (isLocked, unlockAt) = readLockState()
        val now = System.currentTimeMillis()
        val isFullDeactivated = com.focuskiosk.policy.FullDeactivationManager.checkAndSync(this, now)
        com.focuskiosk.policy.EmergencyUnlockManager.checkAndSync(this)
        com.focuskiosk.policy.AntigravityInstallGate.checkAndSync(this)
        val isWindowActive = WorkWindowScheduler.isWindowActive(this)
        val isEmergencyActive = com.focuskiosk.policy.EmergencyUnlockManager.isActive(this)
        renderedFullDeactivated = isFullDeactivated
        renderedWindowOpen = isWindowActive
        renderedEmergencyOpen = isEmergencyActive
        renderedAntigravityOpen = com.focuskiosk.policy.AntigravityInstallGate.isOpen(this)
        renderedAntigravityInstalled = com.focuskiosk.policy.AntigravityInstallGate.isAppInstalled(this)
        renderedRinging = com.focuskiosk.policy.UploadWindowAlarmService.isRinging

        if (isFullDeactivated) {
            renderFullDeactivationActive(com.focuskiosk.policy.FullDeactivationManager.endTimeMs(this))
        } else if (isLocked && unlockAt in 1..now) {
            Log.i("SetupWizard", "Unlock time reached — restoring apps.")
            KioskRestoreManager.restoreAllApps(this)
            renderSetup()
        } else if (isWindowActive) {
            renderUploadWindowActive(unlockAt)
        } else if (isEmergencyActive) {
            renderEmergencyUnlockActive(unlockAt)
        } else if (isLocked && unlockAt > now) {
            renderLocked(unlockAt)
        } else {
            renderSetup()
        }
    }

    private fun resetLiveViews() {
        form.clear()
        updateRow = null
        focusSection = null
        heroCountdown = null
        heroProgress = null
        windowStatusRow = null
        windowDoneRow = null
        emergencyStatusRow = null
        antigravityGateStatusRow = null
    }

    private fun renderSetup() {
        lockedUntil = 0L
        resetLiveViews()
        b.tvHeaderSubtitle.text = "Choose the apps you need. Everything else stays locked until the timer ends."
        b.bottomBar.visibility = View.VISIBLE
        updateBottomPadding()

        addUpdateSection()
        addFocusSetupSection()
        addUploadWindowSetupSection()
        addNotificationControlSection()
        addProtectionSection()
        addAlarmSection()
        addPortalSection()
    }

    private fun renderFullDeactivationActive(endMs: Long) {
        val isPermanent = endMs == com.focuskiosk.policy.FullDeactivationManager.PERMANENT_END_MS
        lockedUntil = if (isPermanent) 0L else endMs
        resetLiveViews()
        b.bottomBar.visibility = View.GONE
        updateBottomPadding()

        if (isPermanent) {
            b.tvHeaderSubtitle.text = "Your phone is completely unlocked. All websites, browsers, apps, and installs work normally."
            val section = form.section(
                "Phone Fully Unlocked",
                footer = "All website blocks, Private DNS, browser restrictions, Adult Shield, Focus Locks, and install restrictions are permanently disabled."
            )
            section.row(
                "Status",
                subtitle = "Unlocked permanently — no locks active",
                icon = R.drawable.ic_sym_bolt,
                iconColor = R.color.ios_green
            )
            section.buttonRow("Re-apply Full Unlock", R.color.ios_green, center = true) {
                com.focuskiosk.policy.FullDeactivationManager.activatePermanent(this)
                android.widget.Toast.makeText(this, "All restrictions & website blocks cleared ✓", android.widget.Toast.LENGTH_SHORT).show()
                render()
            }
            section.buttonRow("Re-enable Protection", R.color.ios_blue, center = true) {
                com.focuskiosk.policy.FullDeactivationManager.deactivateAndRestoreProtection(this)
                render()
            }
            section.buttonRow("Remove Device Owner (Allow Uninstall)", R.color.ios_red, center = true) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Remove Device Owner?")
                    .setMessage("This will remove FocusKiosk as Device Owner so you can uninstall it completely from Settings. Silent OTA updates will no longer work.")
                    .setPositiveButton("Remove") { _, _ ->
                        val removed = com.focuskiosk.policy.FullDeactivationManager.removeDeviceOwner(this)
                        val msg = if (removed) "Device Owner removed. You can now uninstall FocusKiosk." else "Could not remove Device Owner (or already removed)."
                        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                        render()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        } else {
            b.tvHeaderSubtitle.text = "FocusKiosk is completely inactive for 24 hours. All apps, browsers, and installs are unlocked."
            val section = form.section(
                "24h Full Unlock Active",
                footer = "All locks, browser blocks, Adult Shield, and install restrictions are disabled until this timer ends."
            )
            section.row(
                "Unlocked Until",
                subtitle = SimpleDateFormat("EEEE, MMM d 'at' h:mm a", Locale.getDefault()).format(Date(endMs)),
                icon = R.drawable.ic_sym_bolt,
                iconColor = R.color.ios_green
            )
            section.buttonRow("Re-enable Protection Now", R.color.ios_blue, center = true) {
                com.focuskiosk.policy.FullDeactivationManager.deactivateAndRestoreProtection(this)
                render()
            }
        }
        addAlarmSection()
        addUpdateSection()
        onTick()
    }

    private fun renderUploadWindowActive(unlockAt: Long) {
        lockedUntil = unlockAt
        resetLiveViews()
        b.tvHeaderSubtitle.text = "Upload Window Open. Your phone is fully unlocked for uploading."
        b.bottomBar.visibility = View.GONE
        updateBottomPadding()

        // Window open: only status + "Lock Now". No settings and no reset here, so the window
        // can't be stretched or turned into a permanent unlock.
        addUploadWindowStatusSection()
        addNotificationControlSection()
        addAlarmSection()
        addPortalSection()
        addUpdateSection()
        onTick()
    }

    private fun renderEmergencyUnlockActive(unlockAt: Long) {
        lockedUntil = unlockAt
        resetLiveViews()
        b.tvHeaderSubtitle.text = "Temporary Unlock is open. Focus Lock returns automatically."
        b.bottomBar.visibility = View.GONE
        updateBottomPadding()

        val endMs = com.focuskiosk.policy.EmergencyUnlockManager.endTimeMs(this)
        val section = form.section(
            "Temporary Unlock",
            footer = "When the timer reaches 00:00, all apps lock again automatically."
        )
        emergencyStatusRow = section.row(
            "Open Now",
            subtitle = "Locks again at " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(endMs)),
            icon = R.drawable.ic_sym_lock,
            iconColor = R.color.ios_orange
        )
        section.buttonRow("I'm Done — Lock Now", R.color.ios_red, center = true) { confirmEndEmergencyUnlock() }
        addNotificationControlSection()
        addAlarmSection()
        addPortalSection()
        addUpdateSection()
        onTick()
    }

    private fun renderLocked(unlockAt: Long) {
        lockedUntil = unlockAt
        resetLiveViews()
        b.tvHeaderSubtitle.text = "Focus Lock is on. Only your allowed apps open until it ends."
        b.bottomBar.visibility = View.GONE
        updateBottomPadding()

        addLockHero(unlockAt)
        addAntigravityInstallSection()
        addUploadWindowStatusSection()
        addEmergencyUnlockSection()
        addNotificationControlSection()
        addAlarmSection()
        addPortalSection()
        addUpdateSection()
        onTick()
    }

    private fun onTick() {
        val now = System.currentTimeMillis()
        // Emergency unlock expired while this screen is open: relock and redraw right away.
        if (renderedEmergencyOpen) {
            val endMs = com.focuskiosk.policy.EmergencyUnlockManager.endTimeMs(this)
            if (!com.focuskiosk.policy.EmergencyUnlockManager.isActive(this) || (endMs in 1..now)) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { com.focuskiosk.policy.EmergencyUnlockManager.checkAndSync(this@SetupWizardActivity) }
                    render()
                }
                return
            }
            emergencyStatusRow?.let { row ->
                row.value = FocusFormat.countdown(endMs - now)
                row.valueView.setTextColor(Ios.color(this, R.color.ios_orange))
            }
        }
        if (renderedAntigravityOpen) {
            val gateEndMs = com.focuskiosk.policy.AntigravityInstallGate.endTimeMs(this)
            if (!com.focuskiosk.policy.AntigravityInstallGate.isOpen(this, now) || (gateEndMs in 1..now)) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { com.focuskiosk.policy.AntigravityInstallGate.checkAndSync(this@SetupWizardActivity) }
                    render()
                }
                return
            }
            antigravityGateStatusRow?.let { row ->
                row.value = FocusFormat.countdown(gateEndMs - now)
                row.valueView.setTextColor(Ios.color(this, R.color.ios_green))
            }
        }
        // Window opened/closed or upload alarm started/stopped while this screen is visible:
        // redraw so the phone shows "Open Now" and the "Stop Alarm" button right away.
        if (WorkWindowScheduler.isWindowActive(this) != renderedWindowOpen ||
            com.focuskiosk.policy.EmergencyUnlockManager.isActive(this) != renderedEmergencyOpen ||
            com.focuskiosk.policy.AntigravityInstallGate.isOpen(this, now) != renderedAntigravityOpen ||
            com.focuskiosk.policy.AntigravityInstallGate.isAppInstalled(this) != renderedAntigravityInstalled ||
            com.focuskiosk.policy.UploadWindowAlarmService.isRinging != renderedRinging) {
            render()
            return
        }
        if (lockedUntil > 0L) {
            val remaining = lockedUntil - now
            if (remaining <= 0L) {
                KioskRestoreManager.restoreAllApps(this)
                render()
                return
            }
            heroCountdown?.text = FocusFormat.countdown(remaining)
            val startedAt = SecureStorage.getLong(this, SecureStorage.KEY_LOCK_START_MS, 0L)
            if (startedAt in 1 until lockedUntil) {
                heroProgress?.progress = (now - startedAt).toFloat() / (lockedUntil - startedAt)
            }
            updateWindowStatus(now)
        } else {
            refreshFocusFooter()
        }
    }

    // ── Sections: setup mode ──────────────────────────────────────────────────

    private fun addUpdateSection() {
        val section = form.section()
        updateRow = section.row(
            "Software Update",
            subtitle = updateSubtitle,
            icon = R.drawable.ic_sym_gear,
            iconColor = R.color.ios_gray,
            value = updateValue ?: "v${BuildConfig.VERSION_NAME}",
            chevron = true
        ) { triggerUpdateFlow() }
    }

    private fun addFocusSetupSection() {
        val section = form.section("Focus Lock")
        focusSection = section
        lateinit var pill: TextView
        val durationRow = section.row("Duration", icon = R.drawable.ic_sym_hourglass, iconColor = R.color.ios_indigo) {
            pill.performClick()
        }
        pill = IosPill.create(this, FocusFormat.duration(durationMins)) {
            FocusSheets.lockDuration(this, durationMins) { mins ->
                durationMins = mins
                SecureStorage.putInt(this, SecureStorage.KEY_LAST_DURATION_MINS, mins)
                pill.text = FocusFormat.duration(mins)
                refreshFocusFooter()
            }
        }
        durationRow.setAccessory(pill)

        val allowed = (SecureStorage.getPackageSet(this, SecureStorage.KEY_WHITELIST_PACKAGES) - packageName).size
        section.row(
            "Allowed Apps",
            icon = R.drawable.ic_sym_apps,
            iconColor = R.color.ios_blue,
            value = if (allowed == 0) "None" else allowed.toString(),
            chevron = true
        ) { openAppPicker() }
        refreshFocusFooter()
    }

    private fun refreshFocusFooter() {
        val section = focusSection ?: return
        val unlock = System.currentTimeMillis() + durationMins * 60_000L
        section.setFooter("If you start now, everything except your allowed apps stays locked until ${FocusFormat.dayAndTime(unlock)}.")
    }

    private fun addUploadWindowSetupSection() {
        val section = form.section("Upload Window")
        val configRows = mutableListOf<IosRow>()

        fun footer() {
            val cfg = WorkWindowScheduler.config(this)
            section.setFooter(
                if (WorkWindowScheduler.isEnabled(this)) {
                    "${FocusFormat.repeat(cfg.intervalDays)} at ${FocusFormat.time(cfg.hour, cfg.minute)}, your phone fully unlocks " +
                        "for ${FocusFormat.duration(cfg.durationMins)} — every app, notification and website — so you can post to " +
                        "Instagram, YouTube and more. Then it locks again by itself."
                } else {
                    "Turn on to unlock your phone on a schedule for uploading, then lock it again automatically."
                }
            )
        }

        section.switchRow(
            "Upload Window",
            icon = R.drawable.ic_sym_upload,
            iconColor = R.color.ios_green,
            checked = WorkWindowScheduler.isEnabled(this)
        ) { on ->
            WorkWindowScheduler.setEnabled(this, on)
            configRows.forEach { it.setVisible(on) }
            footer()
        }

        val cfg = WorkWindowScheduler.config(this)
        val repeatRow = section.row("Repeat", subtitle = FocusFormat.repeat(cfg.intervalDays), icon = R.drawable.ic_sym_repeat, iconColor = R.color.ios_orange)
        repeatRow.setAccessory(IosStepper(this, 1, WorkWindowScheduler.MAX_INTERVAL_DAYS, cfg.intervalDays) { days ->
            WorkWindowScheduler.saveConfig(this, WorkWindowScheduler.config(this).copy(intervalDays = days))
            repeatRow.subtitle = FocusFormat.repeat(days)
            footer()
        })

        lateinit var startPill: TextView
        val startRow = section.row("Starts At", icon = R.drawable.ic_sym_clock, iconColor = R.color.ios_blue) {
            startPill.performClick()
        }
        startPill = IosPill.create(this, FocusFormat.time(cfg.hour, cfg.minute)) {
            val c = WorkWindowScheduler.config(this)
            FocusSheets.time(this, "Starts At", c.hour, c.minute) { h, m ->
                WorkWindowScheduler.saveConfig(this, WorkWindowScheduler.config(this).copy(hour = h, minute = m))
                startPill.text = FocusFormat.time(h, m)
                footer()
            }
        }
        startRow.setAccessory(startPill)

        lateinit var lengthPill: TextView
        val lengthRow = section.row("Unlock For", icon = R.drawable.ic_sym_lock, iconColor = R.color.ios_teal) {
            lengthPill.performClick()
        }
        lengthPill = IosPill.create(this, FocusFormat.duration(cfg.durationMins)) {
            FocusSheets.windowLength(this, WorkWindowScheduler.config(this).durationMins) { mins ->
                WorkWindowScheduler.saveConfig(this, WorkWindowScheduler.config(this).copy(durationMins = mins))
                lengthPill.text = FocusFormat.duration(mins)
                footer()
            }
        }
        lengthRow.setAccessory(lengthPill)

        configRows.addAll(listOf(repeatRow, startRow, lengthRow))
        configRows.forEach { it.setVisible(WorkWindowScheduler.isEnabled(this)) }
        footer()
    }

    private fun addNotificationControlSection() {
        val masterOn = com.focuskiosk.notifications.NotificationControlStore.isMasterFilterEnabled(this)
        val mutedApps = com.focuskiosk.notifications.NotificationControlStore.getPermanentlyMutedApps(this).size
        val blocked7d = com.focuskiosk.notifications.NotificationControlStore.getBlockedCount7d(this)
        val subtitle = buildList {
            if (mutedApps > 0) add("$mutedApps app${if (mutedApps == 1) "" else "s"} blocked in OS")
            if (blocked7d > 0) add("$blocked7d promo${if (blocked7d == 1) "" else "s"} hidden (7d)")
            if (isEmpty()) add(if (masterOn) "Smart promo shield active" else "Smart filter paused")
        }.joinToString(" · ")

        val section = form.section("Notifications")
        section.row(
            "Notification Control",
            subtitle = subtitle,
            icon = R.drawable.ic_sym_bell,
            iconColor = R.color.ios_red,
            value = if (masterOn) "On" else "Paused",
            chevron = true
        ) {
            startActivity(Intent(this, NotificationControlActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }
        section.setFooter("Block apps permanently inside Android Settings, auto-hide promotional Gmail, SMS and app offers, and pick senders one by one — works 24/7.")
    }

    private fun addProtectionSection() {
        val section = form.section("Protection", footer = "Leave USB Debugging unblocked if you use Iriun Webcam or connect the phone to your PC.")
        section.switchRow(
            "Block Factory Reset",
            icon = R.drawable.ic_sym_reset,
            iconColor = R.color.ios_red,
            checked = SecureStorage.getBoolean(this, SecureStorage.KEY_BLOCK_FACTORY_RESET, true)
        ) { SecureStorage.putBoolean(this, SecureStorage.KEY_BLOCK_FACTORY_RESET, it) }
        section.switchRow(
            "Block USB Debugging",
            icon = R.drawable.ic_sym_usb,
            iconColor = R.color.ios_gray,
            checked = SecureStorage.getBoolean(this, SecureStorage.KEY_BLOCK_USB_DEBUGGING, false)
        ) { SecureStorage.putBoolean(this, SecureStorage.KEY_BLOCK_USB_DEBUGGING, it) }
    }

    // ── Sections: locked mode ─────────────────────────────────────────────────

    private fun addLockHero(unlockAt: Long) {
        val section = form.section()
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Ios.dp(context, 20f), Ios.dp(context, 24f), Ios.dp(context, 20f), Ios.dp(context, 22f))
        }
        hero.addView(Ios.iconTile(this, R.drawable.ic_sym_lock, R.color.ios_blue, 54f))
        hero.addView(Ios.text(this, 17f, Ios.Weight.SEMIBOLD, R.color.ios_label, "Focus Lock Active").apply {
            gravity = Gravity.CENTER
            setPadding(0, Ios.dp(context, 14f), 0, 0)
        })
        heroCountdown = Ios.text(this, 46f, Ios.Weight.SEMIBOLD, R.color.ios_label).apply {
            gravity = Gravity.CENTER
            Ios.tabularDigits(this)
            setPadding(0, Ios.dp(context, 6f), 0, 0)
        }
        hero.addView(heroCountdown)
        hero.addView(Ios.text(this, 15f, Ios.Weight.REGULAR, R.color.ios_secondary_label,
            "Unlocks " + SimpleDateFormat("EEEE, MMM d 'at' h:mm a", Locale.getDefault()).format(Date(unlockAt))).apply {
            gravity = Gravity.CENTER
            setPadding(0, Ios.dp(context, 4f), 0, 0)
        })
        heroProgress = IosProgressBar(this)
        hero.addView(heroProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(this, 6f)).apply {
            topMargin = Ios.dp(this@SetupWizardActivity, 18f)
        })
        section.addCustom(hero)
    }

    private fun addUploadWindowStatusSection() {
        if (!WorkWindowScheduler.isEnabled(this)) {
            form.section("Upload Window").row("Upload Window", icon = R.drawable.ic_sym_upload, iconColor = R.color.ios_green, value = "Off")
            return
        }
        val cfg = WorkWindowScheduler.config(this)
        val section = form.section(
            "Upload Window",
            footer = "${FocusFormat.repeat(cfg.intervalDays)} at ${FocusFormat.time(cfg.hour, cfg.minute)} for ${FocusFormat.duration(cfg.durationMins)}. " +
                "During the window every app and website works; afterwards the lock comes back on its own."
        )
        windowStatusRow = section.row("Next Window", icon = R.drawable.ic_sym_upload, iconColor = R.color.ios_green)
        if (com.focuskiosk.policy.UploadWindowAlarmService.isRinging) {
            section.buttonRow("Stop Alarm", R.color.ios_orange, center = true) {
                com.focuskiosk.policy.UploadWindowAlarmService.stop(this)
                render()
            }
        }
        windowDoneRow = section.buttonRow("I'm Done — Lock Now", R.color.ios_red, center = true) { confirmEarlyLock() }
        windowDoneRow?.setVisible(false)
        updateWindowStatus(System.currentTimeMillis())
    }

    private fun updateWindowStatus(now: Long) {
        val row = windowStatusRow ?: return
        val open = WorkWindowScheduler.isWindowActive(this)
        val schedule = WorkWindowScheduler.calculateWindowSchedule(this, now)
        if (open) {
            val end = SecureStorage.getLong(this, SecureStorage.KEY_NEXT_WINDOW_END_MS, 0L)
            row.title = "Open Now"
            row.subtitle = "Locks again at " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(end))
            row.value = FocusFormat.countdown(end - now)
            row.valueView.setTextColor(Ios.color(this, R.color.ios_green))
            windowDoneRow?.setVisible(true)
        } else {
            row.title = "Next Window"
            row.subtitle = FocusFormat.dayAndTime(schedule.nextWindowStartMs, now)
            row.value = FocusFormat.relative(schedule.nextWindowStartMs - now)
            row.valueView.setTextColor(Ios.color(this, R.color.ios_secondary_label))
            windowDoneRow?.setVisible(false)
        }
        // Receivers drive the window; this only repairs a missed alarm while the screen is open.
        if (schedule.isCurrentlyActive != open && now - lastWindowSync > 10_000L) {
            lastWindowSync = now
            lifecycleScope.launch(Dispatchers.IO) {
                WorkWindowScheduler.checkAndSyncWindow(this@SetupWizardActivity)
            }
        }
    }

    private fun confirmEarlyLock() {
        val next = WorkWindowScheduler.calculateWindowSchedule(this, System.currentTimeMillis() + 60_000L).nextWindowStartMs
        IosAlert(this)
            .title("Lock Now?")
            .message("Everything locks again right away. The next upload window opens ${FocusFormat.dayAndTime(next)}.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Lock Now", IosAlert.Style.DESTRUCTIVE) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { WorkWindowScheduler.onWindowEnd(this@SetupWizardActivity, isManualEarlyDone = true) }
                    IosHud.show(this@SetupWizardActivity, "Locked", R.drawable.ic_sym_lock)
                    render()
                }
            }
            .show()
    }

    private fun addAntigravityInstallSection() {
        val installed = com.focuskiosk.policy.AntigravityInstallGate.isAppInstalled(this)
        if (installed) return

        val gateOpen = com.focuskiosk.policy.AntigravityInstallGate.isOpen(this)
        val section = form.section(
            "Install Google Antigravity",
            footer = "Temporarily opens Google Play Store ONLY for Google Antigravity (10 min max). Auto-whitelists it and locks Play Store immediately after install. All browsers stay blocked 24/7."
        )
        if (gateOpen) {
            val endMs = com.focuskiosk.policy.AntigravityInstallGate.endTimeMs(this)
            antigravityGateStatusRow = section.row(
                "Play Store Open (Antigravity Only)",
                subtitle = "Locks again at " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(endMs)),
                icon = R.drawable.ic_sym_apps,
                iconColor = R.color.ios_green
            )
            section.row(
                "Open Google Antigravity in Play Store",
                subtitle = "Tap Install in Play Store",
                icon = R.drawable.ic_sym_apps,
                iconColor = R.color.ios_blue,
                value = "Install",
                chevron = true
            ) {
                com.focuskiosk.policy.AntigravityInstallGate.openPlayStore(this)
            }
            section.buttonRow("Lock Play Store Now", R.color.ios_red, center = true) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        com.focuskiosk.policy.AntigravityInstallGate.close(this@SetupWizardActivity, installed = false)
                    }
                    IosHud.show(this@SetupWizardActivity, "Play Store Locked", R.drawable.ic_sym_lock)
                    render()
                }
            }
        } else {
            section.row(
                "Download Google Antigravity from Play Store",
                subtitle = "Only Google Antigravity allowed • auto-locks after install",
                icon = R.drawable.ic_sym_apps,
                iconColor = R.color.ios_blue,
                value = "Open",
                chevron = true
            ) {
                lifecycleScope.launch {
                    val opened = withContext(Dispatchers.IO) {
                        com.focuskiosk.policy.AntigravityInstallGate.open(this@SetupWizardActivity)
                    }
                    render()
                    if (opened) {
                        com.focuskiosk.policy.AntigravityInstallGate.openPlayStore(this@SetupWizardActivity)
                    } else {
                        IosHud.show(this@SetupWizardActivity, "Google Antigravity Ready", R.drawable.ic_sym_lock)
                    }
                }
            }
        }
    }

    private fun addEmergencyUnlockSection() {
        val canUse = com.focuskiosk.policy.EmergencyUnlockManager.canUseToday(this)
        val section = form.section(
            "Emergency Unlock",
            footer = "For urgent verification codes or emergencies. Fixed limit: once per day for 5 minutes (cannot be changed). Auto-relocks when time is up."
        )
        if (canUse) {
            section.row(
                "5-Minute Emergency Unlock",
                subtitle = "1 of 1 left today",
                icon = R.drawable.ic_sym_bolt,
                iconColor = R.color.ios_orange,
                value = "Unlock",
                chevron = true
            ) { confirmStartEmergencyUnlock() }
        } else {
            section.row(
                "5-Minute Emergency Unlock",
                subtitle = "Resets tomorrow at 12:00 AM",
                icon = R.drawable.ic_sym_bolt,
                iconColor = R.color.ios_gray,
                value = "Used today"
            )
        }
    }

    private fun confirmStartEmergencyUnlock() {
        IosAlert(this)
            .title("Use Today's Emergency Unlock?")
            .message("All apps unlock for 5 minutes, then Focus Lock turns back on automatically.\n\nThis can only be used once per day and cannot be extended.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Unlock for 5 min", IosAlert.Style.DESTRUCTIVE) {
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        com.focuskiosk.policy.EmergencyUnlockManager.start(this@SetupWizardActivity)
                    }
                    if (ok) IosHud.show(this@SetupWizardActivity, "5 min unlock", R.drawable.ic_sym_bolt)
                    render()
                }
            }
            .show()
    }

    private fun confirmEndEmergencyUnlock() {
        IosAlert(this)
            .title("Lock Now?")
            .message("Focus Lock turns back on right away. Today's emergency unlock has already been used.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Lock Now", IosAlert.Style.DESTRUCTIVE) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        com.focuskiosk.policy.EmergencyUnlockManager.end(this@SetupWizardActivity, manual = true)
                    }
                    IosHud.show(this@SetupWizardActivity, "Locked", R.drawable.ic_sym_lock)
                    render()
                }
            }
            .show()
    }

    // ── Shared sections: alarms & PC portal ───────────────────────────────────

    private fun addAlarmSection() {
        val alarms = ExtremeAlarmManager.getAlarms(this)
        val next = ExtremeAlarmManager.nextAlarm(this)
        val vol = AlarmStore.alarmVolumePercent(this)
        val footer = buildString {
            append(if (next != null) "Next alarm ${FocusFormat.dayAndTime(next.second)}. " else "No alarms are on. ")
            append("Alarms ring at ${vol}% volume (pinned) and stop only with the 12-digit code from your PC.")
        }
        val section = form.section("Alarms", footer = footer, action = "Add") {
            FocusSheets.alarmEditor(this, null) { render() }
        }
        if (alarms.isEmpty()) {
            section.addCustom(Ios.centered(Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_secondary_label, "No Alarms")).apply {
                setPadding(0, Ios.dp(context, 22f), 0, Ios.dp(context, 22f))
            })
        }
        alarms.forEach { section.addCustom(alarmRow(it)) }
        section.addCustom(alarmVolumeRow(section, next))
        section.buttonRow("Test Alarm", icon = R.drawable.ic_sym_bolt, iconColor = R.color.ios_orange) { confirmTestAlarm() }
    }

    private fun alarmVolumeRow(section: IosSection, next: Pair<AlarmItem, Long>?): View {
        val currentVol = AlarmStore.alarmVolumePercent(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 12f), Ios.dp(context, 16f), Ios.dp(context, 12f))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_label, "Alarm Volume").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueTv = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_secondary_label, "$currentVol%").apply {
            Ios.tabularDigits(this)
        }
        top.addView(title)
        top.addView(valueTv)
        container.addView(top)

        val steps = (AlarmStore.MAX_VOLUME_PERCENT - AlarmStore.MIN_VOLUME_PERCENT) / 5
        val seekBar = SeekBar(this).apply {
            max = steps
            progress = ((currentVol - AlarmStore.MIN_VOLUME_PERCENT) / 5).coerceIn(0, steps)
            isEnabled = !AlarmStore.isRinging(this@SetupWizardActivity)
            setPadding(0, Ios.dp(context, 8f), 0, Ios.dp(context, 2f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val pct = AlarmStore.MIN_VOLUME_PERCENT + progress * 5
                    valueTv.text = "$pct%"
                    if (fromUser) {
                        AlarmStore.setAlarmVolumePercent(this@SetupWizardActivity, pct)
                        section.setFooter(buildString {
                            append(if (next != null) "Next alarm ${FocusFormat.dayAndTime(next.second)}. " else "No alarms are on. ")
                            append("Alarms ring at ${pct}% volume (pinned) and stop only with the 12-digit code from your PC.")
                        })
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { Ios.tick(this@apply) }
            })
        }
        container.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return container
    }

    private fun alarmRow(alarm: AlarmItem): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 8f), Ios.dp(context, 16f), Ios.dp(context, 10f))
            background = Ios.cellHighlight(context)
            setOnClickListener { FocusSheets.alarmEditor(this@SetupWizardActivity, alarm) { render() } }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val timeLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = true
        }
        val h12 = if (alarm.hour % 12 == 0) 12 else alarm.hour % 12
        val time = Ios.text(this, 46f, Ios.Weight.LIGHT, R.color.ios_label, String.format(Locale.US, "%d:%02d", h12, alarm.minute)).apply {
            Ios.tabularDigits(this)
            letterSpacing = -0.03f
        }
        val ampm = Ios.text(this, 26f, Ios.Weight.LIGHT, R.color.ios_label, if (alarm.hour >= 12) "PM" else "AM").apply {
            setPadding(Ios.dp(context, 3f), 0, 0, 0)
        }
        timeLine.addView(time)
        timeLine.addView(ampm)
        val detail = Ios.text(this, 15f, Ios.Weight.REGULAR, R.color.ios_label,
            if (alarm.isRepeating) {
                val repeat = alarm.repeatSummary()
                "${alarm.label}, ${if (repeat.startsWith("Every") || repeat.startsWith("Week")) repeat.lowercase() else repeat}"
            } else alarm.label
        ).apply { setPadding(0, Ios.dp(context, 2f), 0, 0) }
        texts.addView(timeLine)
        texts.addView(detail)

        fun tint(on: Boolean) {
            val c = Ios.color(this, if (on) R.color.ios_label else R.color.ios_secondary_label)
            time.setTextColor(c)
            ampm.setTextColor(c)
            detail.setTextColor(c)
        }
        tint(alarm.isEnabled)

        val sw = IosSwitch(this).apply {
            setChecked(alarm.isEnabled)
            onCheckedChange = { on ->
                ExtremeAlarmManager.setEnabled(this@SetupWizardActivity, alarm.id, on)
                tint(on)
                if (on) {
                    ExtremeAlarmManager.nextAlarm(this@SetupWizardActivity)?.let { (item, at) ->
                        if (item.id == alarm.id) IosHud.show(this@SetupWizardActivity, FocusFormat.relative(at - System.currentTimeMillis()).replaceFirstChar { it.uppercase() }, R.drawable.ic_sym_alarm)
                    }
                }
                handler.postDelayed({ render() }, 350L)
            }
        }
        row.addView(texts)
        row.addView(sw)
        return row
    }

    private fun confirmTestAlarm() {
        val vol = AlarmStore.alarmVolumePercent(this)
        IosAlert(this)
            .title("Test Alarm")
            .message("The alarm rings now at ${vol}% volume. Its screen shows a one-time password: sign in with it on ${AlarmStore.PORTAL_URL_DISPLAY} from your PC, then type the code shown there.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Ring Now", IosAlert.Style.PREFERRED) {
                ExtremeAlarmManager.startRinging(this, ExtremeAlarmActivity.TEST_ALARM_ID)
            }
            .show()
    }

    private fun addPortalSection() {
        val user = AlarmStore.portalUser(this)
        val section = form.section(
            "PC Portal",
            footer = "When an alarm rings, its screen shows your ID and a new one-time password. Sign in with them on your PC " +
                "and type the 12-digit code it shows. Each password works for one alarm only, so a password someone sees is useless " +
                "and there is no saved password anyone could change to lock you out."
        )
        section.row("Portal Address", subtitle = AlarmStore.PORTAL_URL_DISPLAY, icon = R.drawable.ic_sym_desktop, iconColor = R.color.ios_indigo) {
            Ios.copyToClipboard(this, "Portal", AlarmStore.PORTAL_URL)
            IosHud.show(this, "Link Copied")
        }
        section.row("Portal ID", icon = R.drawable.ic_sym_person, iconColor = R.color.ios_blue, value = user, chevron = true) {
            FocusSheets.portalId(this) { render() }
        }
        section.row("Password", icon = R.drawable.ic_sym_key, iconColor = R.color.ios_gray, value = "New every alarm")
    }

    // ── Software update ───────────────────────────────────────────────────────

    private fun triggerUpdateFlow() {
        if (updateBusy || !::b.isInitialized) return
        updateBusy = true
        setUpdateState("Checking…", null)
        lifecycleScope.launch {
            com.focuskiosk.updater.SilentUpdateManager.checkAndInstallUpdateWithProgress(this@SetupWizardActivity) { percent, status ->
                val failed = status.startsWith("Failed") || status.contains("failed", ignoreCase = true) || status.startsWith("Update error")
                when {
                    status.startsWith("Already") || status.contains("are up to date", ignoreCase = true) -> setUpdateState("Up to Date", null)
                    status.contains("installed silently", ignoreCase = true) -> setUpdateState("Updated ✓", status)
                    failed -> setUpdateState("Try Again", when {
                        status.contains("manifest", ignoreCase = true) -> "Couldn't reach GitHub — check internet"
                        status.contains("download", ignoreCase = true) -> "Download failed — try again on Wi-Fi"
                        status.contains("SHA-256", ignoreCase = true) -> "Downloaded file was damaged — try again"
                        else -> status.removePrefix("Update error: ").take(60)
                    })
                    status.startsWith("New version") -> setUpdateState("Downloading…", status.substringBefore(" found").removePrefix("New version ") + " available")
                    status.contains("Checking EJ Outreach", ignoreCase = true) -> setUpdateState("Checking…", "Checking EJ Outreach")
                    status.startsWith("Downloading") -> setUpdateState("$percent%", status.removeSuffix("..."))
                    status.startsWith("Installing") -> setUpdateState("Installing…", "The app restarts by itself")
                    status.startsWith("Installation") -> setUpdateState("Restarting…", "The app restarts by itself")
                }
                if (percent >= 100 || failed) updateBusy = false
            }
        }
    }

    private fun setUpdateState(value: String, subtitle: String?) {
        updateValue = value
        updateSubtitle = subtitle
        updateRow?.value = value
        updateRow?.subtitle = subtitle
    }

    // ── Starting the lock ─────────────────────────────────────────────────────

    private fun openAppPicker() {
        startActivity(Intent(this, AppPickerActivity::class.java))
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
    }

    private fun confirmActivation() {
        ensureNotificationPermission()
        val whitelist = SecureStorage.getPackageSet(this, SecureStorage.KEY_WHITELIST_PACKAGES) - packageName
        if (whitelist.isEmpty()) {
            IosAlert(this)
                .title("Choose Allowed Apps")
                .message("Pick at least one app that should stay available during the lock.")
                .action("Cancel", IosAlert.Style.CANCEL)
                .action("Choose Apps", IosAlert.Style.PREFERRED) { openAppPicker() }
                .show()
            return
        }
        val unlockTs = System.currentTimeMillis() + durationMins * 60_000L
        val windowNote = if (WorkWindowScheduler.isEnabled(this)) {
            val c = WorkWindowScheduler.config(this)
            "\n\nUpload window: ${FocusFormat.repeat(c.intervalDays).lowercase()} at ${FocusFormat.time(c.hour, c.minute)} for ${FocusFormat.duration(c.durationMins)}."
        } else ""
        IosAlert(this)
            .title("Start Focus Lock?")
            .message("${whitelist.size} apps stay available. Everything else locks until ${FocusFormat.dayAndTime(unlockTs)}.$windowNote\n\nThe lock can't be turned off early.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Lock", IosAlert.Style.DESTRUCTIVE) { applyLock(whitelist, System.currentTimeMillis() + durationMins * 60_000L) }
            .show()
    }

    private fun applyLock(whitelist: Set<String>, unlockTs: Long) {
        val finalWhitelist = whitelist + packageName
        b.btnPrimary.isEnabled = false
        b.btnPrimary.text = "Locking…"

        SecureStorage.putPackageSet(this, SecureStorage.KEY_WHITELIST_PACKAGES, finalWhitelist)
        SecureStorage.putLong(this, SecureStorage.KEY_UNLOCK_TIMESTAMP_MS, unlockTs)
        SecureStorage.putLong(this, SecureStorage.KEY_LOCK_START_MS, System.currentTimeMillis())
        // Persist the switches exactly as shown (PolicyEnforcer's own defaults differ for unset keys).
        SecureStorage.putBoolean(this, SecureStorage.KEY_BLOCK_FACTORY_RESET,
            SecureStorage.getBoolean(this, SecureStorage.KEY_BLOCK_FACTORY_RESET, true))
        SecureStorage.putBoolean(this, SecureStorage.KEY_BLOCK_USB_DEBUGGING,
            SecureStorage.getBoolean(this, SecureStorage.KEY_BLOCK_USB_DEBUGGING, false))

        // Upload window cadence starts today; a window already in progress is skipped.
        val windowEnabled = WorkWindowScheduler.isEnabled(this)
        SecureStorage.putBoolean(this, SecureStorage.KEY_WORK_WINDOW_ACTIVE, false)
        WorkWindowScheduler.resetAnchor(this)
        WorkWindowScheduler.skipCurrentWindow(this)

        // Plain + Direct Boot prefs let the watchdog and boot receiver read the lock instantly
        val prefs = listOf(
            getSharedPreferences("focus_kiosk_prefs", Context.MODE_PRIVATE),
            createDeviceProtectedStorageContext().getSharedPreferences("focus_kiosk_prefs", Context.MODE_PRIVATE)
        )
        prefs.forEach { it.edit().putLong("unlock_epoch_time", unlockTs).putBoolean("lock_active", true).apply() }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                PolicyEnforcer.activateFocusLock(this@SetupWizardActivity)
                com.focuskiosk.service.FocusCountdownService.start(this@SetupWizardActivity, unlockTs)
                KioskRestoreManager.scheduleFailSafe(this@SetupWizardActivity, unlockTs)
                if (windowEnabled) WorkWindowScheduler.scheduleNextWindow(this@SetupWizardActivity)
            } catch (e: Exception) {
                Log.e("SetupWizard", "Error activating focus lock", e)
            }
            withContext(Dispatchers.Main) {
                SecureStorage.setSetupCompleted(this@SetupWizardActivity, true)
                b.btnPrimary.isEnabled = true
                b.btnPrimary.text = "Start Focus Lock"
                startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                render()
            }
        }
    }

    private fun showOwnerError() {
        IosAlert(this)
            .title("Device Owner Required")
            .message("Run this ADB command after a factory reset:\n\nadb shell dpm set-device-owner $packageName/com.focuskiosk.admin.FocusDeviceAdminReceiver")
            .action("OK", IosAlert.Style.PREFERRED) { finish() }
            .show()
    }
}
