package chimahon.anki

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnkiProfileDefaultsTest {
    @Test
    fun freshDefaultProfileUsesStockLapisNoteTypeAndFieldMapping() {
        val profile = AnkiProfile.createDefault(
            ankiDeck = "",
            ankiModel = "",
            ankiFieldMap = "{}",
            ankiTags = "chimahon",
        )

        assertEquals(LapisPreset.MODEL_NAME, profile.ankiModel)
        assertEquals(LapisPreset.defaultFieldMapJson, profile.ankiFieldMap)
        assertEquals("chimahon", profile.ankiTags)
    }

    @Test
    fun explicitHoshiProfileUsesHoshiFieldMappingAndTags() {
        val profile = AnkiProfile.createDefault(
            ankiDeck = "",
            ankiModel = HoshiPreset.MODEL_NAME,
            ankiFieldMap = "{}",
            ankiTags = "chimahon",
        )

        assertEquals(HoshiPreset.MODEL_NAME, profile.ankiModel)
        assertEquals(HoshiPreset.defaultFieldMapJson, profile.ankiFieldMap)
        assertTrue(profile.ankiFieldMap.contains("\"{sentence-pitch}\""))
        assertEquals(HoshiPreset.DEFAULT_TAGS, profile.ankiTags)
    }

    @Test
    fun explicitLapisProfileKeepsLapisModelAndTags() {
        val customFieldMap = """{"Expression":"{expression}"}"""
        val profile = AnkiProfile.createDefault(
            ankiModel = LapisPreset.MODEL_NAME,
            ankiFieldMap = customFieldMap,
            ankiTags = "chimahon",
        )

        assertEquals(LapisPreset.MODEL_NAME, profile.ankiModel)
        assertEquals(customFieldMap, profile.ankiFieldMap)
        assertEquals("chimahon", profile.ankiTags)
    }

    @Test
    fun customTagsOnFreshProfileArePreserved() {
        val profile = AnkiProfile.createDefault(
            ankiModel = "",
            ankiTags = "custom-tag",
        )

        assertEquals(LapisPreset.MODEL_NAME, profile.ankiModel)
        assertEquals("custom-tag", profile.ankiTags)
    }
}
