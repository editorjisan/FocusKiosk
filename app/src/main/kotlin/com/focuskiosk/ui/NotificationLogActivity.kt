package com.focuskiosk.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.focuskiosk.R
import com.focuskiosk.notifications.NotificationControlStore
import com.focuskiosk.notifications.NotificationRuleEngine
import com.focuskiosk.ui.ios.Ios
import com.focuskiosk.ui.ios.IosActionSheet
import com.focuskiosk.ui.ios.IosForm
import com.focuskiosk.ui.ios.IosHud
import com.focuskiosk.ui.ios.IosSegmented
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * NotificationLogActivity
 * ───────────────────────
 * 7-day rolling Blocked & Recent Activity log with iOS Segmented Control.
 *  • Tap any Blocked item → 1-tap "Always Allow <Sender>" (teaches auto-learner).
 *  • Tap any Recent item → 1-tap "Block <Sender>" or "Block Whole App (OS Level)".
 */
class NotificationLogActivity : AppCompatActivity() {

    private lateinit var segHolder: FrameLayout
    private lateinit var listContainer: LinearLayout
    private lateinit var navHairline: View
    private var selectedTab = 0 // 0 = Blocked, 1 = Recent Allowed

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        buildChrome()
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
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
            Ios.text(this, 17f, Ios.Weight.SEMIBOLD, R.color.ios_label, "Activity (7 Days)"),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        val clearBtn = Ios.text(this, 17f, Ios.Weight.REGULAR, R.color.ios_blue, "Clear").apply {
            gravity = Gravity.CENTER
            setPadding(Ios.dp(context, 12f), 0, Ios.dp(context, 16f), 0)
            background = Ios.cellHighlight(context)
            setOnClickListener { showClearSheet() }
        }
        nav.addView(clearBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(nav)

        segHolder = FrameLayout(this).apply {
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 6f), Ios.dp(context, 16f), Ios.dp(context, 10f))
        }
        root.addView(segHolder)

        navHairline = Ios.hairlineView(this).apply { alpha = 0f }
        root.addView(navHairline)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, Ios.dp(context, 28f))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(listContainer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                navHairline.alpha = if (scrollY > 0) 1f else 0f
            }
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, 0)
            scroll.setPadding(0, 0, 0, bars.bottom + Ios.dp(this, 24f))
            insets
        }
    }

    private fun render() {
        val blocked = NotificationControlStore.getLog(this, blockedOnly = true)
        val allowed = NotificationControlStore.getLog(this, blockedOnly = false)

        segHolder.removeAllViews()
        val seg = IosSegmented(
            this,
            listOf("Blocked (${blocked.size})", "Recent (${allowed.size})"),
            selectedTab
        ) { idx ->
            selectedTab = idx
            renderList(if (selectedTab == 0) blocked else allowed)
        }
        segHolder.addView(seg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        renderList(if (selectedTab == 0) blocked else allowed)
    }

    private fun renderList(entries: List<NotificationControlStore.NotifLogEntry>) {
        listContainer.removeAllViews()
        val form = IosForm(this, listContainer)
        val header = if (selectedTab == 0) "Blocked Notifications" else "Recent Allowed Notifications"
        val footer = if (selectedTab == 0) {
            "Tap any blocked notification to Always Allow that sender. Logs clear automatically after 7 days."
        } else {
            "Tap any recent notification to Block that sender or permanently block the whole app."
        }
        val section = form.section(header = header, footer = footer)

        if (entries.isEmpty()) {
            section.addCustom(
                Ios.centered(
                    Ios.text(
                        this, 15f, Ios.Weight.REGULAR, R.color.ios_secondary_label,
                        if (selectedTab == 0) "No blocked notifications in the last 7 days."
                        else "No recent notifications recorded yet."
                    ).apply { gravity = Gravity.CENTER }
                ).apply {
                    setPadding(Ios.dp(context, 20f), Ios.dp(context, 28f), Ios.dp(context, 20f), Ios.dp(context, 28f))
                }
            )
            return
        }

        entries.forEach { entry ->
            section.addCustom(buildEntryRow(entry), insetDp = 16f)
        }
    }

    private fun buildEntryRow(entry: NotificationControlStore.NotifLogEntry): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ios.dp(context, 16f), Ios.dp(context, 11f), Ios.dp(context, 16f), Ios.dp(context, 11f))
            background = Ios.cellHighlight(context)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { onEntryTapped(entry) }
        }

        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topLine.addView(
            Ios.text(this, 12f, Ios.Weight.MEDIUM, R.color.ios_secondary_label, "${entry.appLabel} · ${formatRelative(entry.timestampMs)}").apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        val reasonColor = when {
            entry.blocked -> R.color.ios_red
            entry.reason.contains("OTP", ignoreCase = true) || entry.reason.contains("Safety", ignoreCase = true) -> R.color.ios_green
            else -> R.color.ios_blue
        }
        topLine.addView(
            Ios.text(this, 11f, Ios.Weight.SEMIBOLD, reasonColor, entry.reason).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(Ios.dp(context, 8f), 0, 0, 0)
            }
        )
        row.addView(topLine)

        row.addView(
            Ios.text(this, 16f, Ios.Weight.SEMIBOLD, R.color.ios_label, entry.sender).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, Ios.dp(context, 3f), 0, 0)
            }
        )

        if (entry.text.isNotEmpty()) {
            row.addView(
                Ios.text(this, 13f, Ios.Weight.REGULAR, R.color.ios_secondary_label, entry.text).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, Ios.dp(context, 2f), 0, 0)
                }
            )
        }
        return row
    }

    private fun onEntryTapped(entry: NotificationControlStore.NotifLogEntry) {
        val sheet = IosActionSheet(this).title("${entry.appLabel} · ${entry.sender}")
        if (entry.blocked) {
            sheet.option("Always Allow “${entry.sender}”") {
                NotificationControlStore.setSenderAllowed(this, entry.packageName, entry.sender, allow = true)
                IosHud.show(this, "Allowed")
                render()
            }
        } else {
            sheet.option("Block Sender “${entry.sender}”", destructive = true) {
                NotificationControlStore.setSenderAllowed(this, entry.packageName, entry.sender, allow = false)
                IosHud.show(this, "Sender Blocked", R.drawable.ic_sym_lock)
                render()
            }
            if (!NotificationRuleEngine.isProtectedApp(entry.packageName)) {
                sheet.option("Block All from ${entry.appLabel} (OS Level)", destructive = true) {
                    NotificationControlStore.setAppPermanentlyMuted(this, entry.packageName, muted = true)
                    IosHud.show(this, "Blocked in OS", R.drawable.ic_sym_lock)
                    render()
                }
            }
        }
        sheet.option("Open ${entry.appLabel} Settings") {
            startActivity(
                Intent(this, AppNotificationDetailActivity::class.java).apply {
                    putExtra(AppNotificationDetailActivity.EXTRA_PACKAGE, entry.packageName)
                    putExtra(AppNotificationDetailActivity.EXTRA_LABEL, entry.appLabel)
                }
            )
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.ios_push_in, R.anim.ios_push_out)
        }
        sheet.show()
    }

    private fun showClearSheet() {
        IosActionSheet(this)
            .title("Clear Activity Log")
            .option("Clear Blocked Log", destructive = true) {
                NotificationControlStore.clearLog(this, blockedOnly = true)
                IosHud.show(this, "Cleared")
                render()
            }
            .option("Clear Recent Log", destructive = true) {
                NotificationControlStore.clearLog(this, blockedOnly = false)
                IosHud.show(this, "Cleared")
                render()
            }
            .option("Clear All Logs", destructive = true) {
                NotificationControlStore.clearLog(this, blockedOnly = null)
                IosHud.show(this, "Cleared")
                render()
            }
            .show()
    }

    private fun formatRelative(ts: Long): String {
        val diff = (System.currentTimeMillis() - ts).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = mins / 60L
        val days = hours / 24L
        return when {
            mins < 1 -> "Just now"
            mins < 60 -> "${mins}m ago"
            hours < 24 -> "${hours}h ago"
            days == 1L -> "Yesterday"
            days < 7 -> "${days}d ago"
            else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(ts))
        }
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.ios_pop_in, R.anim.ios_pop_out)
    }
}
