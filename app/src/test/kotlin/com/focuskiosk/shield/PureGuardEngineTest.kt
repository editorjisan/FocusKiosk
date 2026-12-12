package com.focuskiosk.shield

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PureGuardEngineTest {

    @Test
    fun blocksDirectAdultDomainsAndSubdomains() {
        assertTrue(PureGuardEngine.inspect("https://www.pornhub.com/view_video.php?viewkey=123").blocked)
        assertTrue(PureGuardEngine.inspect("m.xvideos.com/video123").blocked)
        assertTrue(PureGuardEngine.inspect("xnxx.com").blocked)
        assertTrue(PureGuardEngine.inspect("https://chaturbate.com/room").blocked)
        assertTrue(PureGuardEngine.inspect("https://nhentai.net/g/12345").blocked)
        assertTrue(PureGuardEngine.inspect("https://example.xxx/watch").blocked)
    }

    @Test
    fun blocksSearchEngineExplicitQueries() {
        assertTrue(PureGuardEngine.inspect("https://www.google.com/search?q=free+porn+videos").blocked)
        assertTrue(PureGuardEngine.inspect("https://www.google.com/search?q=bangla+choti+golpo").blocked)
        assertTrue(PureGuardEngine.inspect("https://www.youtube.com/results?search_query=hot+sex+video").blocked)
        assertTrue(PureGuardEngine.inspect("https://duckduckgo.com/?q=onlyfans+leak").blocked)
        assertTrue(PureGuardEngine.inspect("https://www.bing.com/search?q=p0rn+hd").blocked)
    }

    @Test
    fun blocksPlainTextAndBanglaExplicitSearches() {
        assertTrue(PureGuardEngine.inspect("xnxx video").blocked)
        assertTrue(PureGuardEngine.inspect("naked girls").blocked)
        assertTrue(PureGuardEngine.inspect("বাংলা চটি গল্প").blocked)
        assertTrue(PureGuardEngine.inspect("সেক্স ভিডিও").blocked)
        assertTrue(PureGuardEngine.inspect("r/nsfw").blocked)
        assertTrue(PureGuardEngine.inspect("r/gonewild").blocked)
    }

    @Test
    fun allowsNormalWorkEditingAndNewsContent() {
        assertFalse(PureGuardEngine.inspect("https://www.youtube.com/watch?v=dQw4w9WgXcQ").blocked)
        assertFalse(PureGuardEngine.inspect("DaVinci Resolve Sony S-Log3 CST Rec.709 tutorial").blocked)
        assertFalse(PureGuardEngine.inspect("Premiere Pro color grading workflow").blocked)
        assertFalse(PureGuardEngine.inspect("Essex real estate market update 2026").blocked)
        assertFalse(PureGuardEngine.inspect("Classic film look analytics dashboard").blocked)
        assertFalse(PureGuardEngine.inspect("https://editorjisan.com").blocked)
        assertFalse(PureGuardEngine.inspect("how to quit porn addiction recovery guide").blocked)
        assertFalse(PureGuardEngine.inspect("breast cancer awareness month").blocked)
    }
}
