package eu.kanade.tachiyomi.ui.library.hidden

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference

class HiddenMangaManagerTest {

    private class FakeStringSetPreference(
        private val keyName: String = Preference.privateKey("hidden_manga_ids"),
        initial: Set<String> = emptySet(),
    ) : Preference<Set<String>> {
        private val state = MutableStateFlow(initial)

        override fun key(): String = keyName
        override fun get(): Set<String> = state.value
        override fun set(value: Set<String>) {
            state.value = value
        }
        override fun isSet(): Boolean = state.value.isNotEmpty()
        override fun delete() {
            state.value = emptySet()
        }
        override fun defaultValue(): Set<String> = emptySet()
        override fun changes(): Flow<Set<String>> = state
        override fun stateIn(scope: CoroutineScope): StateFlow<Set<String>> = state
    }

    @Test
    fun hideAndUnhidePersistIdsAndEmitUpdates() = runBlocking {
        val pref = FakeStringSetPreference()
        val manager = HiddenMangaManager(pref)

        assertEquals(emptySet<Long>(), manager.hiddenMangaIds.first())
        assertFalse(manager.isHidden(42L))

        manager.setHidden(42L, true)
        assertTrue(manager.isHidden(42L))
        assertEquals(setOf(42L), manager.hiddenMangaIds.first())

        manager.setHidden(setOf(42L, 99L), true)
        assertEquals(setOf(42L, 99L), manager.hiddenMangaIds.first())

        manager.setHidden(setOf(42L), false)
        assertFalse(manager.isHidden(42L))
        assertEquals(setOf(99L), manager.hiddenMangaIds.first())
    }

    @Test
    fun showHiddenIsSessionScopedAndResetsOnNewInstance() {
        val pref = FakeStringSetPreference(initial = setOf("7"))
        val firstSession = HiddenMangaManager(pref)

        assertFalse(firstSession.showHidden.value)
        assertTrue(firstSession.toggleShowHidden())
        assertTrue(firstSession.showHidden.value)
        assertFalse(firstSession.toggleShowHidden())
        assertFalse(firstSession.showHidden.value)

        firstSession.toggleShowHidden()
        assertTrue(firstSession.showHidden.value)

        // New launch keeps hidden IDs but resets showHidden to false.
        val nextSession = HiddenMangaManager(pref)
        assertFalse(nextSession.showHidden.value)
        assertEquals(setOf(7L), nextSession.currentHiddenMangaIds())
    }

    @Test
    fun shouldUnhideSelectedOnlyWhenAllSelectedAreHidden() {
        val hidden = setOf(1L, 2L)
        assertFalse(HiddenMangaManager.shouldUnhideSelected(emptySet(), hidden))
        assertTrue(HiddenMangaManager.shouldUnhideSelected(setOf(1L), hidden))
        assertTrue(HiddenMangaManager.shouldUnhideSelected(setOf(1L, 2L), hidden))
        assertFalse(HiddenMangaManager.shouldUnhideSelected(setOf(1L, 3L), hidden))
    }

    @Test
    fun isVisibleFiltersHiddenEntriesUnlessRevealed() {
        val hidden = setOf(10L)
        assertFalse(HiddenMangaManager.isVisible(10L, hidden, showHidden = false))
        assertTrue(HiddenMangaManager.isVisible(11L, hidden, showHidden = false))
        assertTrue(HiddenMangaManager.isVisible(10L, hidden, showHidden = true))
        assertTrue(HiddenMangaManager.isVisible(11L, hidden, showHidden = true))
    }
}
