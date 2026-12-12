package com.focuskiosk.notifications

import android.content.Context
import android.util.Log
import com.focuskiosk.policy.PolicyEnforcer
import com.focuskiosk.sms.SmsFilter
import com.focuskiosk.storage.SecureStorage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * NotificationControlStore
 * ────────────────────────
 * Thread-safe, zero-jank persistent store for:
 *  • Global notification settings (Smart Promo Shield, OTP Safety Shield, Auto-Learn, keywords)
 *  • Permanently OS-muted apps (mirrored to SecureStorage so PolicyEnforcer / Watchdog / Boot
 *    can enforce OS-level blocks even before full state loads)
 *  • Per-app sender overrides (muted / allowed / auto-learned promo senders) & custom keywords
 *  • Seen senders per app (auto-populated from live notifications + SMS inbox)
 *  • 7-day rolling Blocked & Recent Activity Log (max 250 entries)
 */
object NotificationControlStore {

    private const val TAG = "NotifControlStore"
    private const val STATE_FILE = "notif_control_state_v1.json"
    private const val LOG_RETENTION_MS = 7L * 24 * 60 * 60 * 1000L
    private const val MAX_LOG_ENTRIES = 250
    private const val MAX_SENDERS_PER_APP = 150

    data class SeenSender(
        val displayName: String,
        val count: Int,
        val lastSample: String,
        val lastMs: Long,
        val lastBlocked: Boolean,
        val lastReason: String
    )

    data class NotifLogEntry(
        val id: Long,
        val timestampMs: Long,
        val packageName: String,
        val appLabel: String,
        val sender: String,
        val text: String,
        val blocked: Boolean,
        val reason: String
    )

    private data class MutableAppState(
        var autoPromoEnabled: Boolean = true,
        val mutedSenders: MutableSet<String> = linkedSetOf(),
        val allowedSenders: MutableSet<String> = linkedSetOf(),
        val autoMutedSenders: MutableSet<String> = linkedSetOf(),
        val promoHitCounts: MutableMap<String, Int> = linkedMapOf(),
        val blockKeywords: MutableSet<String> = linkedSetOf(),
        val allowKeywords: MutableSet<String> = linkedSetOf(),
        val seenSenders: MutableMap<String, SeenSender> = linkedMapOf()
    ) {
        fun toPolicy(): NotificationRuleEngine.AppPolicy = NotificationRuleEngine.AppPolicy(
            autoPromoEnabled = autoPromoEnabled,
            mutedSenders = mutedSenders.toSet(),
            allowedSenders = allowedSenders.toSet(),
            autoMutedSenders = autoMutedSenders.toSet(),
            blockKeywords = blockKeywords.toSet(),
            allowKeywords = allowKeywords.toSet()
        )
    }

    private data class StoreState(
        var masterFilterEnabled: Boolean = true,
        var otpSafetyShieldEnabled: Boolean = true,
        var autoLearnEnabled: Boolean = true,
        val permanentlyMutedApps: MutableSet<String> = linkedSetOf(),
        val globalBlockKeywords: MutableSet<String> = NotificationRuleEngine.DEFAULT_GLOBAL_BLOCK_KEYWORDS.toMutableSet(),
        val globalAllowKeywords: MutableSet<String> = NotificationRuleEngine.DEFAULT_GLOBAL_ALLOW_KEYWORDS.toMutableSet(),
        val apps: MutableMap<String, MutableAppState> = linkedMapOf(),
        val log: MutableList<NotifLogEntry> = mutableListOf(),
        var migratedLegacySms: Boolean = false,
        var nextLogId: Long = 1L
    )

    private val lock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cached: StoreState? = null

    private fun stateFile(context: Context): File =
        File(context.applicationContext.filesDir, STATE_FILE)

    private fun ensureLoaded(context: Context): StoreState {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            val appCtx = context.applicationContext
            val loaded = loadFromDisk(appCtx) ?: StoreState()

            // Sync permanently muted apps from SecureStorage (source of truth for PolicyEnforcer)
            val secureMuted = SecureStorage.getPackageSet(appCtx, SecureStorage.KEY_PERM_MUTED_NOTIF_APPS)
            if (secureMuted.isNotEmpty()) {
                loaded.permanentlyMutedApps.addAll(secureMuted)
            } else if (loaded.permanentlyMutedApps.isNotEmpty()) {
                SecureStorage.putPackageSet(appCtx, SecureStorage.KEY_PERM_MUTED_NOTIF_APPS, loaded.permanentlyMutedApps)
            }

            // One-time migration from legacy SmsFilter
            if (!loaded.migratedLegacySms) {
                migrateLegacySms(appCtx, loaded)
                loaded.migratedLegacySms = true
                schedulePersist(appCtx, snapshotJson(loaded))
            }

            pruneLogLocked(loaded, System.currentTimeMillis())
            cached = loaded
            return loaded
        }
    }

    private fun migrateLegacySms(context: Context, state: StoreState) {
        runCatching {
            val legacyMuted = SmsFilter.muted(context)
            val legacyAllowed = SmsFilter.allowed(context)
            val legacyAuto = SmsFilter.isAutoPromo(context)
            if (legacyMuted.isNotEmpty() || legacyAllowed.isNotEmpty() || !legacyAuto) {
                NotificationRuleEngine.MESSAGING_PACKAGES.forEach { pkg ->
                    val app = state.apps.getOrPut(pkg) { MutableAppState() }
                    app.mutedSenders.addAll(legacyMuted)
                    app.allowedSenders.addAll(legacyAllowed)
                    app.autoPromoEnabled = legacyAuto
                }
                Log.i(TAG, "Migrated legacy SmsFilter (${legacyMuted.size} muted, ${legacyAllowed.size} allowed).")
            }
        }
    }

    // ── Global controls ───────────────────────────────────────────────────────

    fun isMasterFilterEnabled(context: Context): Boolean = synchronized(lock) {
        ensureLoaded(context).masterFilterEnabled
    }

    fun setMasterFilterEnabled(context: Context, enabled: Boolean) = mutate(context) {
        it.masterFilterEnabled = enabled
    }

    fun isOtpSafetyShieldEnabled(context: Context): Boolean = synchronized(lock) {
        ensureLoaded(context).otpSafetyShieldEnabled
    }

    fun setOtpSafetyShieldEnabled(context: Context, enabled: Boolean) = mutate(context) {
        it.otpSafetyShieldEnabled = enabled
    }

    fun isAutoLearnEnabled(context: Context): Boolean = synchronized(lock) {
        ensureLoaded(context).autoLearnEnabled
    }

    fun setAutoLearnEnabled(context: Context, enabled: Boolean) = mutate(context) {
        it.autoLearnEnabled = enabled
    }

    // ── Whole-app permanent OS mute ───────────────────────────────────────────

    fun getPermanentlyMutedApps(context: Context): Set<String> = synchronized(lock) {
        ensureLoaded(context).permanentlyMutedApps.toSet()
    }

    fun isAppPermanentlyMuted(context: Context, packageName: String): Boolean = synchronized(lock) {
        packageName in ensureLoaded(context).permanentlyMutedApps
    }

    fun setAppPermanentlyMuted(context: Context, packageName: String, muted: Boolean): Boolean {
        if (muted && NotificationRuleEngine.isProtectedApp(packageName)) return false
        mutate(context) { st ->
            if (muted) st.permanentlyMutedApps.add(packageName) else st.permanentlyMutedApps.remove(packageName)
            SecureStorage.putPackageSet(context.applicationContext, SecureStorage.KEY_PERM_MUTED_NOTIF_APPS, st.permanentlyMutedApps)
        }
        PolicyEnforcer.applyPermanentNotificationMute(context.applicationContext, packageName, muted)
        return true
    }

    fun setMultipleAppsPermanentlyMuted(context: Context, packages: Collection<String>, muted: Boolean): Int {
        val targets = if (muted) packages.filterNot { NotificationRuleEngine.isProtectedApp(it) } else packages.toList()
        if (targets.isEmpty()) return 0
        mutate(context) { st ->
            if (muted) st.permanentlyMutedApps.addAll(targets) else st.permanentlyMutedApps.removeAll(targets.toSet())
            SecureStorage.putPackageSet(context.applicationContext, SecureStorage.KEY_PERM_MUTED_NOTIF_APPS, st.permanentlyMutedApps)
        }
        PolicyEnforcer.applyPermanentNotificationMutes(context.applicationContext, targets, muted)
        return targets.size
    }

    // ── Global & per-app keywords ─────────────────────────────────────────────

    fun getGlobalBlockKeywords(context: Context): Set<String> = synchronized(lock) {
        ensureLoaded(context).globalBlockKeywords.toSet()
    }

    fun getGlobalAllowKeywords(context: Context): Set<String> = synchronized(lock) {
        ensureLoaded(context).globalAllowKeywords.toSet()
    }

    fun addGlobalBlockKeyword(context: Context, kw: String) {
        val clean = kw.trim().lowercase()
        if (clean.length < 2) return
        mutate(context) {
            it.globalBlockKeywords.add(clean)
            it.globalAllowKeywords.remove(clean)
        }
    }

    fun removeGlobalBlockKeyword(context: Context, kw: String) {
        val clean = kw.trim().lowercase()
        mutate(context) { it.globalBlockKeywords.remove(clean) }
    }

    fun addGlobalAllowKeyword(context: Context, kw: String) {
        val clean = kw.trim().lowercase()
        if (clean.length < 2) return
        mutate(context) {
            it.globalAllowKeywords.add(clean)
            it.globalBlockKeywords.remove(clean)
        }
    }

    fun removeGlobalAllowKeyword(context: Context, kw: String) {
        val clean = kw.trim().lowercase()
        mutate(context) { it.globalAllowKeywords.remove(clean) }
    }

    fun resetGlobalKeywordsToDefaults(context: Context) = mutate(context) {
        it.globalBlockKeywords.clear()
        it.globalBlockKeywords.addAll(NotificationRuleEngine.DEFAULT_GLOBAL_BLOCK_KEYWORDS)
        it.globalAllowKeywords.clear()
        it.globalAllowKeywords.addAll(NotificationRuleEngine.DEFAULT_GLOBAL_ALLOW_KEYWORDS)
    }

    // ── Per-app rules & senders ───────────────────────────────────────────────

    fun isAppAutoPromoEnabled(context: Context, packageName: String): Boolean = synchronized(lock) {
        ensureLoaded(context).apps[packageName]?.autoPromoEnabled ?: true
    }

    fun setAppAutoPromoEnabled(context: Context, packageName: String, enabled: Boolean) = mutate(context) { st ->
        forAppGroup(st, packageName) { it.autoPromoEnabled = enabled }
    }

    fun getAppBlockKeywords(context: Context, packageName: String): Set<String> = synchronized(lock) {
        ensureLoaded(context).apps[packageName]?.blockKeywords?.toSet().orEmpty()
    }

    fun getAppAllowKeywords(context: Context, packageName: String): Set<String> = synchronized(lock) {
        ensureLoaded(context).apps[packageName]?.allowKeywords?.toSet().orEmpty()
    }

    fun addAppBlockKeyword(context: Context, packageName: String, kw: String) {
        val clean = kw.trim().lowercase()
        if (clean.length < 2) return
        mutate(context) { st ->
            forAppGroup(st, packageName) {
                it.blockKeywords.add(clean)
                it.allowKeywords.remove(clean)
            }
        }
    }

    fun removeAppBlockKeyword(context: Context, packageName: String, kw: String) {
        val clean = kw.trim().lowercase()
        mutate(context) { st -> forAppGroup(st, packageName) { it.blockKeywords.remove(clean) } }
    }

    fun addAppAllowKeyword(context: Context, packageName: String, kw: String) {
        val clean = kw.trim().lowercase()
        if (clean.length < 2) return
        mutate(context) { st ->
            forAppGroup(st, packageName) {
                it.allowKeywords.add(clean)
                it.blockKeywords.remove(clean)
            }
        }
    }

    fun removeAppAllowKeyword(context: Context, packageName: String, kw: String) {
        val clean = kw.trim().lowercase()
        mutate(context) { st -> forAppGroup(st, packageName) { it.allowKeywords.remove(clean) } }
    }

    /**
     * Explicit user choice for a sender inside an app:
     *  • allow = true  → "Always Allow" (unmutes, clears auto-learned promo status, protects sender)
     *  • allow = false → "Block Sender" (permanently mutes sender; OTP/Safety Shield still passes)
     */
    fun setSenderAllowed(context: Context, packageName: String, sender: String, allow: Boolean) {
        val k = NotificationRuleEngine.normalize(sender)
        if (k.isEmpty()) return
        mutate(context) { st ->
            forAppGroup(st, packageName) { app ->
                if (allow) {
                    app.mutedSenders.remove(k)
                    app.autoMutedSenders.remove(k)
                    app.promoHitCounts.remove(k)
                    app.allowedSenders.add(k)
                } else {
                    app.allowedSenders.remove(k)
                    app.mutedSenders.add(k)
                }
                val existing = app.seenSenders[k]
                if (existing == null) {
                    app.seenSenders[k] = SeenSender(
                        displayName = sender.trim(),
                        count = 0,
                        lastSample = "",
                        lastMs = System.currentTimeMillis(),
                        lastBlocked = !allow,
                        lastReason = if (allow) "Allowed by you" else "Muted by you"
                    )
                } else {
                    app.seenSenders[k] = existing.copy(
                        lastBlocked = !allow,
                        lastReason = if (allow) "Allowed by you" else "Muted by you"
                    )
                }
            }
        }
    }

    data class SenderUiItem(
        val key: String,
        val displayName: String,
        val count: Int,
        val sample: String,
        val lastMs: Long,
        val allowed: Boolean,
        val statusLabel: String
    )

    fun isSenderCurrentlyAllowed(
        context: Context,
        packageName: String,
        sender: String,
        sampleBody: String = ""
    ): Boolean = synchronized(lock) {
        val st = ensureLoaded(context)
        val app = st.apps[packageName] ?: MutableAppState()
        val k = NotificationRuleEngine.normalize(sender)
        if (k in app.allowedSenders) return true
        if (k in app.mutedSenders) return false
        if (st.autoLearnEnabled && k in app.autoMutedSenders) return false
        if (app.autoPromoEnabled) {
            val promo = NotificationRuleEngine.detectPromoReason(
                packageName = packageName,
                sender = sender,
                body = sampleBody,
                globalBlockKeywords = st.globalBlockKeywords
            )
            if (promo != null) return false
        }
        true
    }

    /**
     * Returns all known senders for an app (live seen senders + explicitly configured senders +
     * for Messaging apps, merged with SMS inbox senders via SmsFilter.senders()).
     */
    fun getSendersForApp(context: Context, packageName: String): List<SenderUiItem> {
        val smsSenders = if (NotificationRuleEngine.isMessagingApp(packageName)) {
            SmsFilter.senders(context)
        } else {
            emptyList()
        }

        return synchronized(lock) {
            val st = ensureLoaded(context)
            val app = st.apps[packageName] ?: MutableAppState()
            val merged = LinkedHashMap<String, SenderUiItem>()

            fun computeStatus(k: String, name: String, sample: String): Pair<Boolean, String> = when {
                k in app.allowedSenders -> true to "Always allowed"
                k in app.mutedSenders -> false to "Muted"
                st.autoLearnEnabled && k in app.autoMutedSenders -> false to "Auto-learned promo"
                app.autoPromoEnabled && NotificationRuleEngine.detectPromoReason(
                    packageName, name, sample, globalBlockKeywords = st.globalBlockKeywords
                ) != null -> false to "Auto-promo"
                else -> true to "Allowed"
            }

            // 1. Live seen senders
            app.seenSenders.forEach { (k, seen) ->
                val (allowed, label) = computeStatus(k, seen.displayName, seen.lastSample)
                merged[k] = SenderUiItem(k, seen.displayName, seen.count, seen.lastSample, seen.lastMs, allowed, label)
            }

            // 2. SMS inbox senders (if Messaging app)
            smsSenders.forEach { sms ->
                val k = NotificationRuleEngine.normalize(sms.name)
                val existing = merged[k]
                val (allowed, label) = computeStatus(k, sms.name, sms.sample)
                if (existing == null) {
                    merged[k] = SenderUiItem(k, sms.name, sms.count, sms.sample, sms.lastMs, allowed, label)
                } else {
                    merged[k] = existing.copy(
                        count = maxOf(existing.count, sms.count),
                        sample = existing.sample.ifEmpty { sms.sample },
                        lastMs = maxOf(existing.lastMs, sms.lastMs)
                    )
                }
            }

            // 3. Any muted/allowed/auto-muted sender not yet in seenSenders
            (app.mutedSenders + app.autoMutedSenders + app.allowedSenders).forEach { k ->
                if (k !in merged) {
                    val (allowed, label) = computeStatus(k, k, "")
                    merged[k] = SenderUiItem(k, k, 0, "", 0L, allowed, label)
                }
            }

            merged.values.sortedWith(
                compareByDescending<SenderUiItem> { it.lastMs }
                    .thenBy { it.displayName.lowercase() }
            )
        }
    }

    data class AppSummary(
        val permanentlyMuted: Boolean,
        val autoPromoEnabled: Boolean,
        val mutedSenderCount: Int,
        val autoMutedSenderCount: Int,
        val seenSenderCount: Int,
        val customKeywordCount: Int
    )

    fun getAppSummary(context: Context, packageName: String): AppSummary = synchronized(lock) {
        val st = ensureLoaded(context)
        val app = st.apps[packageName]
        AppSummary(
            permanentlyMuted = packageName in st.permanentlyMutedApps,
            autoPromoEnabled = app?.autoPromoEnabled ?: true,
            mutedSenderCount = app?.mutedSenders?.size ?: 0,
            autoMutedSenderCount = app?.autoMutedSenders?.size ?: 0,
            seenSenderCount = app?.seenSenders?.size ?: 0,
            customKeywordCount = (app?.blockKeywords?.size ?: 0) + (app?.allowKeywords?.size ?: 0)
        )
    }

    // ── Real-time Notification Interception & Auto-Learning ───────────────────

    fun processIncomingNotification(
        context: Context,
        packageName: String,
        appLabel: String,
        sender: String,
        body: String,
        subText: String = "",
        channelId: String = "",
        recordActivity: Boolean = true
    ): NotificationRuleEngine.Decision {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val st = ensureLoaded(context)
            val app = st.apps.getOrPut(packageName) { MutableAppState() }

            val globalPolicy = NotificationRuleEngine.GlobalPolicy(
                masterFilterEnabled = st.masterFilterEnabled,
                otpSafetyShieldEnabled = st.otpSafetyShieldEnabled,
                autoLearnEnabled = st.autoLearnEnabled,
                permanentlyMutedApps = st.permanentlyMutedApps.toSet(),
                globalBlockKeywords = st.globalBlockKeywords.toSet(),
                globalAllowKeywords = st.globalAllowKeywords.toSet()
            )
            val decision = NotificationRuleEngine.evaluate(
                NotificationRuleEngine.IncomingNotification(
                    packageName = packageName,
                    sender = sender,
                    body = body,
                    subText = subText,
                    channelId = channelId
                ),
                global = globalPolicy,
                app = app.toPolicy()
            )

            val normSender = NotificationRuleEngine.normalize(sender)

            // Self-optimizing auto-learner
            if (decision.block && decision.learnPromoSender && normSender.isNotEmpty() && normSender !in app.allowedSenders) {
                val hits = (app.promoHitCounts[normSender] ?: 0) + 1
                app.promoHitCounts[normSender] = hits
                if (hits >= NotificationRuleEngine.autoLearnThreshold(packageName)) {
                    forAppGroup(st, packageName) { target ->
                        if (normSender !in target.allowedSenders) {
                            target.autoMutedSenders.add(normSender)
                        }
                    }
                }
            }

            if (recordActivity) {
                // Record seen sender for per-app UI list
                if (normSender.isNotEmpty() && !NotificationRuleEngine.isGenericSummaryTitle(sender)) {
                    val prev = app.seenSenders[normSender]
                    val snippet = body.replace('\n', ' ').trim().take(110)
                    app.seenSenders[normSender] = SeenSender(
                        displayName = sender.trim().take(80),
                        count = (prev?.count ?: 0) + 1,
                        lastSample = snippet.ifEmpty { prev?.lastSample.orEmpty() },
                        lastMs = now,
                        lastBlocked = decision.block,
                        lastReason = decision.reason
                    )
                    pruneSeenSendersLocked(app)
                }

                // Append to 7-day rolling activity log (dedupe rapid identical notifications within 3s)
                val cleanBody = body.replace('\n', ' ').trim().take(180)
                val cleanSender = sender.trim().ifEmpty { appLabel }.take(80)
                val last = st.log.firstOrNull()
                val isRapidDup = last != null &&
                    last.packageName == packageName &&
                    last.sender == cleanSender &&
                    last.text == cleanBody &&
                    (now - last.timestampMs) < 3_000L

                if (!isRapidDup) {
                    st.log.add(
                        0,
                        NotifLogEntry(
                            id = st.nextLogId++,
                            timestampMs = now,
                            packageName = packageName,
                            appLabel = appLabel.ifBlank { packageName },
                            sender = cleanSender,
                            text = cleanBody,
                            blocked = decision.block,
                            reason = decision.reason
                        )
                    )
                    pruneLogLocked(st, now)
                }

                schedulePersist(context.applicationContext, snapshotJson(st))
            }

            return decision
        }
    }

    // ── 7-day Activity Log Queries ────────────────────────────────────────────

    fun getLog(context: Context, blockedOnly: Boolean? = null): List<NotifLogEntry> = synchronized(lock) {
        val st = ensureLoaded(context)
        pruneLogLocked(st, System.currentTimeMillis())
        when (blockedOnly) {
            true -> st.log.filter { it.blocked }
            false -> st.log.filter { !it.blocked }
            null -> st.log.toList()
        }
    }

    fun getBlockedCount7d(context: Context): Int = synchronized(lock) {
        val st = ensureLoaded(context)
        pruneLogLocked(st, System.currentTimeMillis())
        st.log.count { it.blocked }
    }

    fun clearLog(context: Context, blockedOnly: Boolean? = null) = mutate(context) { st ->
        when (blockedOnly) {
            true -> st.log.removeAll { it.blocked }
            false -> st.log.removeAll { !it.blocked }
            null -> st.log.clear()
        }
    }

    // ── Internals ─────────────────────────────────────────────────────────────

    /**
     * Messaging apps share sender/keyword preferences across SMS package variants so switching
     * default SMS apps never loses muted senders. All other apps update only their own config.
     */
    private fun forAppGroup(state: StoreState, packageName: String, block: (MutableAppState) -> Unit) {
        if (NotificationRuleEngine.isMessagingApp(packageName)) {
            val targets = (state.apps.keys.filter { NotificationRuleEngine.isMessagingApp(it) } + packageName).toSet()
            targets.forEach { pkg -> block(state.apps.getOrPut(pkg) { MutableAppState() }) }
        } else {
            block(state.apps.getOrPut(packageName) { MutableAppState() })
        }
    }

    private fun pruneLogLocked(state: StoreState, now: Long) {
        val cutoff = now - LOG_RETENTION_MS
        state.log.removeAll { it.timestampMs < cutoff }
        while (state.log.size > MAX_LOG_ENTRIES) {
            state.log.removeAt(state.log.lastIndex)
        }
    }

    private fun pruneSeenSendersLocked(app: MutableAppState) {
        if (app.seenSenders.size <= MAX_SENDERS_PER_APP) return
        val keep = app.seenSenders.entries
            .sortedByDescending { it.value.lastMs }
            .take(MAX_SENDERS_PER_APP)
            .associate { it.key to it.value }
        app.seenSenders.clear()
        app.seenSenders.putAll(keep)
    }

    private fun mutate(context: Context, block: (StoreState) -> Unit) {
        val json: String
        synchronized(lock) {
            val st = ensureLoaded(context)
            block(st)
            json = snapshotJson(st)
        }
        schedulePersist(context.applicationContext, json)
    }

    private fun schedulePersist(appCtx: Context, json: String) {
        ioExecutor.execute {
            runCatching {
                val target = stateFile(appCtx)
                val tmp = File(appCtx.filesDir, "$STATE_FILE.tmp")
                tmp.writeText(json)
                if (!tmp.renameTo(target)) {
                    target.writeText(json)
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "Failed persisting notification control state: ${it.message}") }
        }
    }

    private fun snapshotJson(st: StoreState): String {
        val root = JSONObject()
        root.put("masterFilterEnabled", st.masterFilterEnabled)
        root.put("otpSafetyShieldEnabled", st.otpSafetyShieldEnabled)
        root.put("autoLearnEnabled", st.autoLearnEnabled)
        root.put("migratedLegacySms", st.migratedLegacySms)
        root.put("nextLogId", st.nextLogId)
        root.put("permanentlyMutedApps", JSONArray(st.permanentlyMutedApps.toList()))
        root.put("globalBlockKeywords", JSONArray(st.globalBlockKeywords.toList()))
        root.put("globalAllowKeywords", JSONArray(st.globalAllowKeywords.toList()))

        val appsObj = JSONObject()
        st.apps.forEach { (pkg, app) ->
            val a = JSONObject()
            a.put("autoPromoEnabled", app.autoPromoEnabled)
            a.put("mutedSenders", JSONArray(app.mutedSenders.toList()))
            a.put("allowedSenders", JSONArray(app.allowedSenders.toList()))
            a.put("autoMutedSenders", JSONArray(app.autoMutedSenders.toList()))
            a.put("blockKeywords", JSONArray(app.blockKeywords.toList()))
            a.put("allowKeywords", JSONArray(app.allowKeywords.toList()))

            val hits = JSONObject()
            app.promoHitCounts.forEach { (k, v) -> hits.put(k, v) }
            a.put("promoHitCounts", hits)

            val seenObj = JSONObject()
            app.seenSenders.forEach { (k, s) ->
                seenObj.put(
                    k,
                    JSONObject()
                        .put("d", s.displayName)
                        .put("c", s.count)
                        .put("s", s.lastSample)
                        .put("t", s.lastMs)
                        .put("b", s.lastBlocked)
                        .put("r", s.lastReason)
                )
            }
            a.put("seenSenders", seenObj)
            appsObj.put(pkg, a)
        }
        root.put("apps", appsObj)

        val logArr = JSONArray()
        st.log.forEach { e ->
            logArr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("t", e.timestampMs)
                    .put("p", e.packageName)
                    .put("a", e.appLabel)
                    .put("s", e.sender)
                    .put("x", e.text)
                    .put("b", e.blocked)
                    .put("r", e.reason)
            )
        }
        root.put("log", logArr)
        return root.toString()
    }

    private fun loadFromDisk(appCtx: Context): StoreState? {
        val file = stateFile(appCtx)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val st = StoreState(
                masterFilterEnabled = root.optBoolean("masterFilterEnabled", true),
                otpSafetyShieldEnabled = root.optBoolean("otpSafetyShieldEnabled", true),
                autoLearnEnabled = root.optBoolean("autoLearnEnabled", true),
                migratedLegacySms = root.optBoolean("migratedLegacySms", false),
                nextLogId = root.optLong("nextLogId", 1L)
            )
            st.permanentlyMutedApps.clear()
            root.optJSONArray("permanentlyMutedApps")?.toStringList()?.let { st.permanentlyMutedApps.addAll(it) }

            if (root.has("globalBlockKeywords")) {
                st.globalBlockKeywords.clear()
                root.optJSONArray("globalBlockKeywords")?.toStringList()?.let { st.globalBlockKeywords.addAll(it) }
            }
            if (root.has("globalAllowKeywords")) {
                st.globalAllowKeywords.clear()
                root.optJSONArray("globalAllowKeywords")?.toStringList()?.let { st.globalAllowKeywords.addAll(it) }
            }

            val appsObj = root.optJSONObject("apps")
            if (appsObj != null) {
                val keys = appsObj.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    val a = appsObj.optJSONObject(pkg) ?: continue
                    val app = MutableAppState(autoPromoEnabled = a.optBoolean("autoPromoEnabled", true))
                    a.optJSONArray("mutedSenders")?.toStringList()?.let { app.mutedSenders.addAll(it) }
                    a.optJSONArray("allowedSenders")?.toStringList()?.let { app.allowedSenders.addAll(it) }
                    a.optJSONArray("autoMutedSenders")?.toStringList()?.let { app.autoMutedSenders.addAll(it) }
                    a.optJSONArray("blockKeywords")?.toStringList()?.let { app.blockKeywords.addAll(it) }
                    a.optJSONArray("allowKeywords")?.toStringList()?.let { app.allowKeywords.addAll(it) }

                    val hits = a.optJSONObject("promoHitCounts")
                    if (hits != null) {
                        val hk = hits.keys()
                        while (hk.hasNext()) {
                            val k = hk.next()
                            app.promoHitCounts[k] = hits.optInt(k, 0)
                        }
                    }

                    val seenObj = a.optJSONObject("seenSenders")
                    if (seenObj != null) {
                        val sk = seenObj.keys()
                        while (sk.hasNext()) {
                            val k = sk.next()
                            val s = seenObj.optJSONObject(k) ?: continue
                            app.seenSenders[k] = SeenSender(
                                displayName = s.optString("d", k),
                                count = s.optInt("c", 0),
                                lastSample = s.optString("s", ""),
                                lastMs = s.optLong("t", 0L),
                                lastBlocked = s.optBoolean("b", false),
                                lastReason = s.optString("r", "")
                            )
                        }
                    }
                    st.apps[pkg] = app
                }
            }

            val logArr = root.optJSONArray("log")
            if (logArr != null) {
                for (i in 0 until logArr.length()) {
                    val e = logArr.optJSONObject(i) ?: continue
                    st.log.add(
                        NotifLogEntry(
                            id = e.optLong("id", i.toLong() + 1L),
                            timestampMs = e.optLong("t", 0L),
                            packageName = e.optString("p", ""),
                            appLabel = e.optString("a", ""),
                            sender = e.optString("s", ""),
                            text = e.optString("x", ""),
                            blocked = e.optBoolean("b", false),
                            reason = e.optString("r", "")
                        )
                    )
                }
            }
            st
        }.onFailure {
            Log.w(TAG, "Failed loading notification control state (starting fresh): ${it.message}")
        }.getOrNull()
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).mapNotNull { optString(it, null) }.filter { it.isNotEmpty() }
}
