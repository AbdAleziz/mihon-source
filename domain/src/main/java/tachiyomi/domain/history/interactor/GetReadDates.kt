package tachiyomi.domain.history.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.history.repository.HistoryRepository
import kotlin.time.Instant

@Inject
class GetReadDates(
    private val repository: HistoryRepository,
) {

    suspend fun await(): List<Instant> {
        return repository.getReadDates()
    }
}
