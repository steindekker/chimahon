package eu.kanade.tachiyomi.ui.library.hidden

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * Manages locally hidden manga IDs and the session-scoped reveal toggle.
 *
 * Hidden manga IDs are stored in a private device-local preference so they are never exported to
 * backups or sync. The reveal state ([showHidden]) is intentionally in-memory only and always
 * resets to `false` on app launch.
 */
class HiddenMangaManager(
    private val hiddenMangaIdsPref: Preference<Set<String>>,
) {
    constructor(libraryPreferences: LibraryPreferences) : this(libraryPreferences.hiddenMangaIds())

    private val _showHidden = MutableStateFlow(false)
    val showHidden: StateFlow<Boolean> = _showHidden.asStateFlow()

    val hiddenMangaIds: Flow<Set<Long>> = hiddenMangaIdsPref.changes()
        .onStart { emit(hiddenMangaIdsPref.get()) }
        .map { parseIds(it) }

    fun currentHiddenMangaIds(): Set<Long> = parseIds(hiddenMangaIdsPref.get())

    fun isHidden(mangaId: Long): Boolean = mangaId.toString() in hiddenMangaIdsPref.get()

    fun toggleShowHidden(): Boolean {
        var next = false
        _showHidden.update { current ->
            next = !current
            next
        }
        return next
    }

    fun setHidden(mangaId: Long, hidden: Boolean) {
        setHidden(setOf(mangaId), hidden)
    }

    fun setHidden(mangaIds: Collection<Long>, hidden: Boolean) {
        if (mangaIds.isEmpty()) return
        val targets = mangaIds.mapTo(HashSet(mangaIds.size)) { it.toString() }
        val current = hiddenMangaIdsPref.get()
        val next = if (hidden) current + targets else current - targets
        if (next != current) {
            hiddenMangaIdsPref.set(next)
        }
    }

    private fun parseIds(raw: Set<String>): Set<Long> =
        raw.mapNotNullTo(HashSet(raw.size)) { it.toLongOrNull() }

    companion object {
        /** True when every selected manga is hidden, so the bulk action should offer Unhide. */
        fun shouldUnhideSelected(selectedMangaIds: Set<Long>, hiddenMangaIds: Set<Long>): Boolean =
            selectedMangaIds.isNotEmpty() && selectedMangaIds.all { it in hiddenMangaIds }

        fun isVisible(mangaId: Long, hiddenMangaIds: Set<Long>, showHidden: Boolean): Boolean =
            showHidden || mangaId !in hiddenMangaIds
    }
}
