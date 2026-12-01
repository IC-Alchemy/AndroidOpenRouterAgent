package com.example.openrouteragent

/*
 * Slash commands typed at the start of the main composer, like "/new", "/btw what does this error mean?" or
 * "/release-notes last week's fixes". The app handles built-in commands itself and never sends them to the main chat.
 * Every enabled skill (the built-in guide and the skills saved in Customize) is a command too, named after the skill:
 * "/name request" sends the request with that skill's instructions for that one reply. A skill whose name a built-in
 * command already uses is reached as "/skill:name", and every skill also answers to "/skill:name".
 */

/** What the app does for a command. */
internal enum class SlashAction { Side, Conversation, New, Agent, Chat, Model, Skills, Decide, Help, Skill }

/**
 * A command typed as "/name" or "/alias", optionally followed by text. A command with [takesText] false isn't one when
 * text follows it, so "/new idea for the app" stays an ordinary message. [skill] names the skill a Skill command uses.
 */
internal data class SlashCommand(
    val name: String,
    val aliases: List<String> = emptyList(),
    val description: String,
    val action: SlashAction = SlashAction.Side,
    val takesText: Boolean = true,
    val skill: String? = null,
) {
    val names: List<String> get() = listOf(name) + aliases
    val usage: String get() = "/$name" + if (takesText) " …" else ""
}

/** A typed command and the text after it (trimmed, possibly empty). */
internal data class ParsedSlashCommand(val command: SlashCommand, val argument: String)

internal object SlashCommands {
    /** "/side" or "/btw" opens the side conversation; text after it is sent there as a side message. */
    val Side = SlashCommand("side", aliases = listOf("btw"),
        description = "Open the side conversation, or ask it something: /btw <message>")
    val Conversation = SlashCommand("conversation", aliases = listOf("convo"),
        description = "Open Conversation mode, where two models talk about a topic you set.",
        action = SlashAction.Conversation, takesText = false)
    val New = SlashCommand("new", description = "Start a new chat.", action = SlashAction.New, takesText = false)
    val Agent = SlashCommand("agent", description = "Switch this chat to Agent mode (tools on).",
        action = SlashAction.Agent, takesText = false)
    val Chat = SlashCommand("chat", description = "Switch this chat to Chat mode (plain replies).",
        action = SlashAction.Chat, takesText = false)
    val Model = SlashCommand("model", description = "Choose a model.", action = SlashAction.Model, takesText = false)
    val Skills = SlashCommand("skills", description = "Open your skills in Customize.", action = SlashAction.Skills,
        takesText = false)
    val Decide = SlashCommand("decide", aliases = listOf("decisions"), description = "Open Decisions.",
        action = SlashAction.Decide, takesText = false)
    val Help = SlashCommand("help", aliases = listOf("commands"), description = "Open the app guide.",
        action = SlashAction.Help, takesText = false)

    /** The built-in commands, in the order the suggestions list them. */
    val all: List<SlashCommand> = listOf(Side, Conversation, New, Agent, Chat, Model, Skills, Decide, Help)

    private const val SKILL_PREFIX = "skill:"

    /**
     * One command per skill, named after it, or "skill:name" when a built-in command uses that name. Disabled skills
     * and repeated names are left out.
     */
    fun skillCommands(skills: List<SavedAgentSkill>): List<SlashCommand> {
        val taken = all.flatMap { it.names }.toSet()
        return skills.filter { it.enabled && it.name.isNotBlank() }.distinctBy { it.name }.map { skill ->
            val name = if (skill.name in taken) SKILL_PREFIX + skill.name else skill.name
            SlashCommand(
                name = name,
                aliases = if (name == skill.name) listOf(SKILL_PREFIX + skill.name) else emptyList(),
                description = skill.description.trim().ifBlank { "Use the ${skill.name} skill." }.take(160),
                action = SlashAction.Skill,
                skill = skill.name,
            )
        }
    }

    /** Built-in commands and one per skill. */
    fun commands(skills: List<SavedAgentSkill>): List<SlashCommand> = all + skillCommands(skills)

    /**
     * The command at the start of [input], or null when the input isn't a known command. The name must be followed
     * by whitespace or the end, so "/sideways" or "/btwx" stay ordinary messages. Names ignore case.
     */
    fun parse(input: String, commands: List<SlashCommand> = all): ParsedSlashCommand? {
        val text = input.trimStart()
        if (!text.startsWith("/")) return null
        val end = text.indexOfFirst(Char::isWhitespace).let { if (it < 0) text.length else it }
        val name = text.substring(1, end).lowercase()
        if (name.isEmpty()) return null
        val command = commands.firstOrNull { name in it.names } ?: return null
        val argument = text.substring(end).trim()
        if (!command.takesText && argument.isNotEmpty()) return null
        return ParsedSlashCommand(command, argument)
    }

    /**
     * Suggestions while a command name is typed: the field starts with "/" and has no space yet. Names that start
     * with what was typed come first, then names and descriptions that contain it. At most [limit].
     */
    fun suggest(input: String, commands: List<SlashCommand> = all, limit: Int = 6): List<SlashCommand> {
        if (!input.startsWith("/") || input.any(Char::isWhitespace)) return emptyList()
        val typed = input.drop(1).lowercase()
        val starts = commands.filter { c -> c.names.any { it.startsWith(typed) } }
        val contains = if (typed.isEmpty()) emptyList() else commands.filter { c ->
            c !in starts && (c.names.any { typed in it } || typed in c.description.lowercase())
        }
        return (starts + contains).take(limit)
    }

    /** The instructions added for one reply when a message starts with a skill's command. */
    fun skillInstructions(skill: SavedAgentSkill, argument: String): String =
        "## Skill ${skill.name}\nThe user started this message with /${skill.name}, so follow this skill for this " +
            "reply.\n\n" + skill.body.replace("\$ARGUMENTS", argument).trim()

    /** The command a skill's message was typed as, to put back in the composer: "/name request". */
    fun commandText(skill: String, prompt: String): String {
        val name = if (all.any { skill in it.names }) SKILL_PREFIX + skill else skill
        return if (prompt == skillPrompt(skill, "")) "/$name" else "/$name $prompt"
    }

    /** What a skill command sends when nothing follows the name. */
    fun skillPrompt(skill: String, argument: String): String = argument.ifBlank { "Use the $skill skill." }
}
