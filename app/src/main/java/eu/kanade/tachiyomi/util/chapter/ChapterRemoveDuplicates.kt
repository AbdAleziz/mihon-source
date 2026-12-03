package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.ui.manga.ChapterList
import tachiyomi.domain.chapter.model.Chapter

/**
 * Returns a copy of the list with duplicate chapters removed.
 * Chapters without a recognized number are never treated as duplicates of each other.
 */
fun List<Chapter>.removeDuplicates(currentChapter: Chapter): List<Chapter> {
    val keptIdByNumber = filter { it.isRecognizedNumber }
        .groupBy { it.chapterNumber }
        .mapValues { (_, chapters) ->
            val kept = chapters.find { it.id == currentChapter.id }
                ?: chapters.find { it.scanlator == currentChapter.scanlator }
                ?: chapters.first()
            kept.id
        }
    return filter { !it.isRecognizedNumber || keptIdByNumber[it.chapterNumber] == it.id }
}

/**
 * Keeps one entry per recognized chapter number, preferring the one the user already read,
 * then a downloaded one, then a bookmarked one, so that progress is never hidden.
 */
fun List<ChapterList.Item>.removeDuplicateItems(): List<ChapterList.Item> {
    val keptIdByNumber = filter { it.chapter.isRecognizedNumber }
        .groupBy { it.chapter.chapterNumber }
        .mapValues { (_, items) ->
            items.maxBy { item ->
                (if (item.chapter.read) 4 else 0) +
                    (if (item.isDownloaded) 2 else 0) +
                    (if (item.chapter.bookmark) 1 else 0)
            }.id
        }
    return filter { !it.chapter.isRecognizedNumber || keptIdByNumber[it.chapter.chapterNumber] == it.id }
}
