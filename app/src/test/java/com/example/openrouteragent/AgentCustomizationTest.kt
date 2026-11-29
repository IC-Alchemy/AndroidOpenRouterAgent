package com.example.openrouteragent

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AgentCustomizationTest {
    @Test
    fun skillMarkdownRoundTripsAndImportsForReview() {
        val markdown = """
            ---
            name: writing-notes
            description: >-
              Use when the user needs
              a short notes summary.
            metadata:
              owner: "Example"
            ---
            # Instructions
            Write three bullets.
        """.trimIndent()
        val skill = parseSkill(markdown)
        assertEquals("writing-notes", skill.name)
        assertEquals("Use when the user needs a short notes summary.", skill.description)
        assertTrue(skill.body.startsWith("# Instructions"))
        assertFalse(skill.enabled)
        assertFalse(skill.pinned)
        assertEquals(skill, parseSkill(skill.markdown()))
        assertEquals("123", parseSkill(skill.copy(name = "123").markdown()).name)
    }

    @Test
    fun rejectsUnsafeOrMalformedSkillMetadataAndToolSchemas() {
        val invalid = listOf("---\nname: ../../foo\ndescription: test\n---\nbody",
            "---\nname: one\nname: two\ndescription: test\n---\nbody",
            "---\nname: !!java.net.URL 'https://example.com/'\ndescription: test\n---\nbody")
        invalid.forEach { assertTrue(runCatching { parseSkill(it) }.isFailure) }
        val tool = CustomAgentTool(name = "safe_tool", description = "Format a response", value = "{{title}}")
        assertNull(tool.problem())
        assertNotNull(tool.copy(name = "load_skill").problem())
        assertNotNull(tool.copy(handler = "webhook", value = "http://example.com").problem())
        assertNotNull(tool.copy(schema = """{"type":"object","properties":{},"required":["missing"]}""").problem())
    }

    @Test
    fun toolsThatAreOffOrBrokenNeverBlockARun() {
        val good = CustomAgentTool(name = "safe_tool", description = "Format a response", value = "{{title}}",
            schema = """{"type":"object","properties":{"title":{"type":"string"}}}""")
        val broken = CustomAgentTool(name = "half_done", description = "Half done", value = "x", handler = "http_post")
        val duplicate = good.copy(id = "other")
        val config = AgentConfig(customTools = listOf(good, broken, duplicate, good.copy(id = "off", name = "off_tool", enabled = false)))
        assertNull(config.settingsError())
        assertEquals(listOf(good), config.usableCustomTools())
        assertEquals(listOf("half_done", "safe_tool"), config.skippedCustomTools().map { it.name })
        assertTrue(skippedToolsNotice(config.skippedCustomTools())!!.contains("half_done"))
        assertNull(skippedToolsNotice(emptyList()))
        val off = AgentConfig(enableShellSandbox = false, enableWebSearch = false, enableDateTime = false,
            webFetch = false, deviceTools = false, imageGeneration = false, advisorTool = false, fusionTool = false,
            modelSearchTool = false, decisionsTool = false, enableWorkspaceFiles = false, extraToolsJson = "",
            customTools = listOf(good.copy(enabled = false), broken))
        assertFalse(off.agentToolsEnabled())
        assertTrue(off.copy(customTools = listOf(good)).agentToolsEnabled())
    }

    @Test
    fun templatePlaceholdersMustBeSchemaProperties() {
        val tool = CustomAgentTool(name = "note", description = "Note", value = "Note {{ id }} by {{author}}",
            schema = """{"type":"object","properties":{"id":{"type":"number"}}}""")
        assertNull(tool.problem())
        assertEquals(listOf("author"), tool.unknownPlaceholders())
        assertTrue(tool.saveProblem()!!.contains("{{author}}"))
        assertNull(tool.copy(value = "Note {{id}}").saveProblem())
        assertNotNull(tool.copy(handler = "unknown").problem())
    }

    @Test
    fun placeholderPatternEscapesBothBracesForAndroid() {
        // Android's ICU regex engine rejects a bare "}" (the desktop JVM accepts it), which closed the app on launch.
        assertTrue(templatePlaceholder.pattern.endsWith("\\}\\}"))
        assertEquals(listOf("a", "b"), templatePlaceholder.findAll("{{a}} and {{ b }}").map { it.groupValues[1] }.toList())
    }

    @Test
    fun olderToolRecordsAreMigratedOnLoad() {
        val legacy = CustomAgentTool(name = "hook", description = "Hook", handler = " HTTP ", value = " https://example.com/hook ")
        val migrated = legacy.migrated()
        assertEquals("webhook", migrated.handler)
        assertEquals("https://example.com/hook", migrated.value)
        assertEquals(CUSTOM_TOOL_VERSION, migrated.version)
        assertEquals(migrated, migrated.migrated())
        assertEquals("ask", legacy.copy(handler = "", value = "").migrated().handler)
        assertEquals("template", legacy.copy(handler = "Template", value = "Hi").migrated().handler)
        assertEquals("mystery", legacy.copy(handler = "mystery").migrated().handler)
    }

    @Test
    fun apiSettingsAndCustomizationSerializeWithoutLosingDefaults() {
        val original = AgentConfig(sdk = SdkSettings(followUpTurn = 3, followUpModel = "example/fast",
            maxRunTokens = 12000, topP = 0.8, advancedJson = """{"metadata":{"task":"draft"}}"""))
        val saved = Json.encodeToString(AgentConfig.serializer(), original)
        assertEquals(original, Json.decodeFromString(AgentConfig.serializer(), saved))
        assertEquals("oled", Json.decodeFromString(AgentConfig.serializer(), "{}").sdk.theme)
        assertNull(original.settingsError())
        assertNotNull(original.copy(sdk = original.sdk.copy(advancedJson = """{"apiKey":"no"}""")).settingsError())
    }
}
