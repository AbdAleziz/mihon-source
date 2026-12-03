package eu.kanade.tachiyomi.ui.webview

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Aggressive ad blocker for the in-app browser: blocks requests to known ad / popup / tracking
 * hosts, blocks third-party requests that look like ads, and hides common ad containers.
 */
object AdBlocker {

    private var hosts: Set<String>? = null

    private val adUrlPattern = Regex(
        "(^|[/._?=&-])(ads?|adserver|adservice|adsbygoogle|adframe|popunder|popads?|pop-?up|banners?|" +
            "sponsor(ed)?|syndication|doubleclick|prebid|vast)([/._?=&-]|$)",
        RegexOption.IGNORE_CASE,
    )

    private val cosmeticCss = listOf(
        "ins.adsbygoogle", "[id^=\"google_ads\"]", "[id^=\"div-gpt-ad\"]", "iframe[id^=\"aswift\"]",
        "iframe[src*=\"doubleclick\"]", "iframe[src*=\"googlesyndication\"]", "iframe[src*=\"/ads/\"]",
        "a[href*=\"popunder\"]", "[class*=\"adsbygoogle\"]", "[class~=\"ads\"]", "[class~=\"advert\"]",
        "[class~=\"advertisement\"]", "[class*=\"ad-banner\"]", "[class*=\"banner-ad\"]",
        "[id*=\"banner-ad\"]", "[id*=\"ad-banner\"]", "[id^=\"ads-\"]", "[id^=\"ad-\"]", ".ads", "#ads",
    ).joinToString(",") + "{display:none!important;visibility:hidden!important;height:0!important}"

    val cosmeticScript: String = """
        (function() {
          if (window.__adBlockCss) return;
          window.__adBlockCss = true;
          var st = document.createElement('style');
          st.textContent = '${cosmeticCss.replace("'", "\\'")}';
          (document.head || document.documentElement).appendChild(st);
        })();
    """.trimIndent()

    private fun loadHosts(context: Context): Set<String> {
        hosts?.let { return it }
        val loaded = try {
            context.applicationContext.assets.open("adblock_hosts.txt").bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
            }
        } catch (_: Exception) {
            emptySet()
        }
        hosts = loaded
        return loaded
    }

    fun isSameSite(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        val x = a.removePrefix("www.")
        val y = b.removePrefix("www.")
        if (x == y || x.endsWith(".$y") || y.endsWith(".$x")) return true
        return x.split('.').takeLast(2) == y.split('.').takeLast(2)
    }

    private fun isAdHost(context: Context, host: String): Boolean {
        val list = loadHosts(context)
        var current = host.lowercase()
        while (current.contains('.')) {
            if (current in list) return true
            current = current.substringAfter('.')
        }
        return false
    }

    /** Whether a request for [url] made by a page on [pageHost] should be blocked. */
    fun shouldBlock(context: Context, url: String, host: String?, pageHost: String?): Boolean {
        if (host.isNullOrEmpty() || !url.startsWith("http")) return false
        if (isSameSite(host, pageHost)) return false
        return isAdHost(context, host) || adUrlPattern.containsMatchIn(url)
    }

    fun blockedResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
