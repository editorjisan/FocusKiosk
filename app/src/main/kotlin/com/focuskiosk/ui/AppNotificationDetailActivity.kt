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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.focuskiosk.R
import com.focuskiosk.notifications.NotificationControlStore
import com.focuskiosk.notifications.NotificationRuleEngine
import com.focuskiosk.policy.PolicyEnforcer
import com.focuskiosk.ui.ios.Ios
import com.focuskiosk.ui.ios.IosAlert
import com.focuskiosk.ui.ios.IosForm
import com.focuskiosk.ui.ios.IosHud
import com.focuskiosk.ui.ios.IosSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AppNotificationDetailActivity
 * ─────────────────────────────
 * Granular per-app notification control (Gmail, Messages, WhatsApp, bKash, Chrome, or any open app):
 *  • Whole-app OS-level Allow / Hard Block switch.
 *  • Per-app Auto-Block Promos switch & custom Block/Allow Keywords.
 *  • Per-sender ON/OFF list (decide "এটা লাগবে / এটা লাগবে না" for every sender/source).
 *  • Manual "+ Add" button to pre-block or pre-allow any sender name/email.
 */
class AppNotificationDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PACKAGE = "extra_package"
        const val EXTRA_LABEL = "extra_label"
    }

    private lateinit var packageNameTarget: String
    private lateinit var appLabel: String
    private lateinit var topContainer: LinearLayout
    private lateinit var sendersContainer: LinearLayout
    private lateinit var searchWrap: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageView
    private lateinit var navHairline: View

    private var allSenders: List<NotificationControlStore.SenderUiItem> = emptyList()
    private var senderQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        packageNameTarget = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (packageNameTarget.isEmpty()) {
            finish()
            return
        }
        appLabel = intent.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() }
            ?: runCatching {
                val info = packageManager.getApplicationInfo(packageNameTarget, 0)
                packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(packageNameTarget)

        if (NotificationRuleEngine.isMessagingApp(packageNameTarget)) {
            PolicyEnforcer.grantSmsPermissionSilently(this)
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        buildChrome()
        loadAndRender()
    }

    override fun onResume() {
        super.onResume()
        loadAndRender()
    }

    private fun buildChrome() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios.color(context, R.color.ios_bg))
        }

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
            Ios.text(this, 17f, Ios.Weight.SEMIBOLD, R.color.ios_label, appLabel).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = Ios.dp(context, 200f)
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        val addBtn = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_blue, "Add").apply {
            gravity = Gravity.CENTER
            setPadding(Ios.dp(context, 12f), 0, Ios.dp(context, 16f), 0)
            background = Ios.cellHighlight(context)
            setOnClickListener { promptAddSender() }
        }
        nav.addView(addBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(nav)

        navHairline = Ios.hairlineView(this).apply { alpha = 0f }
        root.addView(navHairline)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, Ios.dp(context, 28f))
        }
        topContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(topContainer)

        // Inline search bar for senders (shown when app is unmuted & has multiple senders)
        searchWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 16f), Ios.dp(context, 16f), 0)
            visibility = View.GONE
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ios.rounded(Ios.color(context, R.color.ios_fill), Ios.dpf(context, 10f))
            setPadding(Ios.dp(context, 8f), 0, Ios.dp(context, 6f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(context, 36f))
        }
        searchBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_ios_search)
            layoutParams = LinearLayout.LayoutParams(Ios.dp(context, 17f), Ios.dp(context, 17f))
        })
        etSearch = EditText(this).apply {
            hint = "Search senders"
            textSize = 16f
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
            layoutParams = LinearLayout.LayoutParams(Ios.dp(context, 26f), Ios.dp(context, 26f))
            setOnClickListener { etSearch.text?.clear() }
        }
        searchBox.addView(btnClearSearch)
        searchWrap.addView(searchBox)
        content.addView(searchWrap)

        sendersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sendersContainer)

        val scroll = ScrollView(this).apply {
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

        etSearch.doAfterTextChanged {
            senderQuery = it?.toString()?.trim().orEmpty()
            btnClearSearch.visibility = if (senderQuery.isEmpty()) View.GONE else View.VISIBLE
            renderSenders()
        }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(etSearch.windowToken, 0)
                true
            } else false
        }
    }

    private fun loadAndRender() {
        renderTop()
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                NotificationControlStore.getSendersForApp(this@AppNotificationDetailActivity, packageNameTarget)
            }
            allSenders = loaded
            renderSenders()
        }
    }

    private fun renderTop() {
        topContainer.removeAllViews()
        val form = IosForm(this, topContainer)
        val isMuted = NotificationControlStore.isAppPermanentlyMuted(this, packageNameTarget)
        val isProtected = NotificationRuleEngine.isProtectedApp(packageNameTarget)

        // 1. OS-level Notification Access
        val access = form.section(
            "Android Settings Lock",
            footer = when {
                isProtected -> "$appLabel is a protected system/essential app and cannot be muted."
                isMuted -> "Blocked inside Android Settings. Zero sound or banners, even after reboot or Focus Lock expiry. Turn ON to restore notifications."
                else -> "Notifications are enabled. Turn OFF to permanently block every notification from $appLabel at the Android OS level."
            }
        )
        val allowRow = access.switchRow(
            "Allow Notifications",
            subtitle = if (isMuted) "Blocked in OS Settings" else "Enabled",
            icon = R.drawable.ic_sym_bell,
            iconColor = if (isMuted) R.color.ios_red else R.color.ios_green,
            checked = !isMuted
        ) { allow ->
            val ok = NotificationControlStore.setAppPermanentlyMuted(this, packageNameTarget, muted = !allow)
            if (ok) {
                IosHud.show(this, if (allow) "Allowed" else "Blocked in OS", if (allow) R.drawable.ic_ios_checkmark else R.drawable.ic_sym_lock)
                loadAndRender()
            }
        }
        if (isProtected) {
            allowRow.switch?.isEnabled = false
        }

        if (isMuted) {
            searchWrap.visibility = View.GONE
            sendersContainer.removeAllViews()
            return
        }

        // 2. Smart Filter & Custom Keywords
        val autoPromo = NotificationControlStore.isAppAutoPromoEnabled(this, packageNameTarget)
        val appBlockKws = NotificationControlStore.getAppBlockKeywords(this, packageNameTarget).size
        val appAllowKws = NotificationControlStore.getAppAllowKeywords(this, packageNameTarget).size

        val filterFooter = when {
            NotificationRuleEngine.isEmailApp(packageNameTarget) ->
                "Hides newsletters, discounts and marketing emails automatically while keeping client replies (Re:), OTPs and bank alerts."
            NotificationRuleEngine.isMessagingApp(packageNameTarget) ->
                "Hides promotional SMS (GP, Robi, offers, bundles) while always keeping OTPs, bKash/Nagad and bank alerts."
            else ->
                "Automatically catches promo/cashback/offer notifications inside $appLabel while keeping OTP and transaction alerts safe."
        }
        val filter = form.section("Smart Filter", footer = filterFooter)
        filter.switchRow(
            "Auto-Block Promos",
            icon = R.drawable.ic_sym_bolt,
            iconColor = R.color.ios_orange,
            checked = autoPromo
        ) { on ->
            NotificationControlStore.setAppAutoPromoEnabled(this, packageNameTarget, on)
            loadAndRender()
        }
        filter.row(
            "App Keywords",
            subtitle = "Custom block & allow words for $appLabel",
            icon = R.drawable.ic_sym_gear,
            iconColor = R.color.ios_blue,
            value = if (appBlockKws + appAllowKws == 0) "None" else "$appBlockKws / $appAllowKws",
            chevron = true
        ) {
            val intent = Intent(this, KeywordRulesActivity::class.java).apply {
                putExtra(KeywordRulesActivity.EXTRA_PACKAGE, packageNameTarget)
                putExtra(KeywordRulesActivity.EXTRA_LABEL, appLabel)
            }
            startActivity(intent)
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }
    }

    private fun renderSenders() {
        sendersContainer.removeAllViews()
        if (NotificationControlStore.isAppPermanentlyMuted(this, packageNameTarget)) {
            searchWrap.visibility = View.GONE
            return
        }

        searchWrap.visibility = if (allSenders.size > 6 || senderQuery.isNotEmpty()) View.VISIBLE else View.GONE

        val q = senderQuery.lowercase()
        val shown = allSenders.filter { s ->
            q.isEmpty() || s.displayName.lowercase().contains(q) || s.sample.lowercase().contains(q)
        }

        val form = IosForm(this, sendersContainer)
        val section = form.section(
            header = "Senders & Sources (${shown.size})",
            footer = "ON = keep notifications. OFF = hide them. OTPs, verification codes and bank/bKash transactions always come through when Safety Shield is on.",
            action = "Add"
        ) { promptAddSender() }

        if (shown.isEmpty()) {
            section.addCustom(
                Ios.centered(
                    Ios.text(
                        this, 15f, Ios.Weight.REGULAR, R.color.ios_secondary_label,
                        if (senderQuery.isNotEmpty()) "No matching senders"
                        else "No senders recorded yet.\nNew senders appear here automatically as notifications arrive."
                    ).apply { gravity = Gravity.CENTER }
                ).apply {
                    setPadding(Ios.dp(context, 20f), Ios.dp(context, 22f), Ios.dp(context, 20f), Ios.dp(context, 22f))
                }
            )
            return
        }

        shown.forEach { item ->
            section.addCustom(buildSenderRow(item), insetDp = 16f)
        }
    }

    private fun buildSenderRow(item: NotificationControlStore.SenderUiItem): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Ios.dp(context, 52f)
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 9f), Ios.dp(context, 16f), Ios.dp(context, 9f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = Ios.dp(context, 12f)
            }
        }

        val titleTv = Ios.text(this, 16f, Ios.Weight.REGULAR, R.color.ios_label, item.displayName).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val subTv = Ios.text(this, 13f, Ios.Weight.REGULAR, R.color.ios_secondary_label).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, Ios.dp(context, 2f), 0, 0)
        }

        fun updateSub(allowed: Boolean, status: String) {
            val parts = mutableListOf<String>()
            parts.add(status)
            if (item.count > 0) parts.add("${item.count} msg${if (item.count == 1) "" else "s"}")
            if (item.sample.isNotEmpty()) parts.add(item.sample)
            subTv.text = parts.joinToString(" · ")
            subTv.setTextColor(
                Ios.color(
                    this,
                    if (allowed) R.color.ios_secondary_label else R.color.ios_orange
                )
            )
        }
        updateSub(item.allowed, item.statusLabel)

        textCol.addView(titleTv)
        textCol.addView(subTv)
        row.addView(textCol)

        val sw = IosSwitch(this).apply {
            setChecked(item.allowed)
            onCheckedChange = { allow ->
                NotificationControlStore.setSenderAllowed(this@AppNotificationDetailActivity, packageNameTarget, item.displayName, allow)
                updateSub(allow, if (allow) "Always allowed" else "Muted")
            }
        }
        row.addView(sw)
        row.background = Ios.cellHighlight(this)
        row.setOnClickListener { sw.setChecked(!sw.isChecked, animate = true, fromUser = true) }
        return row
    }

    private fun promptAddSender() {
        val alert = IosAlert(this)
            .title("Add Sender Rule")
            .message("Enter a sender name, brand or email address for $appLabel.")
        val field = alert.field("e.g. Daraz, LinkedIn, GP Offer")
        alert.action("Block Sender", IosAlert.Style.DESTRUCTIVE) {
            if (field.value.isNotEmpty()) {
                NotificationControlStore.setSenderAllowed(this, packageNameTarget, field.value, allow = false)
                IosHud.show(this, "Muted", R.drawable.ic_sym_lock)
                loadAndRender()
            }
        }.action("Always Allow", IosAlert.Style.PREFERRED) {
            if (field.value.isNotEmpty()) {
                NotificationControlStore.setSenderAllowed(this, packageNameTarget, field.value, allow = true)
                IosHud.show(this, "Allowed")
                loadAndRender()
            }
        }.action("Cancel", IosAlert.Style.CANCEL).show()
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.ios_pop_in, R.anim.ios_pop_out)
    }
}
