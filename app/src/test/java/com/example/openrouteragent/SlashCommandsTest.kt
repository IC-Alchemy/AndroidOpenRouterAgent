package com.example.openrouteragent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashCommandsTest {
    @Test
    fun sideAndBtwAloneOpenTheSideConversation() {
        for (input in listOf("/side", "/btw", "  /BTW  ", "/Side\n")) {
            val parsed = SlashCommands.parse(input)
            assertEquals(input, SlashCommands.Side, parsed?.command)
            assertEquals(input, "", parsed?.argument)
        }
    }

    @Test
    fun textAfterTheCommandIsTheSideMessage() {
        assertEquals("what does this error mean?", SlashCommands.parse("/btw what does this error mean?")?.argument)
        assertEquals("line one\nline two", SlashCommands.parse("/side\tline one\nline two  ")?.argument)
    }

    @Test
    fun otherTextIsNotACommand() {
        for (input in listOf("btw what is this", "/sideways", "/btwx", "/", "/ btw", "/helpme", "a /btw b", "",
                "/new idea for the app", "/model gpt")) {
            assertNull(input, SlashCommands.parse(input))
        }
    }

    @Test
    fun conversationOpensConversationMode() {
        for (input in listOf("/conversation", "/convo", "  /CONVERSATION  ")) {
            val parsed = SlashCommands.parse(input)
            assertEquals(input, SlashCommands.Conversation, parsed?.command)
            assertEquals(input, "", parsed?.argument)
        }
        // Its name still has to be followed by whitespace or the end, as the side conversation's does.
        assertNull(SlashCommands.parse("/conversations"))
    }

    @Test
    fun everyCommandNameIsUnique() {
        val names = SlashCommands.all.flatMap { it.names }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun builtInCommandsTakeNoText() {
        assertEquals(SlashCommands.New, SlashCommands.parse("/new")?.command)
        assertEquals(SlashCommands.Help, SlashCommands.parse("/commands")?.command)
        assertEquals(SlashCommands.Decide, SlashCommands.parse("/Decisions ")?.command)
        assertNull(SlashCommands.parse("/chat about the weather"))
    }

    @Test
    fun skillsAreCommandsAndKeepTheirText() {
        val skills = listOf(
            SavedAgentSkill("release-notes", "Write release notes.", "Notes for: \$ARGUMENTS"),
            SavedAgentSkill("help", "A skill named like a built-in.", "Body"),
            SavedAgentSkill("off", "Disabled.", "Body", enabled = false),
        )
        val commands = SlashCommands.commands(skills)
        val parsed = SlashCommands.parse("/release-notes last week's fixes", commands)
        assertEquals(SlashAction.Skill, parsed?.command?.action)
        assertEquals("release-notes", parsed?.command?.skill)
        assertEquals("last week's fixes", parsed?.argument)
        assertEquals("release-notes", SlashCommands.parse("/skill:release-notes", commands)?.command?.skill)
        // A built-in keeps its name; the clashing skill is reached with skill:.
        assertEquals(SlashCommands.Help, SlashCommands.parse("/help", commands)?.command)
        assertEquals("help", SlashCommands.parse("/skill:help", commands)?.command?.skill)
        assertNull(SlashCommands.parse("/off", commands))
        val names = commands.flatMap { it.names }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun skillInstructionsFillInTheRequest() {
        val skill = SavedAgentSkill("release-notes", "Write release notes.", "Notes for: \$ARGUMENTS")
        val text = SlashCommands.skillInstructions(skill, "the fixes")
        assertTrue(text.startsWith("## Skill release-notes"))
        assertTrue(text.endsWith("Notes for: the fixes"))
        assertEquals("Use the release-notes skill.", SlashCommands.skillPrompt("release-notes", ""))
        assertEquals("/release-notes", SlashCommands.commandText("release-notes", "Use the release-notes skill."))
        assertEquals("/skill:help tips", SlashCommands.commandText("help", "tips"))
    }

    @Test
    fun suggestionsMatchTheTypedName() {
        val commands = SlashCommands.commands(listOf(SavedAgentSkill("release-notes", "Write release notes.", "Body")))
        assertEquals(commands, SlashCommands.suggest("/", commands, limit = 100))
        assertEquals(listOf("release-notes"), SlashCommands.suggest("/rel", commands).map { it.name })
        assertEquals("decide", SlashCommands.suggest("/decis", commands).first().name)
        assertTrue(SlashCommands.suggest("/new ", commands).isEmpty())
        assertTrue(SlashCommands.suggest("hello", commands).isEmpty())
    }
}
