package se.constructions.castmote.resolver

import java.net.URI

/** Pages that are cast as a live web page (DashCast receiver) instead of being resolved to a stream. */
object WebPageUrl {

    /** Sportkul's TV scoreboard (`/tv` or `/tv/<code>`), on the live site or a Pages preview. */
    fun isKnownWebPage(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val sportkul = host == "sportkul.pages.dev" || host.endsWith(".sportkul.pages.dev")
        val path = uri.path.orEmpty()
        return sportkul && (path == "/tv" || path.startsWith("/tv/"))
    }

    fun isHttp(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
}
