package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * Stops the library update from skipping entries with unread chapters, entries not started yet
 * and entries outside their expected release period.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class UpdateAllLibraryEntriesMigration(
    private val libraryPreferences: LibraryPreferences,
) : Migration {
    override val version: Float = 41f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        val preference = libraryPreferences.autoUpdateMangaRestrictions
        if (preference.isSet()) {
            preference.set(
                preference.get() - setOf(
                    LibraryPreferences.MANGA_HAS_UNREAD,
                    LibraryPreferences.MANGA_NON_READ,
                    LibraryPreferences.MANGA_OUTSIDE_RELEASE_PERIOD,
                ),
            )
        }
        return true
    }
}
