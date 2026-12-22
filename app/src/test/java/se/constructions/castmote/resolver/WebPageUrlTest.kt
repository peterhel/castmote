package se.constructions.castmote.resolver

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPageUrlTest {

    @Test fun recognisesSportkulTvBoards() {
        assertTrue(WebPageUrl.isKnownWebPage("https://sportkul.pages.dev/tv/ABC234"))
        assertTrue(WebPageUrl.isKnownWebPage("https://sportkul.pages.dev/tv"))
        assertTrue(WebPageUrl.isKnownWebPage("https://preview.sportkul.pages.dev/tv/ABC234"))
    }

    @Test fun ignoresOtherPages() {
        assertFalse(WebPageUrl.isKnownWebPage("https://sportkul.pages.dev/"))
        assertFalse(WebPageUrl.isKnownWebPage("https://www.svtplay.se/video/KrQQWVn"))
        assertFalse(WebPageUrl.isKnownWebPage("https://evil.example/sportkul.pages.dev/tv"))
        assertFalse(WebPageUrl.isKnownWebPage("not a url"))
    }

    @Test fun anyHttpPageCanBeShown() {
        assertTrue(WebPageUrl.isHttp("https://example.org/page"))
        assertTrue(WebPageUrl.isHttp("http://192.168.4.10:8080/"))
        assertFalse(WebPageUrl.isHttp("castmote://x"))
        assertFalse(WebPageUrl.isHttp("file:///sdcard/x.html"))
    }
}
