package eu.kanade.tachiyomi.ui.webview

import android.content.Context
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.WebPageLink
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toWebViewHeaders
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.domain.manga.model.toDomainManga
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.net.URI

@AssistedInject
class WebViewViewModel(
    @Assisted val sourceId: Long?,
    private val sourceManager: SourceManager,
    private val network: NetworkHelper,
    private val getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId,
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga,
    private val networkToLocalManga: NetworkToLocalManga,
    private val updateManga: UpdateManga,
) : ViewModel() {

    data class ImportResult(val added: Int, val skipped: Int, val sourceFound: Boolean = true)

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(sourceId: Long?): WebViewViewModel
    }

    /** Null until the source it belongs to has been resolved. */
    val headers: StateFlow<Map<String, String>?>
        field = MutableStateFlow<Map<String, String>?>(null)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val source = sourceId?.let { sourceManager.get(it) as? HttpSource }
            headers.value = try {
                source?.headers?.toWebViewHeaders().orEmpty()
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to build headers" }
                emptyMap()
            }
        }
    }

    fun shareWebpage(context: Context, url: String) {
        try {
            context.startActivity(url.toUri().toShareIntent(context, type = "text/plain"))
        } catch (e: Exception) {
            context.toast(e.message)
        }
    }

    fun openInBrowser(context: Context, url: String) {
        context.openInBrowser(url, forceDefaultBrowser = true)
    }

    fun clearCookies(url: String) {
        url.toHttpUrlOrNull()?.let {
            val cleared = network.cookieJar.remove(it)
            logcat { "Cleared $cleared cookies for: $url" }
        }
    }

    fun defaultUserAgentProvider() = network.defaultUserAgentProvider()

    /**
     * Adds the given page entries to the library. Entries already in the library (same source + url,
     * or same title) and repeated entries inside [links] are skipped, so nothing is ever duplicated.
     */
    suspend fun importFavorites(
        links: List<WebPageLink>,
        pageHost: String?,
    ): ImportResult = withContext(Dispatchers.IO) {
        val source = sourceId ?: findSourceId(pageHost)
            ?: return@withContext ImportResult(0, links.size, sourceFound = false)
        val seenUrls = HashSet<String>()
        val seenTitles = HashSet<String>()
        var added = 0
        var skipped = 0

        for (link in links) {
            val url = link.url.toRelativeUrl()
            if (url == null || !seenUrls.add(url)) {
                skipped++
                continue
            }
            val title = link.title.ifBlank { url.trimEnd('/').substringAfterLast('/').replace('-', ' ') }
            if (title.isBlank() || !seenTitles.add(title.lowercase())) {
                skipped++
                continue
            }

            try {
                val existing = getMangaByUrlAndSourceId.await(url, source)
                if (existing?.favorite == true) {
                    skipped++
                    continue
                }

                val candidate = existing ?: newManga(source, url, title)
                if (getDuplicateLibraryManga(candidate).isNotEmpty()) {
                    skipped++
                    continue
                }

                val local = existing ?: networkToLocalManga(candidate)
                if (updateManga.awaitUpdateFavorite(local.id, true)) added++ else skipped++
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to import ${link.url}" }
                skipped++
            }
        }
        ImportResult(added, skipped)
    }

    /** When the browser was not opened from a source, finds the installed source that owns this site. */
    private suspend fun findSourceId(pageHost: String?): Long? {
        if (pageHost == null) return null
        return sourceManager.getOnlineSources()
            .firstOrNull { AdBlocker.isSameSite(runCatching { URI(it.baseUrl).host }.getOrNull(), pageHost) }
            ?.id
    }

    private fun newManga(sourceId: Long, url: String, title: String): Manga {
        val sManga = SManga.create()
        sManga.url = url
        sManga.title = title
        return sManga.toDomainManga(sourceId)
    }

    private fun String.toRelativeUrl(): String? = try {
        val uri = URI(replace(" ", "%20"))
        val path = uri.path?.trimEnd('/').orEmpty()
        if (path.isEmpty()) null else path + (uri.query?.let { "?$it" } ?: "")
    } catch (_: Exception) {
        null
    }
}
