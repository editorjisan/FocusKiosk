package com.focuskiosk.shield

import java.net.URLDecoder

/**
 * PureGuardEngine
 * ───────────────
 * 24/7 embedded adult-content, explicit-search, and URL protection engine for FocusKiosk.
 * Pure Kotlin (zero Android framework dependencies) so it can be thoroughly unit-tested
 * and executed in < 2ms on every Accessibility event or URL/search check.
 */
object PureGuardEngine {

    enum class MatchKind {
        NONE,
        ADULT_DOMAIN,
        EXPLICIT_SEARCH,
        EXPLICIT_SUBREDDIT
    }

    data class DetectionResult(
        val blocked: Boolean,
        val kind: MatchKind = MatchKind.NONE,
        val reason: String = ""
    ) {
        companion object {
            val SAFE = DetectionResult(false)
        }
    }

    /**
     * Core adult / pornographic / cam / hentai / leak domains blocked 24/7 across:
     *  - Browser Managed Enterprise URLBlocklist
     *  - Deep-link persistent preferred activity
     *  - Real-time Accessibility URL & page scanner
     */
    val ADULT_DOMAINS: List<String> = listOf(
        "pornhub.com", "pornhub.org", "xvideos.com", "xvideos2.com", "xvideos3.com",
        "xnxx.com", "xnxx2.com", "xnxx3.com", "xhamster.com", "xhamster2.com", "xhamster42.desi",
        "redtube.com", "youporn.com", "tube8.com", "spankbang.com", "eporner.com",
        "beeg.com", "hqporner.com", "tnaflix.com", "youjizz.com", "drtuber.com",
        "thumbzilla.com", "sxyprn.com", "daftsex.com", "ixxx.com", "txxx.com",
        "motherless.com", "thisvid.com", "heavy-r.com", "porntrex.com", "pornone.com",
        "porn.com", "pornhd.com", "porntube.com", "porn300.com", "pornzog.com",
        "sex.com", "xozilla.com", "vporn.com", "sunporno.com", "nuvid.com",
        "fapello.com", "coomer.su", "coomer.party", "kemono.su", "simpcity.su",
        "erome.com", "redgifs.com", "scrolller.com", "imagefap.com", "motherless.com",
        "onlyfans.com", "fansly.com", "manyvids.com", "clips4sale.com", "loyalfans.com", "ganknow.com",
        "chaturbate.com", "stripchat.com", "bongacams.com", "cam4.com", "livejasmin.com",
        "myfreecams.com", "camsoda.com", "flirt4free.com", "imlive.com", "xlovecam.com",
        "brazzers.com", "bangbros.com", "realitykings.com", "naughtyamerica.com",
        "blacked.com", "tushy.com", "vixen.com", "evilangel.com", "kink.com",
        "nhentai.net", "hanime.tv", "hentaihaven.xxx", "e-hentai.org", "exhentai.org",
        "rule34.xxx", "rule34.paheal.net", "gelbooru.com", "danbooru.donmai.us",
        "fakku.net", "tsumino.com", "hitomi.la", "hentaifox.com", "luscious.net",
        "missav.com", "missav.ws", "javhd.com", "javguru.com", "jable.tv", "vjav.com",
        "literotica.com", "asstr.org", "nifty.org",
        "choti.info", "banglachoti.com", "banglachotigolpo.com", "desipapa.com",
        "fsiblog.com", "indianpornvideos.com", "desixnxx.com", "desixnxx2.com",
        "masahub.com", "masahub.net", "sexvid.xxx", "fuq.com", "fux.com",
        "gotporn.com", "4tube.com", "empflix.com", "keezmovies.com", "xtube.com",
        "buaya.fun", "vidoyi.de", "uc-share.com", "drive.ucweb.com"
    ).distinct()

    /** Enterprise Chrome/Edge/Brave URLBlocklist patterns (always active 24/7). */
    val ADULT_URL_PATTERNS: Array<String> = buildList {
        for (d in ADULT_DOMAINS) {
            add("*://*.$d/*")
            add("*://$d/*")
        }
        // Block explicit TLDs globally in managed browsers
        add("*://*.xxx/*")
        add("*://*.porn/*")
        add("*://*.sex/*")
        add("*://*.adult/*")
        add("*://*.cam/*")
    }.toTypedArray()

    /** Hosts registered for deep-link interception via BlockedUrlActivity. */
    val ADULT_DEEP_LINK_HOSTS: List<String> = ADULT_DOMAINS.flatMap { listOf(it, "www.$it") }

    /**
     * Explicit single-word tokens (matched with word boundaries after normalization).
     * Carefully curated to avoid false positives on normal work/editing/coding/news text.
     */
    private val EXPLICIT_TOKENS: Set<String> = setOf(
        "porn", "porno", "pornhub", "pornography", "pornstar", "pornstars",
        "xvideos", "xnxx", "xhamster", "redtube", "youporn", "spankbang", "eporner",
        "tube8", "youjizz", "hqporner", "tnaflix", "porntrex", "daftsex", "sxyprn",
        "brazzers", "bangbros", "naughtyamerica", "onlyfans", "fansly", "fapello", "ganknow",
        "chaturbate", "stripchat", "bongacams", "livejasmin", "myfreecams", "camsoda",
        "camgirl", "camgirls", "camwhore", "erome", "redgifs", "coomer", "simpcity",
        "xxx", "nsfw", "hentai", "nhentai", "hanime", "rule34", "ecchi", "ahegao",
        "javhd", "missav", "jable",
        "milf", "gilf", "dilf", "pawg", "bbw", "bdsm", "femdom", "cuckold", "gangbang",
        "threesome", "foursome", "orgy", "bukkake", "creampie", "cumshot", "facial",
        "blowjob", "handjob", "footjob", "titjob", "boobjob", "rimjob", "deepthroat",
        "doggystyle", "cowgirl", "reversecowgirl", "missionary", "scissoring", "fisting",
        "dildo", "vibrator", "fleshlight", "buttplug", "strapon",
        "masturbate", "masturbation", "masturbating", "fap", "fapping", "nofap",
        "jerkoff", "jackoff", "wank", "wanking", "horny", "orgasm", "cumming",
        "pussy", "vagina", "clitoris", "boobs", "tits", "titties", "nipples", "areola",
        "cock", "dick", "penis", "ballsack", "asshole", "butthole", "anal", "sodomy",
        "slut", "whore", "skank", "milfs", "nudes", "nude", "naked", "topless", "upskirt",
        "voyeur", "incest", "stepmom", "stepsis", "stepsister", "stepdaughter",
        "erotica", "erotic", "softcore", "hardcore", "amateurporn", "teenporn",
        "escort", "escorts", "prostitute", "callgirl", "callgirls", "playboy",
        // Bangla / Banglish / South Asian explicit terms
        "choti", "chotigolpo", "banglachoti", "chuda", "chudi", "chudachudi", "chodachudi",
        "choda", "chudte", "chudai", "chodon", "magi", "beshya", "khanki", "rendi",
        "tharki", "bhabhi", "savitabhabhi", "desimms", "desisex", "desiporn",
        "banglasex", "banglaporn", "banglaxxx", "kolkatasex", "indiansex", "indianporn",
        "hindisex", "pakistanisex", "bluefilm", "bfvideo", "sexvideo", "sexvideos",
        "hotvideo", "hotvideos", "sexyvideo", "sexyvideos", "nangta", "lengta",
        "dudh", "gudon", "voda", "bara", "dhon", "nunu", "malout", "hastamoithun",
        "buaya", "vidoyi"
    )

    /**
     * Multi-word explicit search phrases (matched as substrings on space-normalized text).
     */
    private val EXPLICIT_PHRASES: List<String> = listOf(
        "sex video", "sex videos", "sexy video", "sexy videos", "hot sex", "real sex",
        "full sex", "hard sex", "rough sex", "anal sex", "oral sex", "group sex",
        "girl sex", "girls sex", "teen sex", "desi sex", "indian sex", "bangla sex",
        "pakistani sex", "arabic sex", "japanese sex", "korean sex", "russian sex",
        "blue film", "bf video", "x video", "xx video", "xxx video", "xxx movie",
        "adult video", "adult videos", "adult movie", "adult movies", "adult site", "adult sites",
        "18+ video", "18+ movie", "18+ web series", "ullu web series", "kooku web series",
        "naked girl", "naked girls", "naked woman", "naked women", "nude girl", "nude girls",
        "nude photo", "nude photos", "nude pic", "nude pics", "nude video", "nude leak",
        "leaked video", "leaked mms", "viral mms", "desi mms", "college mms", "couple mms",
        "onlyfans leak", "onlyfans leaks", "onlyfans free",
        "big boobs", "big tits", "big ass", "hot girl nude", "hot girls naked",
        "strip tease", "striptease", "lap dance", "webcam girl", "live sex", "sex chat",
        "video call sex", "phone sex", "cyber sex", "sex story", "sex stories",
        "bangla choti", "choti golpo", "panu golpo", "panu video", "pono video",
        "savita bhabhi", "hot bhabhi", "sexy bhabhi", "desi bhabhi", "aunty sex",
        "step mom", "step sis", "step sister", "step daughter",
        "watch porn", "free porn", "hd porn", "best porn", "top porn",
        "hentai video", "anime porn", "cartoon porn", "3d porn"
    )

    /**
     * Explicit Bangla Unicode keywords & phrases.
     */
    private val BANGLA_EXPLICIT_TERMS: List<String> = listOf(
        "পর্ন", "পর্নহাব", "পর্নোগ্রাফি", "সেক্স ভিডিও", "সেক্সি ভিডিও", "ব্লু ফিল্ম",
        "বাংলা চটি", "চটি গল্প", "চোদাচুদি", "চোদা", "চুদাচুদি", "চুদা",
        "নগ্ন ভিডিও", "উলঙ্গ মেয়ে", "ন্যাংটা", "হস্তমৈথুন", "যৌন ভিডিও",
        "হট ভিডিও", "পানু ভিডিও", "পানু গল্প", "এক্সভিডিও"
    )

    /**
     * Safe context phrases that should NOT trigger false positives on news/work/medical/education pages.
     */
    private val SAFE_CONTEXT_OVERRIDES: List<String> = listOf(
        "porn addiction", "quit porn", "stop porn", "anti porn", "porn blocker",
        "pureguard", "focuskiosk", "focus kiosk", "breast cancer", "prostate cancer",
        "sexual harassment", "sexual assault", "sex education", "biological sex"
    )

    private val QUERY_PARAM_REGEX = Regex(
        """(?:[?&](?:q|query|search_query|p|text|wd|k|s|keyword|keywords|search)=)([^&#]+)""",
        RegexOption.IGNORE_CASE
    )

    private val SUBREDDIT_REGEX = Regex(
        """\br/(nsfw|gonewild|porn|realgirls|nsfw_gif|nsfw_gifs|hentai|rule34|boobs|ass|milf|onlyfans|desi|indianbabes|tiktoknsfw|leaked)[a-z0-9_]*\b""",
        RegexOption.IGNORE_CASE
    )

    private val DOMAIN_EXTRACT_REGEX = Regex(
        """(?:https?://)?(?:www\.)?([a-z0-9-]+(?:\.[a-z0-9-]+)+)""",
        RegexOption.IGNORE_CASE
    )

    private val TOKEN_SPLIT_REGEX = Regex("""[^a-z0-9+]+""")

    private val ADULT_DOMAIN_SET: Set<String> = ADULT_DOMAINS.toHashSet()

    /**
     * Inspects any URL, address bar text, search input, or visible screen text.
     * Returns [DetectionResult.SAFE] if clean, or a blocked result with kind & reason.
     */
    fun inspect(rawInput: String?): DetectionResult {
        if (rawInput.isNullOrBlank()) return DetectionResult.SAFE
        val trimmed = rawInput.trim()
        if (trimmed.length < 3) return DetectionResult.SAFE

        val lower = trimmed.lowercase()

        // 0. Never false-positive on recovery / blocker / medical-safety phrases
        for (safe in SAFE_CONTEXT_OVERRIDES) {
            if (lower.contains(safe)) return DetectionResult.SAFE
        }

        // 1. Check explicit Bangla Unicode terms directly
        for (term in BANGLA_EXPLICIT_TERMS) {
            if (trimmed.contains(term)) {
                return DetectionResult(true, MatchKind.EXPLICIT_SEARCH, "bangla:$term")
            }
        }

        // 2. Check NSFW subreddits (r/nsfw, r/gonewild, etc.)
        val subMatch = SUBREDDIT_REGEX.find(lower)
        if (subMatch != null) {
            return DetectionResult(true, MatchKind.EXPLICIT_SUBREDDIT, subMatch.value)
        }

        // 3. Check adult domains directly (handles full URLs and bare hostnames)
        for (match in DOMAIN_EXTRACT_REGEX.findAll(lower)) {
            val host = match.groupValues[1].trimEnd('.')
            if (isAdultHost(host)) {
                return DetectionResult(true, MatchKind.ADULT_DOMAIN, host)
            }
        }

        // 4. Extract & decode search query parameters if this looks like a URL
        val candidates = mutableListOf<String>()
        for (qMatch in QUERY_PARAM_REGEX.findAll(trimmed)) {
            val decoded = safeUrlDecode(qMatch.groupValues[1])
            if (decoded.isNotBlank()) candidates.add(decoded)
        }
        // Also inspect decoded full string (for plain search boxes, page titles, URL paths)
        candidates.add(safeUrlDecode(trimmed))

        for (candidate in candidates) {
            val hit = inspectSearchText(candidate)
            if (hit.blocked) return hit
        }

        return DetectionResult.SAFE
    }

    fun isAdultHost(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h in ADULT_DOMAIN_SET) return true
        if (h.endsWith(".xxx") || h.endsWith(".porn") || h.endsWith(".sex") || h.endsWith(".adult")) {
            return true
        }
        // Subdomain match: e.g. m.pornhub.com, fr.xvideos.com
        var dot = h.indexOf('.')
        while (dot != -1 && dot < h.length - 1) {
            val parent = h.substring(dot + 1)
            if (parent in ADULT_DOMAIN_SET) return true
            dot = h.indexOf('.', dot + 1)
        }
        return false
    }

    private fun inspectSearchText(text: String): DetectionResult {
        val lower = text.lowercase()

        // Normalize common leetspeak / separator obfuscation
        val deLeet = lower
            .replace('0', 'o')
            .replace('1', 'i')
            .replace('3', 'e')
            .replace('4', 'a')
            .replace('5', 's')
            .replace('@', 'a')
            .replace('$', 's')
            .replace('*', 'o')

        val normalizedSpace = lower.replace(Regex("""[_\-./+?&=%]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        val deLeetSpace = deLeet.replace(Regex("""[_\-./+?&=%]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        // Check multi-word explicit phrases first (with word-boundary awareness)
        for (phrase in EXPLICIT_PHRASES) {
            if (containsWholePhrase(normalizedSpace, phrase) || containsWholePhrase(deLeetSpace, phrase)) {
                return DetectionResult(true, MatchKind.EXPLICIT_SEARCH, "phrase:$phrase")
            }
        }

        // Check exact single-word explicit tokens
        val tokens = TOKEN_SPLIT_REGEX.split(normalizedSpace)
        for (tok in tokens) {
            if (tok.length >= 3 && tok in EXPLICIT_TOKENS) {
                return DetectionResult(true, MatchKind.EXPLICIT_SEARCH, "token:$tok")
            }
        }

        // Check de-leeted tokens (catches p0rn, s3xvideo, xvid3os, h3ntai, etc.)
        val leetTokens = TOKEN_SPLIT_REGEX.split(deLeetSpace)
        for (tok in leetTokens) {
            if (tok.length >= 4 && tok in EXPLICIT_TOKENS) {
                return DetectionResult(true, MatchKind.EXPLICIT_SEARCH, "obf:$tok")
            }
        }

        return DetectionResult.SAFE
    }

    private fun containsWholePhrase(haystack: String, phrase: String): Boolean {
        val idx = haystack.indexOf(phrase)
        if (idx < 0) return false
        val beforeOk = idx == 0 || !haystack[idx - 1].isLetterOrDigit()
        val end = idx + phrase.length
        val afterOk = end == haystack.length || !haystack[end].isLetterOrDigit()
        return beforeOk && afterOk
    }

    private fun safeUrlDecode(input: String): String {
        return runCatching {
            URLDecoder.decode(input.replace("+", " "), "UTF-8")
        }.getOrElse { input }
    }
}
