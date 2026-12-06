package com.example.openrouteragent

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Persisted user configuration for the OpenRouter Managed Agent.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class AgentConfig(
    val apiKey: String = "",
    /** An OpenRouter management key, used only to read and change workspaces and their guardrails. */
    val managementKey: String = "",
    /** Activity can use a management key scoped to read-only usage access. */
    @kotlinx.serialization.Transient
    val activityManagementKey: String = "",
    /** The OpenRouter workspace chosen in Workspaces. Empty follows the API key's own workspace. */
    val workspaceId: String = "",
    /** API keys saved per workspace ID, so switching workspace also switches where chats are billed. */
    val workspaceKeys: Map<String, String> = emptyMap(),
    /**
     * The user's own OpenAI API key, for OpenAI models used directly (model IDs starting with "openai-direct/").
     * Stored encrypted like [apiKey] and only ever sent to api.openai.com.
     */
    val openAiKey: String = "",
    /** OpenAI's hosted web_search tool, on runs with OpenAI (direct) models. */
    val openAiWebSearch: Boolean = true,
    /** OpenAI's hosted image_generation tool, on runs with OpenAI (direct) models. Uses the image aspect and quality. */
    val openAiImageGeneration: Boolean = false,
    /** OpenAI's hosted code_interpreter tool (a Python sandbox OpenAI creates per chat), on OpenAI (direct) runs. */
    val openAiCodeInterpreter: Boolean = false,
    /** OpenAI vector store IDs (vs_…) for OpenAI's hosted file_search tool, separated by commas. Empty turns it off. */
    val openAiFileSearchStores: String = "",
    val sdk: SdkSettings = SdkSettings(),
    val customTools: List<CustomAgentTool> = emptyList(),
    val savedSkills: List<SavedAgentSkill> = emptyList(),
    @EncodeDefault val model: String = DEFAULT_MODEL,
    val enableShellSandbox: Boolean = true,
    val enableWebSearch: Boolean = true,
    val enableDateTime: Boolean = true,
    val webFetch: Boolean = false,
    val enableWorkspaceFiles: Boolean = false,
    /** Adds the openrouter:image_generation server tool, so the agent can draw pictures in chat. */
    val imageGeneration: Boolean = false,
    /** The image model for that tool. Empty uses OpenRouter's default. */
    val imageModel: String = "",
    /** An aspect ratio such as 16:9. Empty lets the model choose. */
    val imageAspect: String = "",
    /** low, medium or high. Empty lets the model choose. */
    val imageQuality: String = "",
    /** Adds openrouter:advisor, so the model can ask a stronger model for advice mid-answer. */
    val advisorTool: Boolean = false,
    /** The model the advisor tool asks, sent as its `parameters.model`. Empty lets OpenRouter use the chat's model. */
    val advisorModel: String = "",
    /** Adds openrouter:fusion, which asks a panel of models in parallel and compares their answers. */
    val fusionTool: Boolean = false,
    /** Adds openrouter:experimental__search_models, so the agent can search OpenRouter's model list. */
    val modelSearchTool: Boolean = false,
    /** Adds the openrouter_decide tool, so the agent can ask an OpenRouter decision model for a typed decision. */
    val decisionsTool: Boolean = false,
    /** The decision model for that tool and the Decisions screen. Empty uses [DEFAULT_DECISION_MODEL]. */
    val decisionModel: String = "",
    /** Sends OpenRouter's response-healing plugin, which repairs malformed JSON replies. */
    val responseHealing: Boolean = false,
    /** Sends OpenRouter's context-compression plugin, which trims the middle of chats too long for the model. */
    val contextCompression: Boolean = false,
    val deviceTools: Boolean = false,
    val miniApps: Boolean = true,
    val enableModeration: Boolean = false,
    val mcpUrl: String = "",
    val mcpToken: String = "",
    val maxSteps: Int = 12,
    val maxCost: Double? = null,
    val temperature: Double? = null,
    val extraToolsJson: String = "",
    val allowSandboxNetwork: Boolean = false,
    val allowedDomainsCsv: String = "pypi.org, files.pythonhosted.org, registry.npmjs.org, github.com",
    val systemInstructions: String = "Help the user with their task. Use enabled tools when useful. Save requested deliverables under ~/outputs and tell the user their filenames.",
    val disabledModels: Set<String> = emptySet(),
)

/**
 * Represents a single command result executed inside the OpenRouter Linux container.
 */
@Serializable
data class ShellCommandResult(
    val command: String,
    val stdout: String,
    val stderr: String,
    val outcome: String
)

/**
 * Represents a file created or modified inside the OpenRouter container.
 */
@Serializable
data class ContainerFileRef(
    val fileId: String,
    val path: String,
    val bytes: Long? = null
)

/**
 * Represents a single execution block of `openrouter:shell` returned by the Responses API.
 */
@Serializable
data class ShellExecutionStep(
    val containerId: String?,
    val commands: List<String>,
    val results: List<ShellCommandResult>,
    val files: List<ContainerFileRef>
)

/**
 * Represents a web citation returned by `openrouter:web_search`.
 */
@Serializable
data class WebCitation(
    val title: String,
    val url: String
)

/**
 * Token usage stats reported by the Responses API.
 */
@Serializable
data class TokenUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val totalTokens: Int,
    val cost: Double? = null,
    val cachedTokens: Int = 0,
    val reasoningTokens: Int = 0,
)

/**
 * A single message in the agent conversation feed.
 */
@Serializable
data class ChatEntry(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val reasoningSummary: String? = null,
    val shellSteps: List<ShellExecutionStep> = emptyList(),
    val searchQueries: List<String> = emptyList(),
    val citations: List<WebCitation> = emptyList(),
    val usage: TokenUsage? = null,
    val modelUsed: String? = null,
    val isError: Boolean = false,
    val isModerated: Boolean = false,
    val notice: String? = null,
    val toolActivity: List<ToolActivity> = emptyList(),
    val images: List<ChatImage> = emptyList(),
    /** Photos and files the user attached, or images the model made. */
    val media: List<ChatMedia> = emptyList(),
    /** Output tokens per second over the reply's generation time, reasoning included. */
    val tokensPerSecond: Double? = null,
    /** How long the run took, from its first event to this saved reply. */
    val durationMillis: Long? = null,
    /** How full the model's context window was when the reply finished, as a percentage. */
    val contextPercent: Int? = null,
    /** Which model call of the run produced this reply. */
    val step: Int? = null,
    /** The skill a user message was sent with, from a "/skill-name" command. */
    val skill: String? = null,
    val stopClass: StopClass = StopClass.OTHER,
)

@Serializable
data class ToolActivity(val name: String, val status: String, val detail: String?)

/**
 * Parsed result from a single POST `/api/v1/responses` agent call.
 */
data class AgentRunResult(
    val assistantText: String,
    val reasoningSummary: String?,
    val shellSteps: List<ShellExecutionStep>,
    val searchQueries: List<String>,
    val citations: List<WebCitation>,
    val discoveredContainerId: String?,
    val usage: TokenUsage?,
    val modelUsed: String?,
    val notice: String? = null,
    /** Images the model made, already saved with the chat. */
    val media: List<ChatMedia> = emptyList(),
    /** The reply stopped because it reached the output token limit, not because the model finished it. */
    val cutOff: Boolean = false,
    val stopClass: StopClass = StopClass.OTHER,
    /** Actual visible text before a stop, excluding the display fallback. */
    val partialText: String? = null,
    val generatedImages: List<String> = emptyList(),
)

const val DEFAULT_MODEL = "deepseek/deepseek-v4.1-flash-1017"

/** Aspect ratios offered for generated images. The empty value lets the model choose. */
val IMAGE_ASPECTS = listOf("", "1:1", "16:9", "9:16", "4:3", "3:4")
val IMAGE_QUALITIES = listOf("", "low", "medium", "high")

fun AgentConfig.sandboxDomains(): List<String> {
    if (!enableShellSandbox || !allowSandboxNetwork) return emptyList()
    return allowedDomainsCsv.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        .distinct().sorted()
}

private val hostname = Regex("""(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?""")

fun AgentConfig.settingsError(): String? = when {
    apiKey.trim().any { it.code !in 33..126 } ->
        "Enter an API key without spaces."
    model.trim().any { it.isWhitespace() } ->
        "Enter a model ID without spaces."
    imageModel.trim().any { it.isWhitespace() } -> "Enter an image model ID without spaces."
    imageAspect !in IMAGE_ASPECTS -> "Choose an image aspect ratio from the list."
    imageQuality !in IMAGE_QUALITIES -> "Choose an image quality from the list."
    enableShellSandbox && allowSandboxNetwork &&
        (sandboxDomains().isEmpty() || sandboxDomains().any { !hostname.matches(it) }) ->
        "Enter one or more domain names, separated by commas."
    maxSteps !in 1..30 -> "Enter a step limit between 1 and 30."
    maxCost != null && (!maxCost.isFinite() || maxCost <= 0) -> "Enter a positive cost threshold."
    temperature != null && (!temperature.isFinite() || temperature !in 0.0..2.0) ->
        "Enter a temperature between 0 and 2."
    mcpUrl.isNotBlank() && mcpUrl.toHttpUrlOrNull()?.let { it.isHttps && it.username.isEmpty() &&
        it.password.isEmpty() && it.fragment == null } != true -> "Enter an HTTPS MCP endpoint without URL credentials."
    mcpToken.trim().any { it.code !in 33..126 } -> "Enter an MCP token without spaces."
    mcpToken.isNotBlank() && mcpToken.trim() == apiKey.trim() -> "Use a separate token for the MCP server."
    openAiKey.trim().any { it.code !in 33..126 } -> "Enter an OpenAI API key without spaces."
    openAiKey.isNotBlank() && openAiKey.trim() == apiKey.trim() -> "The OpenAI key and the OpenRouter key must be different."
    vectorStoreIdsError(openAiFileSearchStores) != null -> vectorStoreIdsError(openAiFileSearchStores)
    managementKey.trim().any { it.code !in 33..126 } -> "Enter a management key without spaces."
    managementKey.isNotBlank() && managementKey.trim() == apiKey.trim() ->
        "A management key can't send chats. Use a regular API key for chats."
    workspaceKeys.values.any { key -> key.isBlank() || key.trim().any { it.code !in 33..126 } } ->
        "Enter workspace API keys without spaces."
    // A tool that can't run never blocks the others: runs skip it and say so (see usableCustomTools). Tools are checked
    // when they are saved instead.
    customTools.size > 32 -> "You can save up to 32 custom tools."
    savedSkills.size > 32 || savedSkills.map { it.name }.distinct().size != savedSkills.size ||
        savedSkills.any { it.name == GUIDE_NAME || it.problem() != null } -> "Check your saved skills for invalid or duplicate names."
    else -> hostedToolsError(extraToolsJson) ?: sdk.problem()
}

@Serializable
data class Workspace(
    val id: String = UUID.randomUUID().toString(),
    val messages: List<ChatEntry> = emptyList(),
    val containerId: String? = null,
    val accountTag: String = "",
    val sandboxDomains: List<String> = emptyList(),
    val sdkHistory: String? = null,
    val sessionId: String? = null,
    val sdkState: String? = null,
    val interruptedTurn: InterruptedTurn? = null,
    /** Chat mode sends messages without tools: cheaper, faster, and fine for models without tool calling. */
    val chatMode: Boolean = false,
    val sdkIncludesImageContext: Boolean = true,
)

/** The settings for a message sent in chat mode, or retried without tools: every tool and tool source is off. */
fun AgentConfig.withoutTools(): AgentConfig = copy(enableShellSandbox = false, enableWebSearch = false, imageGeneration = false,
    enableDateTime = false, webFetch = false, deviceTools = false, enableWorkspaceFiles = false,
    advisorTool = false, fusionTool = false, modelSearchTool = false, decisionsTool = false, miniApps = false,
    openAiWebSearch = false, openAiImageGeneration = false, openAiCodeInterpreter = false, openAiFileSearchStores = "", mcpUrl = "", mcpToken = "", extraToolsJson = "", customTools = emptyList(),
    sdk = sdk.copy(discoverSkills = false, toolChoice = "none"))

/**
 * A turn that failed or was stopped. It shows with the user's message and what the agent had done, and moves into
 * [Workspace.messages] when the next message is sent, so a failed run never drops the chat.
 */
@Serializable
data class InterruptedTurn(
    val prompt: String, val reply: String, val reasoningSummary: String, val error: String?,
    val images: List<ChatImage> = emptyList(),
    val generateImage: Boolean = false,
    val media: List<ChatMedia> = emptyList(),
    /** The conversation up to the stop as SDK history, so the next message continues from it. */
    val history: String? = null,
    /** The sandbox the run was using, so its files stay with the chat. */
    val containerId: String? = null,
    val shellSteps: List<ShellExecutionStep> = emptyList(),
    val searchQueries: List<String> = emptyList(),
    val citations: List<WebCitation> = emptyList(),
    val toolActivity: List<ToolActivity> = emptyList(),
    /** Images the run made before it stopped. */
    val generated: List<ChatMedia> = emptyList(),
    val usage: TokenUsage? = null,
    /** True while the run is still going: the app saves the turn as it starts, so closing the app can't lose it. */
    val pending: Boolean = false,
    /** The skill the message was sent with, from a "/skill-name" command. */
    val skill: String? = null,
    val stopClass: StopClass = StopClass.OTHER,
)

fun AgentConfig.agentToolsEnabled(): Boolean =
    sdk.toolChoice != "none" && (enableShellSandbox || enableWebSearch || enableDateTime || webFetch || deviceTools ||
        imageGeneration || advisorTool || fusionTool || modelSearchTool || decisionsTool ||
        enableWorkspaceFiles || usableCustomTools().isNotEmpty() || mcpUrl.isNotBlank() ||
        (extraToolsJson.isNotBlank() && extraToolsJson.replace(Regex("\\s"), "") != "[]"))
