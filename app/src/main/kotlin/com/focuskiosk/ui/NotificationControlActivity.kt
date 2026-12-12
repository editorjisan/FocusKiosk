package com.focuskiosk.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.focuskiosk.R
import com.focuskiosk.launcher.AppInfo
import com.focuskiosk.notifications.NotificationControlStore
import com.focuskiosk.notifications.NotificationRuleEngine
import com.focuskiosk.policy.PolicyEnforcer
import com.focuskiosk.ui.ios.Ios
import com.focuskiosk.ui.ios.IosActionSheet
import com.focuskiosk.ui.ios.IosAlert
import com.focuskiosk.ui.ios.IosForm
import com.focuskiosk.ui.ios.IosHud
import com.focuskiosk.ui.ios.IosSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * NotificationControlActivity
 * ───────────────────────────
 * Apple iOS Settings-style unified 24/7 Notification Control hub.
 *  • Accessible both in Setup mode and while Focus Lock is active.
 *  • Master Smart Promo Shield, OTP & Bank Safety Shield, and Auto-Learn controls.
 *  • 7-day Blocked & Recent Activity log + Global Custom Keywords.
 *  • 1-tap "Block All Non-Essential Apps" / "Unblock All Muted Apps" (OS-level Device Owner hard lock).
 *  • Searchable app list: switch OFF = permanent OS hard block; tap row = granular per-app sender/keyword rules.
 */
class NotificationControlActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private lateinit var navHairline: View
    private lateinit var scroll: ScrollView
    private lateinit var topContainer: LinearLayout
    private lateinit var appsContainer: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageView
    private lateinit var btnCancelSearch: TextView

    private var allApps: List<AppInfo> = emptyList()
    private var query: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        // Ensure NotificationListener & SMS inbox read permission are silently active via Device Owner
        PolicyEnforcer.enableNotificationListenerSilently(this)
        PolicyEnforcer.grantSmsPermissionSilently(this)

        buildChrome()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (etSearch.hasFocus() || query.isNotEmpty()) endSearch() else close()
            }
        })

        InstalledApps.cached()?.let { allApps = it }
        renderAll()

        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { InstalledApps.load(this@NotificationControlActivity, refresh = true) }
            allApps = loaded
            renderAppsSection()
        }
    }

    override fun onResume() {
        super.onResume()
        renderAll()
    }

    private fun buildChrome() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios.color(context, R.color.ios_bg))
        }

        // iOS Navigation Bar
        val nav = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(context, 44f))
        }
        val backBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ios.dp(context, 8f), 0, Ios.dp(context, 12f), 0)
            background = Ios.cellHighlight(context)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_ios_back)
                layoutParams = LinearLayout.LayoutParams(Ios.dp(context, 12f), Ios.dp(context, 21f))
            })
            addView(Ios.text(context, 17f, Ios.Weight.REGULAR, R.color.ios_blue, "Back").apply {
                setPadding(Ios.dp(context, 6f), 0, 0, 0)
            })
            setOnClickListener { close() }
        }
        nav.addView(backBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.CENTER_VERTICAL))

        nav.addView(
            Ios.text(this, 17f, Ios.Weight.SEMIBOLD, R.color.ios_label, "Notifications"),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        val actionsBtn = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_blue, "Actions").apply {
            gravity = Gravity.CENTER
            setPadding(Ios.dp(context, 12f), 0, Ios.dp(context, 16f), 0)
            background = Ios.cellHighlight(context)
            setOnClickListener { showQuickActionsSheet() }
        }
        nav.addView(actionsBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(nav)

        // iOS Search Bar
        val searchWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 6f), Ios.dp(context, 16f), Ios.dp(context, 8f))
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ios.rounded(Ios.color(context, R.color.ios_fill), Ios.dpf(context, 10f))
            setPadding(Ios.dp(context, 8f), 0, Ios.dp(context, 6f), 0)
            layoutParams = LinearLayout.LayoutParams(0, Ios.dp(context, 38f), 1f)
        }
        searchBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_ios_search)
            layoutParams = LinearLayout.LayoutParams(Ios.dp(context, 18f), Ios.dp(context, 18f))
        })
        etSearch = EditText(this).apply {
            hint = "Search apps"
            textSize = 17f
            typeface = Ios.font(context, Ios.Weight.REGULAR)
            setTextColor(Ios.color(context, R.color.ios_label))
            setHintTextColor(Ios.color(context, R.color.ios_secondary_label))
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = Ios.dp(context, 6f)
            }
        }
        searchBox.addView(etSearch)
        btnClearSearch = ImageView(this).apply {
            setImageResource(R.drawable.ic_ios_clear)
            val p = Ios.dp(context, 5f)
            setPadding(p, p, p, p)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(Ios.dp(context, 28f), Ios.dp(context, 28f))
            setOnClickListener { etSearch.text?.clear() }
        }
        searchBox.addView(btnClearSearch)
        searchWrap.addView(searchBox)

        btnCancelSearch = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_blue, "Cancel").apply {
            setPadding(Ios.dp(context, 12f), Ios.dp(context, 8f), 0, Ios.dp(context, 8f))
            visibility = View.GONE
            setOnClickListener { endSearch() }
        }
        searchWrap.addView(btnCancelSearch)
        root.addView(searchWrap)

        navHairline = Ios.hairlineView(this).apply { alpha = 0f }
        root.addView(navHairline)

        // Scrollable content (top control cards + searchable apps card)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, Ios.dp(context, 28f))
        }
        topContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        appsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(topContainer)
        content.addView(appsContainer)

        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                navHairline.alpha = if (scrollY > 0) 1f else 0f
            }
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(0, bars.top, 0, 0)
            scroll.setPadding(0, 0, 0, bars.bottom + Ios.dp(this, 24f))
            insets
        }

        setupSearch()
    }

    private fun setupSearch() {
        etSearch.setOnFocusChangeListener { _, focused ->
            if (focused) {
                btnCancelSearch.visibility = View.VISIBLE
            }
        }
        etSearch.doAfterTextChanged {
            query = it?.toString()?.trim().orEmpty()
            btnClearSearch.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
            topContainer.visibility = if (query.isEmpty()) View.VISIBLE else View.GONE
            renderAppsSection()
        }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else false
        }
    }

    private fun endSearch() {
        etSearch.text?.clear()
        etSearch.clearFocus()
        btnCancelSearch.visibility = View.GONE
        hideKeyboard()
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }

    private fun renderAll() {
        renderTopSections()
        renderAppsSection()
    }

    private fun renderTopSections() {
        topContainer.removeAllViews()
        topContainer.visibility = if (query.isEmpty()) View.VISIBLE else View.GONE
        val form = IosForm(this, topContainer)

        val masterOn = NotificationControlStore.isMasterFilterEnabled(this)
        val otpOn = NotificationControlStore.isOtpSafetyShieldEnabled(this)
        val autoLearnOn = NotificationControlStore.isAutoLearnEnabled(this)
        val mutedCount = NotificationControlStore.getPermanentlyMutedApps(this).size
        val blocked7d = NotificationControlStore.getBlockedCount7d(this)
        val globalBlockKws = NotificationControlStore.getGlobalBlockKeywords(this).size
        val globalAllowKws = NotificationControlStore.getGlobalAllowKeywords(this).size

        // 1. Smart Shield
        val shield = form.section(
            "Smart Shield",
            footer = if (masterOn) {
                "Automatically hides promotional emails, SMS offers and app deals across open apps. Apps turned OFF below stay strictly blocked in Android Settings."
            } else {
                "Smart filtering is paused — open apps show all notifications. Apps turned OFF below still remain blocked in Android Settings."
            }
        )
        shield.switchRow(
            "Smart Promo Shield",
            subtitle = "Gmail, Messages & all open apps",
            icon = R.drawable.ic_sym_bell,
            iconColor = R.color.ios_orange,
            checked = masterOn
        ) { on ->
            NotificationControlStore.setMasterFilterEnabled(this, on)
            renderTopSections()
        }
        if (masterOn) {
            shield.switchRow(
                "OTP & Bank Safety Shield",
                subtitle = "Always allow OTPs, payments & Re: replies",
                icon = R.drawable.ic_sym_lock,
                iconColor = R.color.ios_green,
                checked = otpOn
            ) { on ->
                NotificationControlStore.setOtpSafetyShieldEnabled(this, on)
            }
            shield.switchRow(
                "Auto-Learn Promo Senders",
                subtitle = "Remember repeat promotional senders",
                icon = R.drawable.ic_sym_bolt,
                iconColor = R.color.ios_indigo,
                checked = autoLearnOn
            ) { on ->
                NotificationControlStore.setAutoLearnEnabled(this, on)
            }
        }

        // 2. Activity & Global Keywords
        val activity = form.section(
            "Activity & Rules",
            footer = "Review blocked notifications from the last 7 days to 1-tap Allow any important sender, or Block senders from recent alerts."
        )
        activity.row(
            "Blocked & Recent Log",
            subtitle = "Last 7 days",
            icon = R.drawable.ic_sym_clock,
            iconColor = R.color.ios_red,
            value = if (blocked7d > 0) "$blocked7d blocked" else "View",
            chevron = true
        ) {
            startActivity(Intent(this, NotificationLogActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }
        activity.row(
            "Global Keywords",
            subtitle = "Block & always-allow words",
            icon = R.drawable.ic_sym_gear,
            iconColor = R.color.ios_blue,
            value = "$globalBlockKws / $globalAllowKws",
            chevron = true
        ) {
            startActivity(Intent(this, KeywordRulesActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }

        // 3. Quick Whole-App Controls
        val quick = form.section(
            "Quick Block",
            footer = "Blocks all non-essential apps inside Android Settings (keeps Phone, Messages, Gmail, WhatsApp, Banking, Alarms and EJ Outreach ON)."
        )
        quick.buttonRow("Block All Non-Essential Apps", colorRes = R.color.ios_blue, center = false, icon = R.drawable.ic_sym_lock, iconColor = R.color.ios_red) {
            confirmBlockNonEssential()
        }
        if (mutedCount > 0) {
            quick.buttonRow("Unblock All Muted Apps ($mutedCount)", colorRes = R.color.ios_red, center = true) {
                confirmUnblockAll()
            }
        }
    }

    private fun renderAppsSection() {
        appsContainer.removeAllViews()
        val form = IosForm(this, appsContainer)

        val mutedSet = NotificationControlStore.getPermanentlyMutedApps(this)
        val q = query.lowercase()
        val filtered = allApps.filter { app ->
            q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q)
        }

        val sorted = filtered.sortedWith(
            compareBy<AppInfo> { priorityBucket(it.packageName, mutedSet) }
                .thenBy { it.label.lowercase() }
        )

        val header = if (query.isNotEmpty()) {
            "Results (${sorted.size})"
        } else if (mutedSet.isNotEmpty()) {
            "Apps · ${mutedSet.size} Blocked in OS"
        } else {
            "Apps (${sorted.size})"
        }

        val section = form.section(
            header = header,
            footer = "Tap any app to control its senders, promo filter and keywords. Turn a switch OFF to permanently block its notifications in Android Settings."
        )

        if (sorted.isEmpty()) {
            section.addCustom(
                Ios.centered(
                    Ios.text(this, 15f, Ios.Weight.REGULAR, R.color.ios_secondary_label, if (allApps.isEmpty()) "Loading apps…" else "No matching apps")
                ).apply {
                    setPadding(0, Ios.dp(context, 22f), 0, Ios.dp(context, 22f))
                }
            )
            return
        }

        sorted.forEach { app ->
            section.addCustom(buildAppRow(app), insetDp = 62f)
        }
    }

    private fun priorityBucket(pkg: String, mutedSet: Set<String>): Int = when {
        NotificationRuleEngine.isEmailApp(pkg) -> 0
        NotificationRuleEngine.isMessagingApp(pkg) -> 1
        pkg in mutedSet -> 2
        else -> 3
    }

    private fun buildAppRow(app: AppInfo): View {
        val summary = NotificationControlStore.getAppSummary(this, app.packageName)
        val isProtected = NotificationRuleEngine.isProtectedApp(app.packageName)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Ios.dp(context, 56f)
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 9f), Ios.dp(context, 16f), Ios.dp(context, 9f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Clickable left+middle region opens per-app granular control
        val leftTap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ios.cellHighlight(context)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { openAppDetail(app) }
        }

        val iconView = ImageView(this).apply {
            setImageDrawable(app.icon)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ios.rounded(Color.TRANSPARENT, Ios.dpf(context, 7f))
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            val sz = Ios.dp(context, 32f)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = Ios.dp(context, 14f)
            }
        }
        leftTap.addView(iconView)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_label, app.label).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = Ios.text(this, 13f, Ios.Weight.REGULAR, R.color.ios_secondary_label).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, Ios.dp(context, 2f), 0, 0)
        }

        fun updateSubtitle(muted: Boolean) {
            val s = NotificationControlStore.getAppSummary(this, app.packageName)
            val mutedSenders = s.mutedSenderCount + s.autoMutedSenderCount
            when {
                isProtected -> {
                    subTv.text = "Protected · Always allowed"
                    subTv.setTextColor(Ios.color(this, R.color.ios_secondary_label))
                }
                muted -> {
                    subTv.text = "Blocked in OS Settings"
                    subTv.setTextColor(Ios.color(this, R.color.ios_red))
                }
                mutedSenders > 0 -> {
                    subTv.text = "Smart filter · $mutedSenders sender${if (mutedSenders == 1) "" else "s"} muted"
                    subTv.setTextColor(Ios.color(this, R.color.ios_orange))
                }
                s.autoPromoEnabled -> {
                    subTv.text = when {
                        NotificationRuleEngine.isEmailApp(app.packageName) -> "Promo email shield ON · Tap to customize"
                        NotificationRuleEngine.isMessagingApp(app.packageName) -> "Promo SMS shield ON · Tap to customize"
                        else -> "Smart promo ON · Tap for senders"
                    }
                    subTv.setTextColor(Ios.color(this, R.color.ios_secondary_label))
                }
                else -> {
                    subTv.text = "All notifications allowed"
                    subTv.setTextColor(Ios.color(this, R.color.ios_secondary_label))
                }
            }
        }
        updateSubtitle(summary.permanentlyMuted)

        textCol.addView(titleTv)
        textCol.addView(subTv)
        leftTap.addView(textCol)

        leftTap.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_ios_chevron)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = Ios.dp(context, 8f)
                marginEnd = Ios.dp(context, 10f)
            }
        })

        row.addView(leftTap)

        val sw = IosSwitch(this).apply {
            setChecked(!summary.permanentlyMuted)
            isEnabled = !isProtected
            onCheckedChange = { allow ->
                val muted = !allow
                val ok = NotificationControlStore.setAppPermanentlyMuted(this@NotificationControlActivity, app.packageName, muted)
                if (ok) {
                    updateSubtitle(muted)
                    renderTopSections()
                    IosHud.show(
                        this@NotificationControlActivity,
                        if (muted) "Blocked in OS" else "Allowed",
                        if (muted) R.drawable.ic_sym_lock else R.drawable.ic_ios_checkmark
                    )
                } else {
                    setChecked(true, animate = true, fromUser = false)
                }
            }
        }
        row.addView(sw)

        return row
    }

    private fun openAppDetail(app: AppInfo) {
        val intent = Intent(this, AppNotificationDetailActivity::class.java).apply {
            putExtra(AppNotificationDetailActivity.EXTRA_PACKAGE, app.packageName)
            putExtra(AppNotificationDetailActivity.EXTRA_LABEL, app.label)
        }
        startActivity(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
    }

    private fun showQuickActionsSheet() {
        val mutedCount = NotificationControlStore.getPermanentlyMutedApps(this).size
        val sheet = IosActionSheet(this).title("Notification Control")
        sheet.option("Block All Non-Essential Apps") { confirmBlockNonEssential() }
        if (mutedCount > 0) {
            sheet.option("Unblock All Muted Apps ($mutedCount)", destructive = true) { confirmUnblockAll() }
        }
        sheet.option("Global Block & Allow Keywords") {
            startActivity(Intent(this, KeywordRulesActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }
        sheet.option("View 7-Day Blocked & Recent Log") {
            startActivity(Intent(this, NotificationLogActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }
        sheet.show()
    }

    private fun confirmBlockNonEssential() {
        val currentlyMuted = NotificationControlStore.getPermanentlyMutedApps(this)
        val targets = allApps
            .map { it.packageName }
            .filter { !NotificationRuleEngine.isEssentialApp(it) && it !in currentlyMuted }

        if (targets.isEmpty()) {
            IosAlert(this)
                .title("Already Clean")
                .message("All non-essential apps are already blocked in Android Settings.")
                .action("OK", IosAlert.Style.PREFERRED)
                .show()
            return
        }

        IosAlert(this)
            .title("Block ${targets.size} Apps?")
            .message("Notifications for ${targets.size} non-essential apps will be permanently blocked inside Android Settings.\n\nPhone, Messages, Gmail, WhatsApp, Banking, Alarms and EJ Outreach stay ON.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Block All", IosAlert.Style.DESTRUCTIVE) {
                lifecycleScope.launch {
                    val count = withContext(Dispatchers.IO) {
                        NotificationControlStore.setMultipleAppsPermanentlyMuted(this@NotificationControlActivity, targets, muted = true)
                    }
                    IosHud.show(this@NotificationControlActivity, "$count Blocked", R.drawable.ic_sym_lock)
                    renderAll()
                }
            }
            .show()
    }

    private fun confirmUnblockAll() {
        val muted = NotificationControlStore.getPermanentlyMutedApps(this)
        if (muted.isEmpty()) return
        IosAlert(this)
            .title("Unblock ${muted.size} Apps?")
            .message("Restore OS notifications for all ${muted.size} permanently muted apps? Smart Promo Shield will still filter promos inside them.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Unblock All", IosAlert.Style.PREFERRED) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        NotificationControlStore.setMultipleAppsPermanentlyMuted(this@NotificationControlActivity, muted, muted = false)
                    }
                    IosHud.show(this@NotificationControlActivity, "Unblocked")
                    renderAll()
                }
            }
            .show()
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.ios_pop_in, R.anim.ios_pop_out)
    }
}
