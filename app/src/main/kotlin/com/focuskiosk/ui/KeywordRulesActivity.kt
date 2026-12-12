package com.focuskiosk.ui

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
import com.focuskiosk.ui.ios.Ios
import com.focuskiosk.ui.ios.IosAlert
import com.focuskiosk.ui.ios.IosForm
import com.focuskiosk.ui.ios.IosHud

/**
 * KeywordRulesActivity
 * ────────────────────
 * iOS Settings-style manager for Block Keywords and Always-Allow Keywords.
 * Works globally (EXTRA_PACKAGE omitted) or scoped to a single app (EXTRA_PACKAGE provided).
 */
class KeywordRulesActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PACKAGE = "extra_package"
        const val EXTRA_LABEL = "extra_label"
    }

    private var targetPkg: String? = null
    private var targetLabel: String? = null
    private lateinit var formContainer: LinearLayout
    private lateinit var navHairline: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetPkg = intent.getStringExtra(EXTRA_PACKAGE)?.takeIf { it.isNotBlank() }
        targetLabel = intent.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        buildChrome()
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

        val titleText = if (targetLabel != null) "${targetLabel} Keywords" else "Global Keywords"
        nav.addView(
            Ios.text(this, 17f, Ios.Weight.SEMIBOLD, R.color.ios_label, titleText).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = Ios.dp(context, 220f)
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        root.addView(nav)

        navHairline = Ios.hairlineView(this).apply { alpha = 0f }
        root.addView(navHairline)

        formContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, Ios.dp(context, 28f))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(formContainer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
    }

    private fun render() {
        formContainer.removeAllViews()
        val form = IosForm(this, formContainer)
        val pkg = targetPkg

        val blockKws = (if (pkg == null) NotificationControlStore.getGlobalBlockKeywords(this)
        else NotificationControlStore.getAppBlockKeywords(this, pkg)).sorted()

        val allowKws = (if (pkg == null) NotificationControlStore.getGlobalAllowKeywords(this)
        else NotificationControlStore.getAppAllowKeywords(this, pkg)).sorted()

        // 1. Always Allow Keywords
        val allowSec = form.section(
            header = "Always Allow Keywords (${allowKws.size})",
            footer = "Notifications containing any of these words always come through, even if a promo keyword also matches.",
            action = "Add"
        ) { promptAddKeyword(isAllow = true) }

        if (allowKws.isEmpty()) {
            allowSec.addCustom(emptyHint("No custom allow keywords"))
        } else {
            allowKws.forEach { kw ->
                allowSec.row(kw, value = "Remove", titleColor = R.color.ios_label) {
                    confirmRemoveKeyword(kw, isAllow = true)
                }
            }
        }

        // 2. Block Keywords
        val blockSec = form.section(
            header = "Block Keywords (${blockKws.size})",
            footer = if (pkg == null) {
                "Pre-loaded with English & Bangla promotional triggers. Tap any keyword to remove it, or tap Add to block custom words."
            } else {
                "Extra block keywords specific to $targetLabel. Tap any keyword to remove it."
            },
            action = "Add"
        ) { promptAddKeyword(isAllow = false) }

        if (blockKws.isEmpty()) {
            blockSec.addCustom(emptyHint("No custom block keywords"))
        } else {
            blockKws.forEach { kw ->
                blockSec.row(kw, value = "Remove", titleColor = R.color.ios_label) {
                    confirmRemoveKeyword(kw, isAllow = false)
                }
            }
        }

        if (pkg == null) {
            val resetSec = form.section()
            resetSec.buttonRow("Restore Default Promo Keywords", colorRes = R.color.ios_blue, center = true) {
                IosAlert(this)
                    .title("Restore Defaults?")
                    .message("Reset global Block & Allow keywords back to the smart English & Bangla promo defaults?")
                    .action("Cancel", IosAlert.Style.CANCEL)
                    .action("Restore", IosAlert.Style.PREFERRED) {
                        NotificationControlStore.resetGlobalKeywordsToDefaults(this)
                        IosHud.show(this, "Restored")
                        render()
                    }
                    .show()
            }
        }
    }

    private fun emptyHint(text: String): View =
        Ios.centered(Ios.text(this, 15f, Ios.Weight.REGULAR, R.color.ios_secondary_label, text)).apply {
            setPadding(0, Ios.dp(context, 18f), 0, Ios.dp(context, 18f))
        }

    private fun promptAddKeyword(isAllow: Boolean) {
        val alert = IosAlert(this)
            .title(if (isAllow) "Add Allow Keyword" else "Add Block Keyword")
            .message(
                if (isAllow) "Notifications containing this word or phrase will always be allowed."
                else "Notifications containing this word or phrase will be automatically hidden."
            )
        val field = alert.field(if (isAllow) "e.g. client, urgent, invoice" else "e.g. cashback, loan, offer")
        alert.action("Cancel", IosAlert.Style.CANCEL)
            .action("Add", IosAlert.Style.PREFERRED) {
                val kw = field.value
                if (kw.length >= 2) {
                    val pkg = targetPkg
                    if (pkg == null) {
                        if (isAllow) NotificationControlStore.addGlobalAllowKeyword(this, kw)
                        else NotificationControlStore.addGlobalBlockKeyword(this, kw)
                    } else {
                        if (isAllow) NotificationControlStore.addAppAllowKeyword(this, pkg, kw)
                        else NotificationControlStore.addAppBlockKeyword(this, pkg, kw)
                    }
                    IosHud.show(this, "Added")
                    render()
                }
            }.show()
    }

    private fun confirmRemoveKeyword(kw: String, isAllow: Boolean) {
        IosAlert(this)
            .title("Remove “$kw”?")
            .message("Stop matching this ${if (isAllow) "allow" else "block"} keyword.")
            .action("Cancel", IosAlert.Style.CANCEL)
            .action("Remove", IosAlert.Style.DESTRUCTIVE) {
                val pkg = targetPkg
                if (pkg == null) {
                    if (isAllow) NotificationControlStore.removeGlobalAllowKeyword(this, kw)
                    else NotificationControlStore.removeGlobalBlockKeyword(this, kw)
                } else {
                    if (isAllow) NotificationControlStore.removeAppAllowKeyword(this, pkg, kw)
                    else NotificationControlStore.removeAppBlockKeyword(this, pkg, kw)
                }
                render()
            }.show()
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.ios_pop_in, R.anim.ios_pop_out)
    }
}
