package com.example.openrouteragent

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.coroutineContext

internal const val POLICY_PROMPT_BLOCKED = "This prompt violates our content policy."
internal const val APP_CLOSED_MID_RUN = "The app closed before this reply finished."
internal const val POLICY_RESPONSE_WARNING = "This response was hidden because it violates our content policy."

/** Shown when a slash command that changes the chat is typed while a reply is running. */
internal const val BUSY_FOR_COMMAND = "Wait for this reply to finish, or stop it, first."

class AgentViewModel internal constructor(
    application: Application,
    private val textModerator: TextModerator?,
    private val reportClient: ModerationReportClient,
    val client: OpenRouterAgentClient,
    private val sdk: AgentSdkRuntime = AgentSdkRuntime(application),
    private val storage: AgentStorage = AgentStorage(application),
    /** Writes short chat titles with DeepSeek. Off (null) unless given, so tests never call OpenRouter. */
    private val titler: ChatTitler? = null,
) : AndroidViewModel(application) {
    @JvmOverloads
    constructor(
        application: Application,
        textModerator: TextModerator? = ContentModerator.fromAssets(application),
        reportClient: ModerationReportClient = ModerationReportClient(),
    ) : this(application, textModerator, reportClient, OpenRouterAgentClient(), titler = ChatTitler())

    internal val files = OpenRouterFiles(application, client)
    internal val images = ChatImageStore(application)
    internal val studioImages = ChatImageStore(application, temporary = true)
    private val builtinTools = BuiltinPhoneTools(application)
    /** OpenAI's model list, for OpenAI models used directly with the user's own OpenAI key. */
    internal val openAi = OpenAiClient()
    /** OpenRouter's decision models, for the Decisions pane. */
    internal val decisions = OpenRouterDecisionsClient()
    private val mediaStore = chatMediaStore(application)
    private val importer = AttachmentImporter(application.contentResolver, mediaStore)

    /** Photos and files waiting in the composer. They are sent with the next message. */
    var pendingMedia by mutableStateOf<List<ChatMedia>>(emptyList())
        private set
    /** Attachments of the message being sent. */
    var activeMedia by mutableStateOf<List<ChatMedia>>(emptyList())
        private set
    var isImporting by mutableStateOf(false)
        private set

    internal val github = GitHubProjects(File(application.noBackupFilesDir, "github"), storage.githubCredentials())
    private var githubDecision: CompletableDeferred<Boolean>? = null
    internal var githubReview by mutableStateOf<GitHubReview?>(null)
        private set
    private val customizationAssistant = CustomizationAssistant()
    private val miniAppGenerator by lazy {
        MiniAppGenerator(libraries = MiniAppLibraries(File(application.cacheDir, "miniapp-libraries")))
    }
    private val skillsDirectory = SkillsDirectoryClient()
    private val chats = ChatDatabase(application)
    private val settingsMutex = Mutex()
    var isSavingSettings by mutableStateOf(false)
        private set
    private val ready = CompletableDeferred<Unit>()

    var config by mutableStateOf(AgentConfig())
        private set
    var workspace by mutableStateOf(Workspace())
        private set
    internal var library by mutableStateOf(ChatLibrary())
        private set
    internal var isWorkingChat by mutableStateOf(false)
        private set
    internal val chatProject: ChatProject? get() {
        val projectId = library.chats.firstOrNull { it.id == workspace.id }?.projectId
        return library.projects.firstOrNull { it.id == projectId }
    }
    internal val sandboxId: String? get() =
        chatProject?.let { projectSandboxId(it.id, config) } ?: workspace.containerId
    private data class AttachmentSelection(val area: ProjectFileArea, val account: String, val files: List<WorkspaceFileRef>)
    private var attachmentSelection by mutableStateOf<AttachmentSelection?>(null)
    internal var attachedImages by mutableStateOf<List<ChatImage>>(emptyList())
        private set
    internal var isImportingImages by mutableStateOf(false)
        private set
    internal var generateInChat by mutableStateOf(false)
    internal val attachedFiles: List<WorkspaceFileRef> get() = attachmentSelection
        ?.takeIf { it.area == fileArea() && it.account == workspaceTag(config) }?.files.orEmpty()
    internal val canAttachWorkspaceFiles: Boolean get() = openRouterReady && activePrompt == null &&
        config.enableShellSandbox && config.sdk.toolChoice != "none" && !chatMode
    val chatMode: Boolean get() = workspace.chatMode
    var promptText by mutableStateOf("")
    /** True while the composer holds dictated text; that turn's reply is then read aloud. */
    var promptFromVoice by mutableStateOf(false)
    /** A finished reply to read aloud. The screen speaks it and clears it. */
    var replyToSpeak by mutableStateOf<ChatEntry?>(null)
    var isLoading by mutableStateOf(true)
        private set
    var activePrompt by mutableStateOf<String?>(null)
        private set
    internal var runProviderName by mutableStateOf("OpenRouter")
        private set
    var turnError by mutableStateOf<String?>(null)
        private set
    var storageError by mutableStateOf<String?>(null)
        private set

    var isExporting by mutableStateOf(false)
        private set
    var exportMessage by mutableStateOf<String?>(null)
        private set
    var isModerating by mutableStateOf(false)
        private set
    var reportMessage by mutableStateOf<String?>(null)
        private set

    /** The catalog for the API key, before the selected workspace's provider and model rules. */
    private var catalogModels by mutableStateOf<List<CatalogModel>>(emptyList())
    /** Models hosted by the providers the selected workspace shows, or null when providers aren't restricted. */
    private var hostedModelIds by mutableStateOf<Set<String>?>(null)
    /** OpenAI models for the OpenAI key, listed as "openai-direct/…". Workspace rules don't apply to them. */
    private var openAiModels by mutableStateOf<List<CatalogModel>>(emptyList())
    /** The selected workspace's OpenRouter models, followed by the models that use the OpenAI key. */
    val availableModels: List<CatalogModel>
        get() = filterModelsForWorkspace(catalogModels, workspaceRules, hostedModelIds) + openAiModels

    var workspaces by mutableStateOf<List<OpenRouterWorkspace>>(emptyList())
        private set
    /** The selected workspace's provider and model rules, from its default guardrail on OpenRouter. */
    var workspaceRules by mutableStateOf<GuardrailRules?>(null)
        private set
    /** The workspace the chat API key spends in, from OpenRouter. */
    var keyWorkspaceId by mutableStateOf<String?>(null)
        private set
    var providerList by mutableStateOf<List<ProviderInfo>>(emptyList())
        private set
    /** Every model in OpenRouter's catalog, so the workspace panel can show hidden models again. */
    var fullCatalog by mutableStateOf<List<CatalogModel>>(emptyList())
        private set
    var workspaceLoading by mutableStateOf(false)
        private set
    var workspaceError by mutableStateOf<String?>(null)
        private set
    var rulesSaving by mutableStateOf(false)
        private set
    val activeWorkspaceId: String? get() = config.workspaceId.ifBlank { keyWorkspaceId.orEmpty() }.ifBlank { null }
    val selectedWorkspace: OpenRouterWorkspace? get() = workspaces.firstOrNull { it.id == activeWorkspaceId }
    private var workspaceJob: Job? = null
    private val endpointCache = mutableMapOf<String, List<ModelEndpoint>>()
    var catalogLoading by mutableStateOf(false)
        private set
    var catalogError by mutableStateOf<String?>(null)
        private set
    /** True when at least one provider has a key for chat. */
    val providerReady: Boolean get() = config.apiKey.isNotBlank() || config.openAiKey.isNotBlank()
    /** True when OpenRouter-only features (workspace files, creating with AI, Decisions…) can run. */
    val openRouterReady: Boolean get() = config.apiKey.isNotBlank()
    internal val usingNonOpenRouterModel: Boolean get() = selectedModel?.id.let { isOpenAiModel(it) }
    val selectedModel: CatalogModel? get() = selectModel(if (chatMode) config.withoutTools() else config, availableModels)
    internal val enabledModels: List<CatalogModel> get() = availableModels.filter {
        (it.outputModalities.isEmpty() || "text" in it.outputModalities) && !config.isModelDisabled(it.id)
    }.recentFirst(recentModels)
    internal var recentModels by mutableStateOf<List<String>>(emptyList())
        private set
    internal var imageModels by mutableStateOf<List<CatalogModel>>(emptyList())
        private set
    internal var imageCatalogLoading by mutableStateOf(false)
        private set
    internal var imageCatalogError by mutableStateOf<String?>(null)
        private set
    internal var imagePrices by mutableStateOf<Map<String, String?>>(emptyMap())
        private set
    internal val selectedImageModel: CatalogModel? get() = imageModels.firstOrNull {
        it.id == config.imageModel && !config.isModelDisabled(it.id)
    }
    internal var imagePrompt by mutableStateOf("")
    internal var generatedImages by mutableStateOf<List<ChatImage>>(emptyList())
        private set
    internal var imageGenerationCost by mutableStateOf<Double?>(null)
        private set
    internal var imageGenerationError by mutableStateOf<String?>(null)
        private set
    internal var isGeneratingImage by mutableStateOf(false)
        private set


    internal var progress by mutableStateOf<AgentProgress?>(null)
        private set
    internal var interrupted by mutableStateOf<AgentProgress?>(null)
        private set
    private var retryPrompt: String? = null
    private var retryMedia: List<ChatMedia> = emptyList()
    /** The skill the stopped message was sent with, so a resend uses it again. */
    private var retrySkill: String? = null
    /** The skill the running message was sent with, from a "/skill-name" command. */
    internal var activeSkill by mutableStateOf<String?>(null)
        private set
    /** True when the stopped reply on screen has work to continue from. */
    internal var canContinue by mutableStateOf(false)
        private set
    internal var builtInGuide by mutableStateOf<SavedAgentSkill?>(null)
        private set
    private var approvals by mutableStateOf<List<ToolApproval>>(emptyList())
    val approval: ToolApproval? get() = approvals.firstOrNull()
    /** Tools allowed with "Always allow for this run"; their later calls in the same run skip the prompt. */
    private val allowedForRun = mutableSetOf<String>()

    private var catalogJob: Job? = null
    private var imageCatalogJob: Job? = null
    private var imageRun: Job? = null
    private val imageStudioOwner = UUID.randomUUID().toString()
    private var running: Job? = null

    /** The side conversation in the panel over the main chat. Its requests run beside main chat runs. */
    internal val side = SideConversationModel(viewModelScope)

    /** Conversation mode: two models talking to each other, on its own canvas and with its own requests. */
    internal val conversation = ConversationModeModel(viewModelScope)

    /** Opens Conversation mode, suggesting the main chat's model to any side that has none yet. */
    fun openConversation() {
        conversation.open(selectedModel?.id.orEmpty())
    }

    /**
     * Starts the conversation set up in Conversation mode. Its turns are sent separately from the main chat's, so a run
     * here never waits for, stops or writes to the open chat.
     */
    fun startConversation() {
        conversation.start(config, textModerator?.takeIf { config.enableModeration })
    }

    /** The open main chat as read-only context for the side conversation, including a message still waiting for its reply. */
    internal fun mainChatContextForSide(): MainChatContext? =
        mainChatContext(workspace.messages.mapNotNull { it.asSideContext() }, activePrompt)

    /**
     * Sends a side conversation message with the chosen model: [text], or the side composer's text when it is null. It
     * doesn't wait for or stop a main chat run. Text that can't be sent yet is left in the side composer.
     */
    fun sendSide(text: String? = null) {
        if ((text ?: side.prompt).isBlank()) return
        fun fail(message: String?) {
            text?.let(side::keepPrompt)
            message?.let(side::fail)
        }
        if (isLoading) return fail(null)
        val model = selectedModel ?: return fail(
            if (catalogLoading) "Loading models…" else "Open Models to choose a model.")
        // The selected model's own provider and key: OpenRouter or OpenAI (direct).
        val target = try {
            SideTarget.from(conversationTarget(config, model.id))
        } catch (e: ConversationSetupException) {
            return fail(e.message?.redactModelKeys(config))
        }
        side.send(target, if (side.includeMainContext) mainChatContextForSide() else null,
            textModerator?.takeIf { config.enableModeration }, text)
    }

    /** Every slash command: the built-in ones and one per enabled skill, the app guide included. */
    internal val slashCommands: List<SlashCommand>
        get() = SlashCommands.commands(listOfNotNull(builtInGuide) + config.savedSkills)

    /**
     * Runs a slash command typed in the main composer. Returns null when [text] isn't a command, so it goes to the
     * main chat as usual. The side conversation, a new chat and the mode switch run here and clear the composer. For
     * a sheet to open (models, skills, Decisions, the guide) the composer is cleared and the action comes back for the
     * screen to open it. A skill command comes back as [SlashAction.Skill] with the composer untouched: the screen
     * sends it like any message, and [send] adds the skill.
     */
    /** Says that a command which changes the chat has to wait for the running reply. */
    internal fun showBusyForCommand() {
        turnError = BUSY_FOR_COMMAND
    }

    internal fun runSlashCommand(text: String): SlashAction? {
        val typed = SlashCommands.parse(text, slashCommands) ?: return null
        val action = typed.command.action
        if (action == SlashAction.Skill) return action
        promptText = ""
        when (action) {
            SlashAction.Side -> {
                side.open()
                if (typed.argument.isNotEmpty()) sendSide(typed.argument)
            }
            SlashAction.Conversation -> {
                if (activePrompt != null) turnError = BUSY_FOR_COMMAND else openConversation()
            }
            SlashAction.New, SlashAction.Agent, SlashAction.Chat -> when {
                activePrompt != null -> turnError = BUSY_FOR_COMMAND
                action == SlashAction.New -> newConversation()
                else -> setChatMode(action == SlashAction.Chat)
            }
            else -> Unit
        }
        return action
    }

    init {
        viewModelScope.launch {
            val (savedConfig, savedWorkspace, guide) = withContext(Dispatchers.IO) {
                val profile = runCatching { storage.loadConfig() }
                Triple(profile, runCatching { loadChats(profile.getOrThrow()) }, runCatching {
                    application.assets.open("skills/$GUIDE_NAME/SKILL.md").bufferedReader().use {
                        parseSkill(it.readText()).copy(enabled = true)
                    }
                }.getOrNull())
            }
            builtInGuide = guide
            withContext(Dispatchers.IO) { runCatching { mediaStore.pruneDrafts() } }
            savedConfig.onSuccess {
                config = it
                recentModels = storage.recentModels()
                if (it.enableModeration && textModerator is ContentModerator) {
                    LiteRtInitializer.initialize(application)
                }
            }.onFailure {
                storageError = "Android could not read the saved API key. Open Settings to enter it again."
            }
            savedWorkspace.onSuccess { (saved, index) ->
                showWorkspace(saved)
                library = index
            }.onFailure {
                if (savedConfig.isSuccess) storageError = "Android could not read the chat library."
            }
            isLoading = false
            ready.complete(Unit)
            refreshModels()
            refreshWorkspaces()
        }
    }

    /**
     * Reads the workspaces the management key can see, the API key's own workspace, the provider list and the
     * selected workspace's rules. Without a management key the app shows the API key's catalog unchanged.
     */
    fun refreshWorkspaces() {
        workspaceJob?.cancel()
        val managementKey = config.managementKey
        val apiKey = config.apiKey
        workspaceError = null
        if (managementKey.isBlank()) {
            workspaces = emptyList()
            workspaceRules = null
            hostedModelIds = null
            workspaceLoading = false
            return
        }
        workspaceLoading = true
        workspaceJob = viewModelScope.launch {
            try {
                keyWorkspaceId = if (apiKey.isBlank()) null else runCatching { client.keyInfo(apiKey).workspaceId }
                    .onFailure { if (it is CancellationException) throw it }.getOrNull()
                workspaces = client.listWorkspaces(managementKey)
                if (providerList.isEmpty()) {
                    providerList = runCatching { client.providers(apiKey.ifBlank { managementKey }) }
                        .onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
                }
                loadWorkspaceRules()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                workspaceError = managementError(e)
            } finally {
                if (kotlin.coroutines.coroutineContext[Job]?.isCancelled != true) workspaceLoading = false
            }
        }
    }

    private fun managementError(e: Throwable): String = when ((e as? ApiStatusException)?.code) {
        401 -> "OpenRouter didn't accept the management key. Check it, or create a new one in OpenRouter's settings."
        403 -> "This management key can't see that workspace. Organization workspaces need an admin's management key."
        else -> e.userMessage(config.managementKey)
    }

    private suspend fun loadWorkspaceRules() {
        val workspace = selectedWorkspace
        val guardrailId = workspace?.defaultGuardrailId
        if (guardrailId == null) {
            workspaceRules = null
            hostedModelIds = null
            if (workspace != null) workspaceError = "OpenRouter didn't return a default guardrail for ${workspace.name}."
            return
        }
        workspaceRules = client.guardrailRules(config.managementKey, guardrailId)
        updateHostedModels()
    }

    /** Finds which models the shown providers host, for the provider half of the workspace filter. */
    private suspend fun updateHostedModels() {
        val rules = workspaceRules
        val apiKey = config.apiKey.ifBlank { config.managementKey }
        hostedModelIds = if (rules?.hasProviderRules != true || providerList.isEmpty()) null else try {
            client.modelIdsHostedBy(apiKey, shownProviderNames(rules, providerList))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            workspaceError = "Models couldn't be filtered by provider. ${e.userMessage(apiKey)}"
            null
        }
    }

    /** Loads the whole catalog for the model list in the workspace panel. */
    suspend fun loadFullCatalog() {
        if (fullCatalog.isNotEmpty()) return
        val key = config.apiKey.ifBlank { config.managementKey }
        if (key.isBlank()) return
        fullCatalog = client.fullCatalog(key)
    }

    internal suspend fun saveActivityManagementKey(key: String) {
        ready.await()
        settingsMutex.withLock {
            val updated = config.copy(activityManagementKey = key.trim())
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { storage.saveConfig(updated) }
                config = updated
            }
        }
    }

    /** Saves a management key after checking that OpenRouter lists workspaces with it. */
    suspend fun saveManagementKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isNotEmpty()) {
            try {
                client.listWorkspaces(trimmed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException(if ((e as? ApiStatusException)?.code == 401 || (e as? ApiStatusException)?.code == 403)
                    "OpenRouter didn't accept that management key." else e.userMessage(trimmed))
            }
        }
        saveSettings(config.copy(managementKey = trimmed, workspaceId = if (trimmed.isEmpty()) "" else config.workspaceId))
        refreshWorkspaces()
    }

    /**
     * Switches workspace. The app keeps the API key it was using under that key's workspace, and switches to the
     * API key saved for the new workspace, if any, so chats are billed and filtered there.
     */
    suspend fun selectWorkspace(id: String) {
        val previous = config
        var keys = previous.workspaceKeys
        val current = keyWorkspaceId
        if (current != null && previous.apiKey.isNotBlank() && keys[current] != previous.apiKey) {
            keys = keys + (current to previous.apiKey)
        }
        val apiKey = keys[id] ?: previous.apiKey
        saveSettings(previous.copy(workspaceId = id, workspaceKeys = keys, apiKey = apiKey))
        if (apiKey != previous.apiKey) keyWorkspaceId = id
        workspaceError = null
        workspaceLoading = true
        try {
            loadWorkspaceRules()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            workspaceError = managementError(e)
        } finally {
            workspaceLoading = false
        }
    }

    /** Saves an API key for a workspace after OpenRouter confirms it belongs there, and uses it if selected. */
    suspend fun saveWorkspaceKey(workspaceId: String, key: String) {
        val trimmed = key.trim()
        require(trimmed.isNotEmpty()) { "Paste an API key from this workspace." }
        val info = try {
            client.keyInfo(trimmed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.userMessage(trimmed))
        }
        if (info.isManagementKey) throw IllegalArgumentException("That's a management key. Paste a regular API key.")
        if (info.workspaceId != null && info.workspaceId != workspaceId) {
            val owner = workspaces.firstOrNull { it.id == info.workspaceId }?.name ?: "another workspace"
            throw IllegalArgumentException("That key belongs to $owner.")
        }
        val selected = workspaceId == activeWorkspaceId
        saveSettings(config.copy(workspaceKeys = config.workspaceKeys + (workspaceId to trimmed),
            apiKey = if (selected) trimmed else config.apiKey))
        if (selected) keyWorkspaceId = workspaceId
    }

    /** Stores new provider and model rules on the selected workspace's default guardrail. */
    suspend fun saveWorkspaceRules(next: GuardrailRules) {
        val guardrailId = selectedWorkspace?.defaultGuardrailId ?: throw IllegalStateException("Choose a workspace first.")
        next.problem()?.let { throw IllegalArgumentException(it) }
        rulesSaving = true
        try {
            workspaceRules = try {
                client.updateGuardrailRules(config.managementKey, guardrailId, next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException(managementError(e))
            }
            updateHostedModels()
            refreshModels()
        } finally {
            rulesSaving = false
        }
    }

    /**
     * The price OpenRouter would charge for [modelId] with these routing settings, as one line. The workspace's
     * provider rules count only when chats run in that workspace.
     */
    suspend fun routedPriceFor(modelId: String, sdk: SdkSettings): String {
        if (isOpenAiModel(modelId)) return "Billed by OpenAI at OpenAI's prices. OpenRouter routing doesn't apply."
        val endpoints = modelEndpoints(modelId)
        val rules = workspaceRules?.takeIf { keyWorkspaceId == null || keyWorkspaceId == activeWorkspaceId }
        val price = routedPrice(endpoints, sdk, rules)
            ?: return "No allowed provider serves this model with these routing settings."
        return "${price.mode}: ${routedPriceLabel(price)}"
    }

    /** The endpoints that serve a model, cached for the session. */
    suspend fun modelEndpoints(modelId: String): List<ModelEndpoint> {
        val key = withoutRoutingVariant(modelId)
        endpointCache[key]?.let { return it }
        val apiKey = config.apiKey
        return client.modelEndpoints(apiKey, key).also { endpointCache[key] = it }
    }

    fun refreshModels(clear: Boolean = false) {
        catalogJob?.cancel()
        val settings = config
        val key = settings.apiKey
        val openAiKey = settings.openAiKey
        if (clear || key.isBlank()) catalogModels = emptyList()
        if (clear || openAiKey.isBlank()) openAiModels = emptyList()
        catalogError = null
        catalogLoading = providerReady
        if (!providerReady) return
        catalogJob = viewModelScope.launch {
            try {
                val errors = mutableListOf<String>()
                coroutineScope {
                    fun load(
                        name: String,
                        prefix: String,
                        models: suspend () -> List<CatalogModel>,
                        publish: (List<CatalogModel>) -> Unit,
                    ) = launch {
                        try {
                            val list = models()
                            coroutineContext.ensureActive()
                            publish(list)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            coroutineContext.ensureActive()
                            errors += (prefix + e.userMessage("", name)).redactModelKeys(settings)
                            catalogError = errors.joinToString(" ")
                        }
                    }
                    if (key.isNotBlank()) load("OpenRouter", "", { client.availableModels(key) }) { list ->
                        catalogModels = list
                    }
                    if (openAiKey.isNotBlank()) load("OpenAI", "OpenAI models couldn't load. ", { openAi.models(openAiKey) }) {
                        openAiModels = it
                    }
                }
            } finally {
                if (coroutineContext[Job]?.isCancelled != true) catalogLoading = false
            }
        }
    }

    /** Checks an OpenAI key by reading OpenAI's model list with it. */
    suspend fun validateOpenAiKey(key: String) {
        try {
            openAi.validateKey(key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.userMessage(key).redact(key))
        }
    }

    fun chooseModel(model: CatalogModel) {
        if (isLoading || isSavingSettings || isWorkingChat || isModerating || activePrompt != null ||
            model !in availableModels || config.isModelDisabled(model.id) || (model.outputModalities.isNotEmpty() && "text" !in model.outputModalities) ||
            (!chatMode && config.agentToolsEnabled() && !model.supportsTools)) return
        changeModelSettings { it.copy(model = model.id) }
    }

    internal fun chooseImageModel(model: CatalogModel, onSaved: () -> Unit) {
        if (model !in imageModels || config.isModelDisabled(model.id)) return
        changeModelSettings(onSaved) { it.copy(imageModel = model.id) }
    }

    internal fun setModelDisabled(id: String, disabled: Boolean) = changeModelSettings {
        it.copy(disabledModels = if (disabled) it.disabledModels + id else it.disabledModels - id,
            imageModel = it.imageModel.takeUnless { selected -> disabled && selected == id }.orEmpty())
    }

    private fun changeModelSettings(onSaved: () -> Unit = {}, update: (AgentConfig) -> AgentConfig) {
        viewModelScope.launch {
            if (isSavingSettings || isLoading || isWorkingChat || isModerating || isGeneratingImage ||
                activePrompt != null || isExporting) return@launch
            try {
                saveSettings(update(config))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                storageError = "Android could not save model preferences."
                return@launch
            }
            onSaved()
        }
    }

    private fun rememberModel(id: String) {
        val updated = listOf(id) + recentModels.filterNot { it == id }
        if (updated == recentModels) return
        recentModels = updated
        storage.saveRecentModels(updated)
    }

    internal fun refreshImageModels(force: Boolean = false) {
        if (!openRouterReady || (!force && (imageCatalogLoading || imageModels.isNotEmpty()))) return
        imageCatalogJob?.cancel()
        if (force) imagePrices = emptyMap()
        val key = config.apiKey
        imageCatalogLoading = true
        imageCatalogError = null
        imageCatalogJob = viewModelScope.launch {
            try {
                imageModels = client.availableImageModels(key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                imageCatalogError = e.userMessage(key)
            } finally {
                if (kotlin.coroutines.coroutineContext[Job]?.isCancelled != true) imageCatalogLoading = false
            }
        }
    }

    internal suspend fun loadImagePrice(id: String) {
        if (id in imagePrices || !openRouterReady) return
        val key = config.apiKey
        val rate = try {
            client.imageModelPrice(key, id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (key == config.apiKey) imagePrices = imagePrices + (id to rate)
    }

    internal fun attachImages(uris: List<Uri>) {
        if (uris.isEmpty() || activePrompt != null || isImportingImages) return
        val owner = workspace.id
        val existing = attachedImages
        val imported = mutableListOf<ChatImage>()
        isImportingImages = true
        turnError = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    var remaining = MAX_CHAT_IMAGE_BYTES - existing.sumOf(images::size)
                    for (uri in uris.take(MAX_CHAT_IMAGES - existing.size)) {
                        val image = images.import(owner, uri, remaining)
                        imported += image
                        remaining -= images.size(image)
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { imported.forEach(images::delete) }
                throw e
            } catch (e: Exception) {
                if (owner == workspace.id) turnError = e.userMessage(config.apiKey)
            } finally {
                isImportingImages = false
            }
            if (owner == workspace.id) attachedImages = existing + imported
            else withContext(Dispatchers.IO) { imported.forEach(images::delete) }
        }
    }

    internal fun removeImage(image: ChatImage) {
        if (activePrompt != null || isImportingImages) return
        attachedImages = attachedImages - image
        if (image !in workspace.interruptedTurn?.images.orEmpty()) {
            viewModelScope.launch(Dispatchers.IO) { images.delete(image) }
        }
    }

    internal fun generateImage() {
        val prompt = imagePrompt.trim()
        val model = selectedImageModel ?: return
        if (prompt.isBlank() || !openRouterReady || isGeneratingImage || activePrompt != null ||
            isSavingSettings || isWorkingChat || isModerating || isLoading) return
        val settings = config
        isGeneratingImage = true
        imageGenerationError = null
        imageRun = viewModelScope.launch {
            try {
                if (settings.enableModeration && textModerator?.isSafe(prompt) == false) {
                    imageGenerationError = POLICY_PROMPT_BLOCKED
                    return@launch
                }
                rememberModel(model.id)
                val result = client.generateImages(settings.apiKey, model.id, prompt)
                val created = saveGeneratedImages(imageStudioOwner, result.generatedImages, studioImages)
                val previous = generatedImages
                generatedImages = created
                imageGenerationCost = result.usage?.cost
                withContext(Dispatchers.IO) { previous.forEach(studioImages::delete) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                imageGenerationError = e.userMessage(settings.apiKey)
            } finally {
                isGeneratingImage = false
            }
        }
    }

    internal fun cancelImageGeneration() { imageRun?.cancel() }

    private suspend fun saveGeneratedImages(
        owner: String, urls: List<String>, store: ChatImageStore = images,
    ): List<ChatImage> {
        if (urls.isEmpty()) return emptyList()
        val saved = mutableListOf<ChatImage>()
        try {
            return withContext(Dispatchers.IO) {
                urls.forEach { saved += store.generated(owner, it) }
                saved
            }
        } catch (e: Exception) {
            withContext(Dispatchers.IO + NonCancellable) { saved.forEach(store::delete) }
            throw e
        }
    }

    fun decideTool(approve: Boolean, answer: String = "") {
        val pending = approval ?: return
        approvals = approvals.drop(1)
        sdk.decide(pending.decision, approve, answer)
        notifyBackground()
    }

    /** Allows the pending tool now and every later call of the same tool until this run ends. */
    fun allowToolForRun() {
        val pending = approval?.takeIf { it.canAllowForRun } ?: return
        allowedForRun += pending.name
        val same = approvals.filter { it.canAllowForRun && it.name == pending.name }
        approvals = approvals.filterNot { it in same }
        same.forEach { sdk.decide(it.decision, true, "") }
        notifyBackground()
    }

    private fun receiveApproval(request: ToolApproval) {
        if (request.canAllowForRun && request.name in allowedForRun) {
            sdk.decide(request.decision, true, "")
            return
        }
        approvals = approvals + request
        notifyBackground()
    }

    internal fun decideGitHubReview(review: GitHubReview, approve: Boolean) {
        if (githubReview === review) githubDecision?.complete(approve)
    }

    private suspend fun reviewGitHub(review: GitHubReview, access: GitHubAgentAccess): String =
        withContext(Dispatchers.Main.immediate) {
            check(githubDecision == null) { "Another GitHub change is waiting for review." }
            val decision = CompletableDeferred<Boolean>()
            githubDecision = decision
            githubReview = review
            notifyBackground()
            val approved = try {
                decision.await()
            } finally {
                githubDecision = null
                githubReview = null
                notifyBackground()
            }
            check(approved) { "The user declined the GitHub change." }
            github.submit(review, access)
        }

    private val app get() = getApplication<Application>()

    /** Mirrors the live status, or a pending approval, into the ongoing run notification. */
    private fun notifyBackground() {
        val prompt = activePrompt ?: return
        val pending = approval
        val notice = if (githubReview != null) {
            RunNotice("GitHub change ready for review", "Open the app to see the details and decide.")
        } else if (pending != null) RunNotice(
            title = if (pending.asksUser) "The agent has a question" else "Allow ${pending.name}?",
            text = if (pending.asksUser) "${pending.name}. Open the app to answer."
                else (pending.url.ifBlank { pending.arguments }).take(400),
            approval = pending,
        ) else RunNotice("Working on: ${replyPreview(prompt, 60)}",
            progress?.status(runProviderName) ?: "Working")
        RunNotifications.update(notice)
    }

    private fun finishBackground(title: String, text: String) {
        if (miniAppBuilds.busy) {
            // A mini app is still being built, so the app stays in the foreground and the notice shows the build.
            RunNotifications.begin(app)
            RunNotifications.update(miniAppNotice(miniAppBuilds.pending.value.firstOrNull()))
        } else {
            AgentRunService.stop(app)
            RunNotifications.end(app)
        }
        if (!AppVisibility.visible) RunNotifications.finished(app, title, text, workspace.id)
    }

    /**
     * Sends a follow-up typed into the "reply ready" notification. It goes only when it would go exactly as if
     * typed in the app: the same chat is open, nothing is running and the message box is empty. Otherwise the
     * notification says why, so the reply is never lost without a word.
     */
    internal fun replyFromNotification(chatId: String?, text: String) {
        viewModelScope.launch {
            ready.await()
            val prompt = text.trim()
            if (prompt.isEmpty()) {
                RunNotifications.clearFinished(app)
                return@launch
            }
            val problem = when {
                chatId == null || workspace.id != chatId -> "That chat is no longer open. Open the app to reply."
                activePrompt != null || isModerating || isLoading || isWorkingChat || isSavingSettings || isImporting ->
                    "The agent is busy. Open the app to reply."
                promptText.isNotBlank() || pendingMedia.isNotEmpty() || attachedImages.isNotEmpty() || attachedFiles.isNotEmpty() ->
                    "You have an unsent message in the app. Open it to reply."
                else -> null
            }
            if (problem == null) {
                send(prompt)
                if (activePrompt != null || isModerating) {
                    // The run's own notification takes over from here.
                    RunNotifications.clearFinished(app)
                    return@launch
                }
                promptText = prompt
            }
            val reason = problem ?: ((turnError ?: "The reply could not be sent.") +
                " Your reply is in the app's message box.")
            RunNotifications.finished(app, "Reply not sent", reason, chatId)
        }
    }

    internal fun attachRuntime(host: FrameLayout) = sdk.attach(host)

    internal fun detachRuntime(host: FrameLayout) = sdk.detach(host)

    internal fun fileArea(projectId: String? = chatProject?.id) = ProjectFileArea(projectId, workspace.id)

    internal fun toggleWorkspaceFile(file: WorkspaceFileRef) {
        require(canAttachWorkspaceFiles) { "Turn on the hosted shell to attach workspace files." }
        val area = fileArea()
        require(file.filename.startsWith(area.remotePrefix)) { "Save a copy in this project before attaching it." }
        val selection = attachedFiles
        val next = if (selection.any { it.id == file.id }) selection.filterNot { it.id == file.id } else {
            require(selection.size < MAX_WORKSPACE_ATTACHMENTS) { "Attach up to 20 files per message." }
            selection + file
        }
        attachmentSelection = AttachmentSelection(area, workspaceTag(config), next)
    }

    internal fun detachWorkspaceFile(fileId: String) {
        val selection = attachmentSelection ?: return
        attachmentSelection = selection.copy(files = selection.files.filterNot { it.id == fileId })
    }

    internal fun clearWorkspaceAttachments() {
        if (activePrompt == null) attachmentSelection = null
    }

    internal suspend fun prepareFileArea(area: ProjectFileArea) {
        if (area.projectId == null && workspace.id == area.chatId && library.chats.none { it.id == area.chatId }) {
            saveWorkspace(scopedWorkspace(workspace))
        }
    }

    /** Sends the stopped message again. The stopped reply stays in the chat, and the new run can build on it. */
    fun retryTurn(toolsOff: Boolean = false) {
        val prompt = retryPrompt ?: return
        if (activePrompt != null) return
        val composer = promptText to pendingMedia
        pendingMedia = retryMedia
        send(prompt, toolsOff, retrySkill)
        if (activePrompt == null && !isModerating) {
            promptText = composer.first
            pendingMedia = composer.second
        }
    }

    /** Asks the agent to carry on after a stopped reply, from the work it had done. */
    fun continueTurn() {
        if (activePrompt != null || workspace.interruptedTurn == null) return
        val composer = promptText to pendingMedia
        pendingMedia = emptyList()
        send(CONTINUE_MESSAGE)
        if (activePrompt == null && !isModerating) {
            promptText = composer.first
            pendingMedia = composer.second
        }
    }

    /**
     * Shows the new turn and saves it with the chat straight away, marked as pending, so the message and the chat
     * survive the app closing mid-run. A stopped turn shown before it has already moved into [base]'s messages.
     */
    private suspend fun beginTurn(prompt: String, media: List<ChatMedia>, base: Workspace) {
        activePrompt = prompt
        activeMedia = media
        pendingMedia = emptyList()
        promptText = ""
        interrupted = null
        canContinue = false
        retryPrompt = null
        retryMedia = emptyList()
        retrySkill = null
        progress = AgentProgress(SystemClock.elapsedRealtime())
        RunNotifications.begin(app)
        notifyBackground()
        AgentRunService.start(app)
        val pending = scopedWorkspace(base.copy(interruptedTurn = InterruptedTurn(prompt, "", "", null,
            images = attachedImages, generateImage = generateInChat, media = media, pending = true, skill = activeSkill)))
        workspace = pending
        withContext(NonCancellable) {
            try {
                if (media.isNotEmpty()) withContext(Dispatchers.IO) { mediaStore.adopt(pending.id, media) }
                saveWorkspace(pending)
            } catch (_: Exception) {
                storageError = "Android could not save this message yet. It is still open on this screen."
            }
        }
    }

    /**
     * Sends [text] to the main chat. A message that starts with a skill's command ("/name request") is sent as the
     * request alone, with the skill's instructions added for this one reply. [skill] does the same for a resend.
     */
    fun send(text: String, toolsOff: Boolean = false, skill: String? = null) {
        val imageAttachments = attachedImages
        val generate = generateInChat
        val typedSkill = SlashCommands.parse(text, slashCommands)?.takeIf { it.command.action == SlashAction.Skill }
        val skillName = typedSkill?.command?.skill ?: skill
        val prompt = typedSkill?.let { SlashCommands.skillPrompt(skillName!!, it.argument) } ?: text.trim().ifBlank { if (imageAttachments.isNotEmpty() && !generate) "Describe the attached images." else "" }
        val sentMedia = pendingMedia
        if (isLoading || isSavingSettings || isWorkingChat || isModerating || isImporting || isImportingImages || isGeneratingImage || activePrompt != null ||
            (prompt.isBlank() && sentMedia.isEmpty())) return

        if (!providerReady) {
            turnError = "Add an API key in Settings before sending."
            return
        }
        // Reject impossible requests before any network call, keeping the prompt in the composer.
        commandProblem(prompt)?.let {
            turnError = it
            return
        }
        val model = selectedModel ?: run {
            turnError = if (catalogLoading) "Loading models…" else "Open Models to choose a model."
            return
        }
        if (generate && !openRouterReady) {
            turnError = "Add your OpenRouter API key before generating images."
            return
        }
        val imageModel = if (generate) selectedImageModel ?: run {
            turnError = "Choose an image generation model before sending."
            return
        } else null
        val directImage = generate && (toolsOff || chatMode || config.sdk.toolChoice == "none" || !model.supportsTools || isOpenAiModel(model.id))
        if (imageAttachments.isNotEmpty() && !directImage && !model.supportsImageInput) {
            turnError = "Choose an OpenRouter model with image input or remove the image attachments."
            return
        }
        if (directImage && imageAttachments.isNotEmpty() && imageModel?.supportsImageInput != true) {
            turnError = "Choose an image generation model that accepts reference images or remove the attachments."
            return
        }
        val usedSkill = skillName?.let { name ->
            (listOfNotNull(builtInGuide) + config.savedSkills).firstOrNull { it.enabled && it.name == name } ?: run {
                turnError = "No skill is named $name. Check Customize → Skills."
                return
            }
        }
        if (directImage && sentMedia.any { !it.isImage }) {
            turnError = "Image generation accepts image attachments. Remove other files before generating."
            return
        }
        attachmentProblem(sentMedia, if (directImage) checkNotNull(imageModel) else model)?.let {
            turnError = it
            return
        }
        val spoken = promptFromVoice && config.sdk.readVoiceReplies
        promptFromVoice = false
        // A reply that stopped stays in the chat: it moves into the messages before the next one is sent.
        val priorWorkspace = scopedWorkspace(workspace.withStoppedTurnKept())

        val area = fileArea()
        val noTools = toolsOff || chatMode
        val attachments = if (!noTools) attachedFiles else emptyList()
        if (attachments.isNotEmpty() && !canAttachWorkspaceFiles) {
            turnError = "Turn on the hosted shell or remove the file attachments before sending."
            return
        }
        val runFiles = OpenRouterRunFiles(
            projectFolder = area.relativeRoot.takeIf { area.projectId != null },
            projectSandbox = area.projectId?.let { projectSandboxId(it, config) },
            attachments = attachments,
            images = imageAttachments,
            generateImage = generate,
        )
        val brief = if (noTools) null else runCatching { files.store.preview(area, PROJECT_BRIEF_FILE).text }.getOrNull()
        val currentConfig = (if (noTools) config.withoutTools() else config).let { briefed ->
            if (brief.isNullOrBlank()) briefed else briefed.copy(systemInstructions = withProjectBrief(briefed.systemInstructions, brief))
        }.let { base ->
            if (usedSkill == null) base else base.copy(systemInstructions = listOf(base.systemInstructions.trim(),
                SlashCommands.skillInstructions(usedSkill, typedSkill?.argument
                    ?: prompt.takeUnless { it == SlashCommands.skillPrompt(usedSkill.name, "") }.orEmpty()))
                .filter(String::isNotBlank).joinToString("\n\n"))
        }
        val providerName = if (isOpenAiModel(model.id)) "OpenAI" else "OpenRouter"
        val activeModerator = textModerator?.takeIf { currentConfig.enableModeration }
        turnError = null
        activeSkill = usedSkill?.name
        if (activeModerator != null) isModerating = true else activePrompt = prompt

        running = viewModelScope.launch {
            if (activeModerator != null) {
                val promptSafe = try {
                    activeModerator.isSafe(prompt)
                } catch (e: CancellationException) {
                    isModerating = false
                    throw e
                } catch (_: Throwable) {
                    true
                }
                isModerating = false
                if (!promptSafe) {
                    turnError = POLICY_PROMPT_BLOCKED
                    if (!AppVisibility.visible) RunNotifications.finished(app, "Message not sent", POLICY_PROMPT_BLOCKED)
                    return@launch
                }
                if (activePrompt != null || isLoading || isSavingSettings || isWorkingChat) return@launch
            }
            val chatWasSaved = library.chats.any { it.id == priorWorkspace.id }
            runProviderName = providerName
            beginTurn(prompt, sentMedia, priorWorkspace)

            var finishedTitle = "Reply ready"
            var finishedText = "The agent finished."
            // A run that fails for a reason a fresh request can get past continues from its last checkpoint.
            var checkpoint: RunCheckpoint? = null
            var runSpace = priorWorkspace
            val earlier = mutableListOf<AgentRunResult>()
            var continues = 0
            // How many of those continued from a checkpoint, rather than resending a request that saved nothing.
            var resumes = 0
            // Replies that reached the output token limit and were continued in a follow-up request, in order.
            val cutOffParts = mutableListOf<AgentRunResult>()
            try {
                val gitHubAccess = if (noTools || currentConfig.sdk.toolChoice == "none") null
                    else area.projectId?.let { github.session(it) }
                rememberModel(model.id)
                val runMedia = withContext(Dispatchers.IO) {
                    sentMedia.map { item ->
                        RunMedia(item, if (item.kind == MEDIA_TEXT) {
                            mediaStore.find(priorWorkspace.id, item.file)?.readText()
                                ?: throw IOException("The attachment ${item.name} is no longer on this device.")
                        } else null)
                    }
                }
                var runPrompt = prompt
                var runConfig = currentConfig
                var reasoningRetried = false
                var outputContinues = 0
                // Attachments go with the first request, and again when that same request is resent.
                var sendMedia = true
                lateinit var sdkResult: SdkRunResult
                while (true) {
                    checkpoint = null
                    try {
                        sdkResult = if (directImage) {
                            val imageId = checkNotNull(imageModel).id
                            rememberModel(imageId)
                            val references = withContext(Dispatchers.IO) {
                                imageAttachments.map(images::dataUrl) + sentMedia.map { item ->
                                    val file = mediaStore.find(priorWorkspace.id, item.file)
                                        ?: throw IOException("The attachment ${item.name} is no longer on this device.")
                                    "data:${item.mimeType};base64," + android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
                                }
                            }
                            SdkRunResult(client.generateImages(currentConfig.apiKey, imageId, prompt, references), null)
                        } else sdk.run(runConfig, runSpace, runPrompt, model, availableModels, builtInGuide,
                            onUpdate = ::updateProgress, onApproval = ::receiveApproval,
                            files = runFiles.copy(github = gitHubAccess != null,
                                images = if (sendMedia) imageAttachments else emptyList(),
                                generateImage = generate && sendMedia,
                                media = if (sendMedia) runMedia else emptyList()),
                            onAppAction = if (currentConfig.sdk.toolChoice == "none") null else { name, args ->
                                executeAppAction(area, gitHubAccess, name, args)
                            },
                            onCheckpoint = { checkpoint = it })
                        // A reply cut off by the output token limit isn't what the model meant to say: ask it to go on
                        // from where it stopped, in the same conversation, and join the parts into one reply.
                        val cut = sdkResult.result
                        val lowered = if (cut.stopClass == StopClass.OUTPUT_CAP_REASONING && !reasoningRetried)
                            lowerReasoningEffort(runConfig.sdk.reasoning) else null
                        if (lowered != null && sdkResult.history != null) {
                            reasoningRetried = true
                            runConfig = runConfig.copy(sdk = runConfig.sdk.copy(reasoning = lowered))
                            if (cut.partialText != null) cutOffParts.add(cut.copy(assistantText = cut.partialText, notice = null))
                            else earlier.add(cut.copy(notice = null))
                            runSpace = runSpace.copy(sdkHistory = sdkResult.history, sdkState = sdkResult.state,
                                sdkIncludesImageContext = model.supportsImageInput,
                                containerId = if (area.projectId != null) runSpace.containerId
                                    else cut.discoveredContainerId ?: runSpace.containerId)
                            runPrompt = CUT_OFF_CONTINUE_PROMPT
                            sendMedia = false
                            resumes++
                            approvals = emptyList()
                            notifyBackground()
                            continue
                        }
                        if (cut.cutOff && outputContinues < MAX_CUT_OFF_CONTINUES && sdkResult.history != null) {
                            outputContinues++
                            cutOffParts.add(cut.copy(notice = null))
                            runSpace = runSpace.copy(sdkHistory = sdkResult.history, sdkState = sdkResult.state,
                                sdkIncludesImageContext = model.supportsImageInput,
                                containerId = if (area.projectId != null) runSpace.containerId
                                    else cut.discoveredContainerId ?: runSpace.containerId)
                            runPrompt = CUT_OFF_CONTINUE_PROMPT
                            sendMedia = false
                            resumes++
                            approvals = emptyList()
                            progress = progress?.extending(outputContinues, MAX_CUT_OFF_CONTINUES)
                            notifyBackground()
                            continue
                        }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val step = recoveryStep(e, checkpoint, continues)
                        if (step == RunRecoveryStep.Stop) throw e
                        continues++
                        if (step is RunRecoveryStep.Continue) {
                            val saved = step.checkpoint
                            saved.partial?.let(earlier::add)
                            runSpace = runSpace.copy(sdkHistory = saved.history, sdkState = null,
                                sdkIncludesImageContext = model.supportsImageInput,
                                containerId = if (area.projectId != null) runSpace.containerId
                                    else saved.partial?.discoveredContainerId ?: runSpace.containerId)
                            val reason = e.userMessage("", providerName).redactModelKeys(currentConfig)
                            runPrompt = continuePrompt(reason)
                            sendMedia = false
                            resumes++
                        }
                        // A Resend sends the same request again, with the same prompt, history and attachments.
                        approvals = emptyList()
                        progress = progress?.continuing(continues, MAX_AUTO_CONTINUES)
                        notifyBackground()
                        // After a switch from Wi-Fi to mobile data, wait for the new network before sending again.
                        waitForNetwork(RunEnvironment::networkReady)
                    }
                }
                val result = mergeContinuedRun(earlier, sdkResult.result, continues, cutOffParts)
                result.modelUsed?.takeIf { used -> availableModels.any { it.id == used } }?.let(::rememberModel)
                if (result.generatedImages.isNotEmpty()) currentConfig.imageModel.takeIf { it.isNotBlank() }?.let(::rememberModel)

                val responseSafe = if (activeModerator != null) {
                    try {
                        activeModerator.isSafe(result.assistantText)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        true
                    }
                } else {
                    true
                }
                val assistantEntry = if (responseSafe) {
                    val created = saveGeneratedImages(priorWorkspace.id, result.generatedImages)
                    finishedText = if (created.isNotEmpty()) "Your image is ready." else replyPreview(result.assistantText)
                    ChatEntry(
                        isUser = false, text = result.assistantText,
                        reasoningSummary = if (currentConfig.sdk.saveReasoning) {
                            progress?.summary?.ifBlank { null } ?: result.reasoningSummary
                        } else null,
                        shellSteps = result.shellSteps, searchQueries = result.searchQueries,
                        citations = (result.citations + progress?.sources.orEmpty()).distinctBy { it.url },
                        usage = result.usage, modelUsed = result.modelUsed,
                        stopClass = result.stopClass,
                        notice = listOfNotNull(result.notice,
                            if (generate && created.isEmpty() && result.media.none { it.isImage }) "OpenRouter did not return an image." else null,
                            if (noTools) null else skippedToolsNotice(currentConfig.skippedCustomTools()))
                            .joinToString("\n").ifBlank { null },
                        media = result.media,
                        tokensPerSecond = progress?.rate?.finished(SystemClock.elapsedRealtime())?.averageTokensPerSecond,
                        durationMillis = progress?.let { SystemClock.elapsedRealtime() - it.started },
                        contextPercent = progress?.context?.percent,
                        step = progress?.step,

                        toolActivity = progress?.tools.orEmpty().map {
                            ToolActivity(it.name, it.status, it.detail)
                        },
                        images = created,
                    )
                } else {
                    // Images from a reply that failed moderation are not kept.
                    if (result.media.isNotEmpty()) withContext(Dispatchers.IO + NonCancellable) {
                        result.media.forEach { runCatching { mediaStore.find(priorWorkspace.id, it.file)?.delete() } }
                    }
                    finishedText = POLICY_RESPONSE_WARNING
                    ChatEntry(
                        isUser = false,
                        text = POLICY_RESPONSE_WARNING,
                        usage = result.usage,
                        modelUsed = result.modelUsed,
                        isModerated = true,
                    )
                }
                if (!directImage && attachments.isNotEmpty()) attachmentSelection = null
                if (sentMedia.isNotEmpty()) withContext(Dispatchers.IO + NonCancellable) {
                    runCatching {
                        mediaStore.adopt(priorWorkspace.id, sentMedia)
                        mediaStore.discardDrafts(sentMedia)
                    }
                }
                attachedImages = emptyList()
                generateInChat = false
                val unusedDrafts = priorWorkspace.interruptedTurn?.images.orEmpty() - imageAttachments.toSet()
                val messages = priorWorkspace.messages + listOf(
                    ChatEntry(isUser = true, text = prompt, media = sentMedia, skill = usedSkill?.name, images = imageAttachments),

                    assistantEntry,
                )
                val stopped = if (responseSafe && result.stopClass in setOf(StopClass.OUTPUT_CAP_CUT,
                    StopClass.OUTPUT_CAP_REASONING, StopClass.CONTEXT_OVERFLOW)) {
                    InterruptedTurn(prompt = prompt,
                        reply = if (result.stopClass == StopClass.OUTPUT_CAP_REASONING && cutOffParts.isEmpty())
                            result.partialText.orEmpty() else result.assistantText,
                        reasoningSummary = assistantEntry.reasoningSummary.orEmpty(), error = result.notice,
                        media = sentMedia, images = imageAttachments, generateImage = generate, history = sdkResult.history,
                        containerId = if (area.projectId == null) result.discoveredContainerId ?: runSpace.containerId else null,
                        shellSteps = result.shellSteps, searchQueries = result.searchQueries,
                        citations = assistantEntry.citations, toolActivity = assistantEntry.toolActivity,
                        generated = result.media, usage = result.usage, skill = usedSkill?.name,
                        stopClass = result.stopClass)
                } else null
                val finished = scopedWorkspace(priorWorkspace.copy(
                    messages = if (stopped != null) priorWorkspace.messages else messages,
                    containerId = if (area.projectId != null) priorWorkspace.containerId
                        else if (responseSafe) result.discoveredContainerId ?: runSpace.containerId
                        else runSpace.containerId,
                    sdkHistory = if (responseSafe && stopped == null) sdkResult.history else priorWorkspace.sdkHistory,
                    sdkState = if (responseSafe && stopped == null) sdkResult.state else priorWorkspace.sdkState,
                    sdkIncludesImageContext = if (responseSafe) model.supportsImageInput else priorWorkspace.sdkIncludesImageContext,
                    interruptedTurn = stopped,

                ))
                workspace = finished
                if (stopped != null) {
                    turnError = stopped.error
                    finishedTitle = "Reply stopped"
                    interrupted = stoppedProgress(stopped, SystemClock.elapsedRealtime())
                    canContinue = true
                    retryPrompt = prompt
                    retryMedia = sentMedia
                    retrySkill = usedSkill?.name
                }
                if (spoken && responseSafe) replyToSpeak = assistantEntry
                try {
                    saveWorkspace(finished)
                    if (unusedDrafts.isNotEmpty()) withContext(Dispatchers.IO) { unusedDrafts.forEach(images::delete) }
                    storageError = null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    storageError = "Android could not save this reply. It is still open on this screen."
                }
            } catch (e: CancellationException) {
                finishedTitle = "Run stopped"
                finishedText = turnError ?: "The run was stopped."
                // Stopped by the user, or because the app closed: either way the work so far stays in the chat.
                keepInterrupted(prompt, turnError ?: "The run stopped because the app closed.", checkpoint,
                    earlier + cutOffParts, runSpace, continues, resumes, keepContainer = area.projectId == null, chatWasSaved)
                throw e
            } catch (e: Exception) {
                turnError = e.userMessage("", providerName).redactModelKeys(currentConfig)
                finishedTitle = "The agent could not finish"
                finishedText = turnError ?: "The run failed."
                keepInterrupted(prompt, turnError, checkpoint, earlier + cutOffParts, runSpace, continues, resumes,
                    keepContainer = area.projectId == null, chatWasSaved)
            } finally {
                activePrompt = null
                activeMedia = emptyList()
                activeSkill = null
                progress = null
                approvals = emptyList()
                allowedForRun.clear()
                finishBackground(finishedTitle, finishedText)
            }
        }
    }

    private suspend fun executeAppAction(
        area: ProjectFileArea, gitHubAccess: GitHubAgentAccess?, name: String, args: JSONObject,
    ): JSONObject {
        if (name in builtinAppActions) {
            return withContext(Dispatchers.IO) { builtinTools.handle(area, files.store, name, args) }
        }
        if (name in githubActions) {
            check(gitHubAccess != null && gitHubAccess.project == area.projectId) {
                "GitHub tools are unavailable in this chat."
            }
            return github.performAction(gitHubAccess, name, args, ::reviewGitHub)
        }
        if (name in projectFileActions) {
            if (name in setOf("write_project_file", "edit_project_file", "write_project_bytes", "archive_tool_output")) prepareFileArea(area)
            return withContext(Dispatchers.IO) { files.store.performAction(area, name, args) }
        }
        return settingsMutex.withLock {
            val change = prepareResourceAction(config, name, args)
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { storage.saveConfig(change.config) }
                config = change.config
            }
            change.result
        }
    }

    /** Shows or hides reasoning. Works during a run, because it changes only what the app displays. */
    fun setShowReasoning(show: Boolean) {
        if (config.sdk.showReasoning == show) return
        viewModelScope.launch {
            settingsMutex.withLock {
                val next = config.copy(sdk = config.sdk.copy(showReasoning = show))
                config = next
                try {
                    withContext(Dispatchers.IO) { storage.saveConfig(next) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    storageError = "Android could not save the reasoning setting."
                }
            }
        }
    }

    /** Remembers the decision model last used in the Decisions pane, so the agent's decision tool uses it too. */
    fun setDecisionModel(id: String) {
        val model = id.trim().takeUnless { it == DEFAULT_DECISION_MODEL }.orEmpty()
        if (config.decisionModel == model) return
        viewModelScope.launch {
            settingsMutex.withLock {
                val next = config.copy(decisionModel = model)
                config = next
                try {
                    withContext(Dispatchers.IO) { storage.saveConfig(next) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    storageError = "Android could not save the decision model."
                }
            }
        }
    }

    /** Renders replies as Markdown or as raw text. Works during a run, because it changes only what the app displays. */
    fun setRenderMarkdown(render: Boolean) {
        if (config.sdk.renderMarkdown == render) return
        viewModelScope.launch {
            settingsMutex.withLock {
                val next = config.copy(sdk = config.sdk.copy(renderMarkdown = render))
                config = next
                try {
                    withContext(Dispatchers.IO) { storage.saveConfig(next) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    storageError = "Android could not save the Markdown setting."
                }
            }
        }
    }

    /** Reads replies to dictated prompts aloud, or stops doing so. Changes only what the app does with replies. */
    fun setReadVoiceReplies(read: Boolean) {
        if (config.sdk.readVoiceReplies == read) return
        viewModelScope.launch {
            settingsMutex.withLock {
                val next = config.copy(sdk = config.sdk.copy(readVoiceReplies = read))
                config = next
                try {
                    withContext(Dispatchers.IO) { storage.saveConfig(next) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    storageError = "Android could not save the read-aloud setting."
                }
            }
        }
    }

    private fun updateProgress(updates: List<RunUpdate>) {
        progress = progress?.apply(updates, SystemClock.elapsedRealtime())
        notifyBackground()
    }

    /**
     * Keeps a turn that failed or was stopped: the user's message, the text and tool work so far, and a checkpoint
     * to continue from. It shows below the chat and moves into the messages when the next message is sent. A turn
     * that failed before anything happened goes back to the composer instead, as if it was never sent.
     */
    private suspend fun keepInterrupted(
        prompt: String, error: String?, checkpoint: RunCheckpoint?, earlier: List<AgentRunResult>,
        runSpace: Workspace, continues: Int, resumes: Int, keepContainer: Boolean, chatWasSaved: Boolean,
    ) {
        val media = activeMedia
        val partial = progress?.stopped()
        val parts = earlier + listOfNotNull(checkpoint?.partial)
        // After a resume, the run's history already holds this turn; a resend left it as the chat had it.
        val history = checkpoint?.history ?: runSpace.sdkHistory.takeIf { resumes > 0 }
        val didWork = partial != null && (partial.answer.isNotBlank() || partial.summary.isNotBlank() ||
            partial.tools.isNotEmpty()) || parts.isNotEmpty() || continues > 0
        val base = workspace.copy(interruptedTurn = null)
        if (!didWork) {
            // Anything typed into the composer since the message was sent stays.
            if (promptText.isBlank()) promptText = activeSkill?.let { SlashCommands.commandText(it, prompt) } ?: prompt
            if (pendingMedia.isEmpty()) pendingMedia = media
            workspace = scopedWorkspace(base)
            withContext(NonCancellable) {
                try {
                    if (base.messages.isNotEmpty() || chatWasSaved) saveWorkspace(workspace) else {
                        // A chat that only existed for this message, which failed at once, isn't kept empty.
                        val scope = chatScope(config)
                        library = withContext(Dispatchers.IO) {
                            chats.deleteChat(scope, base.id)
                            chats.library(scope)
                        }
                    }
                } catch (_: Exception) {
                    storageError = "Android could not save the chat."
                }
            }
            return
        }
        retryPrompt = prompt
        retryMedia = media
        retrySkill = activeSkill
        interrupted = partial
        val unusedDrafts = workspace.interruptedTurn?.images.orEmpty() - attachedImages.toSet()
        canContinue = true
        val turn = InterruptedTurn(
            prompt = prompt,
            images = attachedImages,
            generateImage = generateInChat,
            reply = partial?.answer.orEmpty(),
            reasoningSummary = if (config.sdk.saveReasoning) partial?.summary.orEmpty() else "",
            error = error,
            media = media,
            history = history,
            containerId = if (keepContainer) parts.lastOrNull { it.discoveredContainerId != null }?.discoveredContainerId
                ?: runSpace.containerId.takeIf { continues > 0 } else null,
            shellSteps = parts.flatMap { it.shellSteps },
            searchQueries = parts.flatMap { it.searchQueries }.distinct(),
            citations = (parts.flatMap { it.citations } + partial?.sources.orEmpty()).distinctBy { it.url },
            toolActivity = partial?.tools.orEmpty().map { ToolActivity(it.name, it.status, it.detail) },
            generated = parts.flatMap { it.media },
            usage = partial?.usage,
            stopClass = classifyStop(null, null, error),
        )
        val snapshot = scopedWorkspace(base.copy(interruptedTurn = turn))

        workspace = snapshot
        withContext(NonCancellable) {
            try {
                saveWorkspace(snapshot)
                if (unusedDrafts.isNotEmpty()) withContext(Dispatchers.IO) { unusedDrafts.forEach(images::delete) }
            } catch (_: Exception) {
                storageError = "Android could not save the interrupted reply."
            }
        }
    }

    /** Adds photos or files to the composer. Each is copied into app storage, so the picker's access can end. */
    fun attach(uris: List<Uri>) {
        if (uris.isEmpty() || isImporting || activePrompt != null || isLoading) return
        isImporting = true
        viewModelScope.launch {
            try {
                val (added, problem) = importMedia(uris)
                pendingMedia = (pendingMedia + added).distinctBy { it.file }
                turnError = problem
            } finally {
                isImporting = false
            }
        }
    }

    private suspend fun importMedia(uris: List<Uri>): Pair<List<ChatMedia>, String?> = withContext(Dispatchers.IO) {
        val room = MAX_ATTACHMENTS - pendingMedia.size
        val added = mutableListOf<ChatMedia>()
        var problem: String? = if (uris.size > room) "Attach at most $MAX_ATTACHMENTS files to one message." else null
        for (uri in uris.take(maxOf(0, room))) {
            try {
                added += importer.import(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "Android could not attach that file."
            }
        }
        added to problem
    }

    fun removeAttachment(item: ChatMedia) {
        if (activePrompt != null) return
        pendingMedia = pendingMedia.filter { it.file != item.file }
        viewModelScope.launch(Dispatchers.IO) { runCatching { mediaStore.discardDrafts(listOf(item)) } }
    }

    /** The stored file behind a message's photo or document, or null when it is gone. */
    internal fun mediaFile(item: ChatMedia): File? = mediaStore.find(workspace.id, item.file)

    /**
     * Takes text, photos or files shared from another app. They open in a new chat, ready to send.
     * Called from the activity while it still holds access to the shared files.
     */
    fun receiveShare(text: String?, uris: List<Uri>) {
        viewModelScope.launch {
            ready.await()
            if (activePrompt != null || isModerating || isWorkingChat || isSavingSettings || isImporting) {
                turnError = "Wait for the current reply, then share again."
                return@launch
            }
            isImporting = true
            val (added, problem) = try {
                importMedia(uris)
            } finally {
                isImporting = false
            }
            val fill = {
                promptText = listOf(promptText.trim(), text?.trim().orEmpty()).filter { it.isNotEmpty() }
                    .joinToString("\n\n")
                pendingMedia = (pendingMedia + added).distinctBy { it.file }
                turnError = problem
            }
            if (workspace.messages.isEmpty() && workspace.interruptedTurn == null) {
                fill()
                return@launch
            }
            chatAction { scope ->
                val fresh = scopedWorkspace(Workspace(chatMode = workspace.chatMode))
                withContext(Dispatchers.IO) { chats.save(scope, fresh, chatProject?.id) }
                showWorkspace(fresh)
                fill()
            }
        }
    }

    fun cancelTurn() {
        if (activePrompt == null) return
        turnError = "Stopped waiting. $runProviderName may still finish the submitted request."
        running?.cancel()
    }

    /** Switches this chat between chat mode and agent mode. New chats keep the mode of the chat they replace. */
    fun setChatMode(chat: Boolean) = chatAction { scope ->
        if (workspace.chatMode == chat) return@chatAction
        val next = workspace.copy(chatMode = chat)
        workspace = next
        if (next.messages.isNotEmpty() || library.chats.any { it.id == next.id }) {
            withContext(Dispatchers.IO + NonCancellable) { chats.save(scope, next) }
        }
    }

    fun newConversation(projectId: String? = chatProject?.id) = chatAction { scope ->
        val fresh = scopedWorkspace(Workspace(chatMode = workspace.chatMode))
        withContext(Dispatchers.IO) { chats.save(scope, fresh, projectId) }
        showWorkspace(fresh)
    }

    fun openChat(id: String) = chatAction { scope ->
        val saved = withContext(Dispatchers.IO) { chats.open(scope, id) }
        showWorkspace(restoreWorkspace(config, saved))
    }

    fun renameChat(id: String, name: String) = chatAction { scope ->
        withContext(Dispatchers.IO) { chats.renameChat(scope, id, name) }
    }

    fun moveChat(id: String, projectId: String?) = chatAction { scope ->
        withContext(Dispatchers.IO) { chats.moveChat(scope, id, projectId) }
    }

    fun deleteChat(id: String) = chatAction { scope ->
        val replaceCurrent = workspace.id == id
        val next = withContext(Dispatchers.IO) {
            chats.deleteChat(scope, id)
            images.deleteOwner(id)
            runCatching { mediaStore.deleteChat(id) }

            if (replaceCurrent) chats.active(scope) else null
        }
        if (replaceCurrent) showWorkspace(next?.let { restoreWorkspace(config, it) } ?: Workspace())
    }

    fun addProject(name: String) = chatAction {
        val area = fileArea(UUID.randomUUID().toString())
        withContext(Dispatchers.IO) {
            files.store.ensure(area)
            chats.addProject(name, checkNotNull(area.projectId))
        }
    }

    fun renameProject(id: String, name: String) = chatAction {
        withContext(Dispatchers.IO) { chats.renameProject(id, name) }
    }

    fun deleteProject(id: String) = chatAction {
        github.disconnect(id)
        withContext(Dispatchers.IO) { chats.deleteProject(id) }
    }

    fun detachSandbox() = chatAction {
        if (chatProject != null) return@chatAction
        val reset = scopedWorkspace(workspace.copy(sessionId = UUID.randomUUID().toString(),
            containerId = null, sdkHistory = null, sdkState = null))
        saveWorkspace(reset)
        workspace = reset
    }

    private fun chatAction(action: suspend (ChatScope) -> Unit) {
        if (activePrompt != null || isLoading || isSavingSettings || isWorkingChat || isExporting || isModerating || isGeneratingImage || isImportingImages) return
        val scope = chatScope(config)
        isWorkingChat = true
        viewModelScope.launch {
            try {
                action(scope)
                library = withContext(Dispatchers.IO) { chats.library(scope) }
                storageError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                storageError = if (e is IllegalArgumentException) e.message else "Android could not update the chat library."
            } finally {
                isWorkingChat = false
            }
        }
    }

    /**
     * Creating with AI calls the selected model on its own provider (OpenRouter, OpenAI (direct) or a saved provider),
     * so it needs that provider's key. The assistant reports a missing key by name.
     */
    private fun assistantModel(): CatalogModel = selectedModel ?: throw IllegalStateException("Choose a model first.")

    /** True when the selected model's provider has what a plain chat call needs (its key and base URL). */
    internal val selectedProviderReady: Boolean
        get() = selectedModel?.let { conversationSideError(config, it.id) == null } == true

    internal suspend fun createCustomizationWithModel(kind: CustomizationKind, prompt: String): String {
        check(activePrompt == null && !isLoading && !isWorkingChat && !isExporting && !isModerating) {
            "Wait for the current task to finish before updating settings."
        }
        val model = assistantModel()
        val update = customizationAssistant.create(config, model, kind, prompt)
        saveSettings(update.config)
        return update.summary
    }

    internal suspend fun improveCustomizationWithModel(target: CustomizationTarget, prompt: String): String {
        check(activePrompt == null && !isLoading && !isWorkingChat && !isExporting && !isModerating) {
            "Wait for the current task to finish before updating settings."
        }
        val model = assistantModel()
        val update = customizationAssistant.improve(config, model, target, prompt)
        saveSettings(update.config)
        return update.summary
    }

    internal suspend fun createMiniAppWithModel(prompt: String): MiniApp {
        val model = assistantModel()
        return miniAppGenerator.createMiniApp(config, model, miniAppRepository(app), prompt)
    }

    internal suspend fun editMiniAppWithModel(id: String, changeRequest: String): MiniApp {
        val model = assistantModel()
        return miniAppGenerator.editMiniApp(config, model, miniAppRepository(app), id, changeRequest)
    }

    /**
     * Mini app builds run here rather than in the mini apps sheet, so closing the sheet or leaving the app does not
     * stop them. While one runs with no agent run active, the run service keeps the app in the foreground.
     */
    internal val miniAppBuilds = MiniAppBuildTracker(
        scope = viewModelScope,
        onBusy = ::miniAppBuildStarted,
        onIdle = ::miniAppBuildsEnded,
    )

    private fun miniAppNotice(build: PendingMiniAppBuild?) = RunNotice(
        title = build?.editing?.let { "Updating ${it.name}" } ?: "Building your mini app",
        text = "Feel free to leave. It will be ready when you get back.",
    )

    private fun miniAppBuildStarted(build: PendingMiniAppBuild) {
        // An agent run already keeps the app in the foreground; its own end hands the notice over to the build.
        if (activePrompt != null) return
        RunNotifications.begin(app)
        RunNotifications.update(miniAppNotice(build))
        AgentRunService.start(app)
    }

    private fun miniAppBuildsEnded(outcome: MiniAppBuildOutcome?) {
        if (activePrompt == null) {
            AgentRunService.stop(app)
            RunNotifications.end(app)
        }
        if (AppVisibility.visible) return
        when (outcome) {
            is MiniAppBuildOutcome.Done ->
                RunNotifications.finished(app, "Mini app ready", "${outcome.app.name} is ready in Mini apps.")
            is MiniAppBuildOutcome.Failed -> RunNotifications.finished(app, "Mini app not built", outcome.message)
            null -> Unit
        }
    }

    internal suspend fun searchSkillsDirectory(query: String): List<RemoteSkillSummary> =
        skillsDirectory.search(query)

    internal suspend fun fetchRemoteSkill(skill: RemoteSkillSummary): SavedAgentSkill =
        skillsDirectory.fetchSkill(skill)

    suspend fun saveSettings(updated: AgentConfig) = settingsMutex.withLock { saveSettingsLocked(updated) }

    /**
     * Saves the key and address fields that [change] sets on top of the settings saved right now, so it never undoes
     * another save. Settings calls this a moment after a key or a provider address is pasted or typed.
     */
    internal suspend fun saveConnectionSettings(change: (AgentConfig) -> AgentConfig) = settingsMutex.withLock {
        saveSettingsLocked(change(config))
    }

    /** Saves connection settings after the Settings sheet has closed, so a key pasted just before closing is kept. */
    internal fun saveConnectionSettingsInBackground(change: (AgentConfig) -> AgentConfig) {
        viewModelScope.launch {
            try {
                saveConnectionSettings(change)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Settings is closed, so there's nowhere to show this; the key stays as it was and Settings shows it.
            }
        }
    }

    private suspend fun saveSettingsLocked(updated: AgentConfig) {
        check(activePrompt == null && !isLoading && !isWorkingChat && !isExporting && !isModerating && !isGeneratingImage)

        updated.settingsError()?.let { throw IllegalArgumentException(it) }
        val clean = updated.copy(apiKey = updated.apiKey.trim(), openAiKey = updated.openAiKey.trim(),
            model = updated.model.trim(),
            mcpUrl = updated.mcpUrl.trim(),
            mcpToken = updated.mcpToken.trim(),
            extraToolsJson = updated.extraToolsJson.trim(),
            allowedDomainsCsv = updated.allowedDomainsCsv.trim(),
            systemInstructions = updated.systemInstructions.trim(),
            activityManagementKey = config.activityManagementKey)
        isSavingSettings = true
        try {
            withContext(NonCancellable) {
                val previous = config
                if (previous.apiKey != clean.apiKey) {
                    keyWorkspaceId = null
                    endpointCache.clear()
                }
                val change = chatScope(previous) != chatScope(clean)
                val resetSandbox = !change &&
                    (previous.sandboxDomains() != clean.sandboxDomains() ||
                        previous.enableShellSandbox != clean.enableShellSandbox)
                val next = withContext(Dispatchers.IO) {
                    val loaded = if (change) loadChats(clean) else null
                    storage.saveConfig(clean)
                    loaded
                }
                if (previous.openAiKey != clean.openAiKey) openAiModels = emptyList()
                config = clean
                if (previous.apiKey != clean.apiKey && clean.apiKey.isNotBlank() && clean.managementKey.isNotBlank()) {
                    // A new API key may belong to another workspace, which decides whose rules filter chats.
                    viewModelScope.launch {
                        runCatching { client.keyInfo(clean.apiKey).workspaceId }
                            .onSuccess { if (config.apiKey == clean.apiKey) keyWorkspaceId = it }
                    }
                }
                if (clean.enableModeration && !previous.enableModeration && textModerator is ContentModerator) {
                    LiteRtInitializer.initialize(app)
                }
                next?.let { (saved, index) ->
                    imageCatalogJob?.cancel()
                    imageModels = emptyList()
                    imagePrices = emptyMap()
                    imageCatalogLoading = false
                    imageCatalogError = null
                    imagePrompt = ""
                    val previousImages = generatedImages
                    generatedImages = emptyList()
                    imageGenerationCost = null
                    imageGenerationError = null
                    withContext(Dispatchers.IO) { previousImages.forEach(studioImages::delete) }
                    showWorkspace(saved)
                    library = index
                    refreshModels(clear = true)
                }
                if (next == null && previous.openAiKey != clean.openAiKey) refreshModels()
                if (resetSandbox) {
                    workspace = scopedWorkspace(workspace.copy(sessionId = UUID.randomUUID().toString(),
                        containerId = null, sdkHistory = null, sdkState = null))
                    if (workspace.messages.isNotEmpty() || library.chats.any { it.id == workspace.id }) {
                        saveWorkspace(workspace)
                    }
                }
                storageError = null
            }
        } finally {
            isSavingSettings = false
        }
    }

    private fun loadChats(settings: AgentConfig): Pair<Workspace, ChatLibrary> {
        val scope = chatScope(settings)
        if (chats.importLegacy(scope) { storage.readLegacyWorkspace() }) {
            storage.removeLegacyWorkspace()
        }
        val saved = chats.active(scope)?.let { restoreWorkspace(settings, it) } ?: Workspace()
        return saved to chats.library(scope)
    }

    private fun showWorkspace(saved: Workspace) {
        val uncommitted = attachedImages - workspace.interruptedTurn?.images.orEmpty().toSet()
        if (uncommitted.isNotEmpty()) viewModelScope.launch(Dispatchers.IO) { uncommitted.forEach(images::delete) }
        // A turn still marked pending was cut off when the app closed mid-run.
        val previous = saved.interruptedTurn?.let {
            if (it.pending) it.copy(pending = false, error = APP_CLOSED_MID_RUN) else it

        }
        workspace = saved.copy(interruptedTurn = previous)
        attachedImages = previous?.images.orEmpty()
        generateInChat = previous?.generateImage == true
        promptText = ""
        pendingMedia = emptyList()
        turnError = previous?.error
        interrupted = previous?.let { stoppedProgress(it, SystemClock.elapsedRealtime()) }
        canContinue = previous != null
        retryPrompt = previous?.prompt
        retryMedia = previous?.media.orEmpty()
        retrySkill = previous?.skill
    }

    fun exportFile(uri: Uri, containerId: String, fileId: String) {
        if (isExporting) return
        isExporting = true
        exportMessage = null
        val application = getApplication<Application>()
        val resolver = application.contentResolver
        viewModelScope.launch {
            try {
                resolver.writeCreatedDocument(uri) {
                    ready.await()
                    resolver.writeDownloadedDocument(uri, application.cacheDir) { openDestination ->
                        client.downloadFile(config.apiKey, containerId, fileId, openDestination)
                    }
                }
                exportMessage = "File saved."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                exportMessage = e.userMessage(config.apiKey)
            } finally {
                isExporting = false
            }
        }
    }

    fun clearExportMessage() {
        exportMessage = null
    }

    fun reportResponse(prompt: String, response: String, reason: String) {
        viewModelScope.launch {
            reportMessage = when (val outcome = reportClient.submitReport(prompt, response, reason)) {
                ReportResult.Sent -> "Report submitted. Thank you."
                ReportResult.Unconfigured -> "Reporting endpoint is not configured in this build."
                is ReportResult.Failed -> "Could not send report: ${outcome.message}"
            }
        }
    }

    fun clearReportMessage() {
        reportMessage = null
    }

    init {
        // Notification buttons reach the process-wide view model through this handler.
        RunCommands.handler = { command, decision ->
            viewModelScope.launch {
                when (command) {
                    RunCommands.STOP -> {
                        // With no agent run, the notice belongs to a mini app build, so Stop stops that.
                        if (activePrompt == null) miniAppBuilds.cancelAll() else cancelTurn()
                    }
                    RunCommands.ALLOW, RunCommands.DENY ->
                        if (approval?.decision == decision && approval?.asksUser == false) {
                            decideTool(command == RunCommands.ALLOW)
                        }
                }
            }
        }
    }

    var signInBusy by mutableStateOf(false)
        private set
    var signInError by mutableStateOf<String?>(null)
        private set
    /** A key from OpenRouter sign-in that the Settings sheet has not taken yet. */
    var signInKey by mutableStateOf<String?>(null)
        private set
    private var signInJob: Job? = null
    private val signInHttp by lazy { OkHttpClient() }

    /** Starts OpenRouter's OAuth PKCE sign-in. [open] shows the authorization page in a browser. */
    fun signInWithOpenRouter(open: (String) -> Boolean) {
        if (signInBusy) return
        signInError = null
        signInKey = null
        signInJob = viewModelScope.launch {
            signInBusy = true
            try {
                OpenRouterSignIn(signInHttp, getApplication<Application>().packageName).use { attempt ->
                    if (!open(attempt.authorizeUrl)) throw IOException("No browser is available to open OpenRouter.")
                    signInKey = attempt.awaitKey()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                signInError = e.message ?: "Sign-in failed. Try again."
            } finally {
                signInBusy = false
            }
        }
    }

    fun cancelSignIn() {
        signInJob?.cancel()
        signInJob = null
    }

    fun takeSignInKey(): String? = signInKey.also { signInKey = null }

    override fun onCleared() {
        sdk.destroy()
        (textModerator as? AutoCloseable)?.close()
        super.onCleared()
    }

    private fun scopedWorkspace(next: Workspace) = next.copy(accountTag = workspaceTag(config),
        sandboxDomains = config.sandboxDomains())

    private suspend fun saveWorkspace(next: Workspace) {
        val scope = chatScope(config)
        var titlePrompt: String? = null
        library = withContext(Dispatchers.IO + NonCancellable) {
            titlePrompt = chats.save(scope, next)
            chats.library(scope)
        }
        titlePrompt?.let { nameChat(scope, next.id, it) }
    }

    /**
     * A new chat is titled from its first prompt at once. This asks for a short title in the background, on the chat
     * model's own provider (DeepSeek for OpenRouter models), and saves it over that stand-in title, unless the chat was
     * renamed meanwhile. Without that provider's key, or when the call fails, the stand-in title stays.
     */
    private fun nameChat(scope: ChatScope, id: String, prompt: String) {
        val writer = titler ?: return
        val target = try {
            conversationTarget(config, selectedModel?.id ?: config.model)
        } catch (e: ConversationSetupException) {
            return
        }
        viewModelScope.launch {
            val title = writer.suggest(target, prompt)
            if (title.isEmpty()) return@launch
            val index = runCatching {
                withContext(Dispatchers.IO) { if (chats.retitle(scope, id, title)) chats.library(scope) else null }
            }.getOrNull() ?: return@launch
            if (chatScope(config) == scope) library = index
        }
    }
}

internal fun chatScope(config: AgentConfig) = ChatScope(OPENROUTER_ID, workspaceTag(config))

internal fun workspaceTag(config: AgentConfig): String = accountTag(config.apiKey)

internal fun restoreWorkspace(config: AgentConfig, saved: Workspace): Workspace = when {
    saved.accountTag != workspaceTag(config) -> Workspace()
    saved.sandboxDomains != config.sandboxDomains() ->
        saved.copy(sessionId = UUID.randomUUID().toString(), containerId = null, sdkHistory = null, sdkState = null)
    else -> saved
}

// Binds a saved chat to its credential across a restart during a settings change.
private fun accountTag(apiKey: String): String =
    if (apiKey.isBlank()) "" else MessageDigest.getInstance("SHA-256")
        .digest(apiKey.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun Throwable.userMessage(apiKey: String, providerName: String = "OpenRouter"): String {
    val detail = when (this) {
        is java.net.SocketTimeoutException -> "The $providerName request timed out."
        is java.net.UnknownHostException -> "Could not reach $providerName. Check your connection."
        is javax.net.ssl.SSLException -> "A secure connection to $providerName could not be established."
        is org.json.JSONException -> "$providerName returned an unreadable response."
        else -> message ?: "The request could not be completed."
    }
    return detail.redact(apiKey)
}

private fun String.redactModelKeys(settings: AgentConfig): String =
    listOf(settings.apiKey, settings.openAiKey)
        .filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        .fold(this) { text, key -> text.redact(key) }
