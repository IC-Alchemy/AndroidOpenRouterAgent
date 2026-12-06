package com.example.openrouteragent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SavedPromptsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun savingTheSameTextTwiceKeepsOneEntryPerKind() {
        val (once, first) = SavedPromptList.add(emptyList(), PromptKind.Image, "  A red fox in snow ", now = 1, id = "a")
        assertEquals("A red fox in snow", first.text)
        val (twice, again) = SavedPromptList.add(once, PromptKind.Image, "a red  FOX\nin snow", now = 5, id = "b")
        assertEquals(1, twice.size)
        assertEquals("a", again.id)
        assertEquals(5L, again.lastUsedAt)
        // The same words as a Video prompt are a separate entry.
        val (both, _) = SavedPromptList.add(twice, PromptKind.Video, "A red fox in snow", now = 6, id = "c")
        assertEquals(2, both.size)
        assertTrue(SavedPromptList.isSaved(both, PromptKind.Video, "a red fox in snow"))
        assertFalse(SavedPromptList.isSaved(both, PromptKind.Text, "a red fox in snow"))
        assertFalse(SavedPromptList.isSaved(both, PromptKind.Image, "   "))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankTextIsNotSaved() {
        SavedPromptList.add(emptyList(), PromptKind.Text, " \n ", now = 1)
    }

    @Test
    fun shownFiltersByKindAndEveryWordNewestFirst() {
        val list = listOf(
            SavedPrompt("1", PromptKind.Text, "Review this pull request", lastUsedAt = 1),
            SavedPrompt("2", PromptKind.Text, "Summarise the pull request in a table", lastUsedAt = 3),
            SavedPrompt("3", PromptKind.Image, "Pull request diagram", lastUsedAt = 9),
        )
        assertEquals(listOf("2", "1"), SavedPromptList.shown(list, PromptKind.Text).map { it.id })
        assertEquals(listOf("2"), SavedPromptList.shown(list, PromptKind.Text, "TABLE pull").map { it.id })
        assertEquals(listOf("3"), SavedPromptList.shown(list, PromptKind.Image, "pull").map { it.id })
    }

    @Test
    fun editingToAnotherSavedPromptsTextMergesThem() {
        val list = listOf(
            SavedPrompt("1", PromptKind.Text, "Explain like I'm five", uses = 2, lastUsedAt = 4),
            SavedPrompt("2", PromptKind.Text, "Be brief", uses = 1, lastUsedAt = 7),
        )
        val merged = SavedPromptList.update(list, "2", "explain like i'm five")
        assertEquals(1, merged.size)
        assertEquals(3, merged.single().uses)
        assertEquals(7L, merged.single().lastUsedAt)
        assertEquals("Shorter", SavedPromptList.update(list, "2", " Shorter ").first { it.id == "2" }.text)
    }

    @Test
    fun removeAndRestorePutsThePromptBackInPlace() {
        val list = listOf(SavedPrompt("1", text = "a"), SavedPrompt("2", text = "b"), SavedPrompt("3", text = "c"))
        val removed = SavedPromptList.remove(list, "2")
        assertEquals(listOf("1", "3"), removed.map { it.id })
        assertEquals(listOf("1", "2", "3"), SavedPromptList.restore(removed, list[1], 1).map { it.id })
        assertEquals(listOf("1", "2", "3"), SavedPromptList.restore(list, list[1], 1).map { it.id })
    }

    @Test
    fun appendAddsANewParagraph() {
        assertEquals("Fix it", SavedPromptList.appendTo("  ", " Fix it "))
        assertEquals("Review this.\n\nBe brief.", SavedPromptList.appendTo("Review this.\n", "Be brief."))
        assertEquals("Keep", SavedPromptList.appendTo("Keep", " "))
    }

    @Test
    fun storeSavesAndLoadsAndSurvivesADamagedFile() {
        val file = File(folder.root, "saved_prompts.json")
        val store = SavedPromptStore(file)
        assertEquals(emptyList<SavedPrompt>(), store.load())
        val prompts = listOf(SavedPrompt("1", PromptKind.Video, "Slow dolly in", createdAt = 1, lastUsedAt = 2, uses = 3))
        store.save(prompts)
        assertEquals(prompts, SavedPromptStore(file).load())
        store.save(emptyList())
        assertEquals(emptyList<SavedPrompt>(), store.load())
        file.writeText("{not json")
        assertEquals(emptyList<SavedPrompt>(), store.load())
    }
}
