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

internal const val POLICY_PROMPT_BLOCKED = "This prompt violates our content policy."
internal const val POLICY_RESPONSE_WARNING = "This response was hidden because it violates our content policy."

class AgentViewModel internal constructor(
    application: Application,
    private val textModerator: TextModerator?,
    private val reportClient: ModerationReportClient,
    val client: OpenRouterAgentClient,
    private val sdk: AgentSdkRuntime = AgentSdkRuntime(application),
    private val storage: AgentStorage = AgentStorage(application),
) : AndroidViewModel(application) {
    @JvmOverloads
    constructor(
        application: Application,
        textModerator: TextModerator? = ContentModerator.fromAssets(application),
        reportClient: ModerationReportClient = ModerationReportClient(),
    ) : this(application, textModerator, reportClient, OpenRouterAgentClient())

    internal val files = OpenRouterFiles(application, client)
    internal val images = ChatImageStore(application)
    internal val studioImages = ChatImageStore(application, temporary = true)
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
    internal val canAttachWorkspaceFiles: Boolean get() = providerReady && activePrompt == null &&
        config.enableShellSandbox && config.sdk.toolChoice != "none" && !chatMode
    val chatMode: Boolean get() = workspace.chatMode
    var promptText by mutableStateOf("")
    var isLoading by mutableStateOf(true)
        private set
    var activePrompt by mutableStateOf<String?>(null)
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

    var availableModels by mutableStateOf<List<CatalogModel>>(emptyList())
        private set
    var catalogLoading by mutableStateOf(false)
        private set
    var catalogError by mutableStateOf<String?>(null)
        private set
    val providerReady: Boolean get() = config.apiKey.isNotBlank()
    val selectedModel: CatalogModel? get() = selectModel(if (chatMode) config.withoutTools() else config, availableModels)
    internal val enabledModels: List<CatalogModel> get() = availableModels.filter {
        "text" in it.outputModalities && !config.isModelDisabled(it.id)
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
    internal var builtInGuide by mutableStateOf<SavedAgentSkill?>(null)
        private set
    private var approvals by mutableStateOf<List<ToolApproval>>(emptyList())
    val approval: ToolApproval? get() = approvals.firstOrNull()

    private var catalogJob: Job? = null
    private var imageCatalogJob: Job? = null
    private var imageRun: Job? = null
    private val imageStudioOwner = UUID.randomUUID().toString()
    private var running: Job? = null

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
        }
    }

    fun refreshModels(clear: Boolean = false) {
        catalogJob?.cancel()
        val key = config.apiKey
        if (clear || !providerReady) availableModels = emptyList()
        catalogError = null
        catalogLoading = providerReady
        if (!providerReady) return
        catalogJob = viewModelScope.launch {
            try {
                availableModels = client.availableModels(key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                catalogError = e.userMessage(key)
            } finally {
                if (kotlin.coroutines.coroutineContext[Job]?.isCancelled != true) catalogLoading = false
            }
        }
    }

    fun chooseModel(model: CatalogModel) {
        if (isLoading || isSavingSettings || isWorkingChat || isModerating || activePrompt != null ||
            model !in availableModels || config.isModelDisabled(model.id) || "text" !in model.outputModalities ||
            (!chatMode && config.agentToolsEnabled() && !model.supportsTools)) return
        changeModelSettings { it.copy(model = model.id) }
    }

    internal fun chooseImageModel(model: CatalogModel, onSaved: () -> Unit) {
        if (model !in imageModels || config.isModelDisabled(model.id)) return
        changeModelSettings(onSaved) { it.copy(imageModel = model.id) }
    }

    internal fun setModelDisabled(id: String, disabled: Boolean) = changeModelSettings {
        it.copy(disabledModels = if (disabled) it.disabledModels + id else it.disabledModels - id,
            imageModel = it.imageModel.takeUnless { selected -> disabled && selected == id })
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
        if (!providerReady || (!force && (imageCatalogLoading || imageModels.isNotEmpty()))) return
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
        if (id in imagePrices || !providerReady) return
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
        if (prompt.isBlank() || !providerReady || isGeneratingImage || activePrompt != null ||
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
            progress?.status() ?: "Working")
        RunNotifications.update(notice)
    }

    private fun finishBackground(title: String, text: String) {
        AgentRunService.stop(app)
        RunNotifications.end(app)
        if (!AppVisibility.visible) RunNotifications.finished(app, title, text)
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

    fun retryTurn(toolsOff: Boolean = false) {
        val prompt = retryPrompt ?: return
        send(prompt, toolsOff)
    }

    private fun beginTurn(prompt: String) {
        activePrompt = prompt
        promptText = ""
        interrupted = null
        retryPrompt = null
        progress = AgentProgress(SystemClock.elapsedRealtime())
        RunNotifications.begin(app)
        notifyBackground()
        AgentRunService.start(app)
    }

    fun send(text: String, toolsOff: Boolean = false) {
        val imageAttachments = attachedImages
        val generate = generateInChat
        val prompt = text.trim().ifBlank {
            if (imageAttachments.isNotEmpty() && !generate) "Describe the attached images." else ""
        }
        if (isLoading || isSavingSettings || isWorkingChat || isModerating || isImportingImages ||
            isGeneratingImage || activePrompt != null || prompt.isBlank()) return
        if (!providerReady) {
            turnError = "Add your OpenRouter API key in Settings before sending."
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
        if (imageAttachments.isNotEmpty() && !model.supportsImageInput) {
            turnError = "Choose an OpenRouter model with image input or remove the image attachments."
            return
        }
        val imageModel = if (generate) selectedImageModel ?: run {
            turnError = "Choose an image generation model before sending."
            return
        } else null
        val directImage = generate && !model.supportsTools
        if (directImage && imageAttachments.isNotEmpty() && imageModel?.supportsImageInput != true) {
            turnError = "Choose an image generation model that accepts reference images or remove the attachments."
            return
        }
        val priorWorkspace = workspace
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
        val currentConfig = if (noTools) config.withoutTools() else config
        val activeModerator = textModerator?.takeIf { currentConfig.enableModeration }
        turnError = null
        if (activeModerator != null) {
            isModerating = true
        } else {
            beginTurn(prompt)
        }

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
                    return@launch
                }
                if (activePrompt != null || isLoading || isSavingSettings || isWorkingChat) return@launch
                beginTurn(prompt)
            }

            var finishedTitle = "Reply ready"
            var finishedText = "The agent finished."
            try {
                val gitHubAccess = if (noTools || currentConfig.sdk.toolChoice == "none") null
                    else area.projectId?.let { github.session(it) }
                val sdkResult = if (directImage) {
                    val imageId = checkNotNull(imageModel).id
                    rememberModel(imageId)
                    val references = withContext(Dispatchers.IO) { imageAttachments.map(images::dataUrl) }
                    SdkRunResult(client.generateImages(currentConfig.apiKey, imageId, prompt, references), null)
                } else {
                    rememberModel(model.id)
                    sdk.run(currentConfig, priorWorkspace, prompt, model, availableModels, builtInGuide,
                        onUpdate = ::updateProgress, onApproval = { approvals = approvals + it; notifyBackground() },
                        files = runFiles.copy(github = gitHubAccess != null),
                        onAppAction = if (currentConfig.sdk.toolChoice == "none") null else { name, args ->
                            executeAppAction(area, gitHubAccess, name, args)
                        })
                }
                val result = sdkResult.result
                result.modelUsed?.takeIf { used -> availableModels.any { it.id == used } }?.let(::rememberModel)
                if (result.generatedImages.isNotEmpty()) currentConfig.imageModel?.let(::rememberModel)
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
                        // Keep the reasoning even while it is hidden, so turning it back on shows it.
                        reasoningSummary = progress?.summary?.ifBlank { null } ?: result.reasoningSummary,
                        shellSteps = result.shellSteps, searchQueries = result.searchQueries,
                        citations = (result.citations + progress?.sources.orEmpty()).distinctBy { it.url },
                        usage = result.usage, modelUsed = result.modelUsed,
                        notice = result.notice ?: if (generate && created.isEmpty()) "OpenRouter did not return an image." else null,
                        toolActivity = progress?.tools.orEmpty().map {
                            ToolActivity(it.name, it.status, it.detail)
                        },
                        images = created,
                    )
                } else {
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
                attachedImages = emptyList()
                generateInChat = false
                val unusedDrafts = priorWorkspace.interruptedTurn?.images.orEmpty() - imageAttachments.toSet()
                val messages = priorWorkspace.messages + listOf(
                    ChatEntry(isUser = true, text = prompt, images = imageAttachments),
                    assistantEntry,
                )
                val finished = scopedWorkspace(priorWorkspace.copy(
                    messages = messages,
                    containerId = if (area.projectId != null) priorWorkspace.containerId
                        else if (responseSafe) result.discoveredContainerId ?: priorWorkspace.containerId
                        else priorWorkspace.containerId,
                    sdkHistory = if (responseSafe) sdkResult.history else priorWorkspace.sdkHistory,
                    sdkState = if (responseSafe) sdkResult.state else priorWorkspace.sdkState,
                    sdkIncludesImageContext = if (responseSafe) model.supportsImageInput else priorWorkspace.sdkIncludesImageContext,
                    interruptedTurn = null,
                ))
                workspace = finished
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
                if (turnError != null) keepInterrupted(prompt, turnError)
                throw e
            } catch (e: Exception) {
                turnError = e.userMessage(currentConfig.apiKey)
                finishedTitle = "The agent could not finish"
                finishedText = turnError ?: "The run failed."
                keepInterrupted(prompt, turnError)
            } finally {
                activePrompt = null
                progress = null
                approvals = emptyList()
                finishBackground(finishedTitle, finishedText)
            }
        }
    }

    private suspend fun executeAppAction(
        area: ProjectFileArea, gitHubAccess: GitHubAgentAccess?, name: String, args: JSONObject,
    ): JSONObject {
        if (name in githubActions) {
            check(gitHubAccess != null && gitHubAccess.project == area.projectId) {
                "GitHub tools are unavailable in this chat."
            }
            return github.performAction(gitHubAccess, name, args, ::reviewGitHub)
        }
        if (name in projectFileActions) {
            if (name == "write_project_file" || name == "edit_project_file") prepareFileArea(area)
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

    private fun updateProgress(updates: List<RunUpdate>) {
        progress = progress?.apply(updates, SystemClock.elapsedRealtime())
        notifyBackground()
    }

    private suspend fun keepInterrupted(prompt: String, error: String?) {
        promptText = prompt
        retryPrompt = prompt
        val partial = progress ?: return
        interrupted = partial
        val unusedDrafts = workspace.interruptedTurn?.images.orEmpty() - attachedImages.toSet()
        val snapshot = scopedWorkspace(workspace.copy(
            interruptedTurn = InterruptedTurn(prompt, partial.answer, partial.summary, error, attachedImages, generateInChat),
        ))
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

    fun cancelTurn() {
        if (activePrompt == null) return
        turnError = "Stopped waiting. OpenRouter may still finish the submitted request."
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
        if (activePrompt != null || isLoading || isSavingSettings || isWorkingChat || isExporting || isModerating) return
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

    internal suspend fun createCustomizationWithModel(kind: CustomizationKind, prompt: String): String {
        check(activePrompt == null && !isLoading && !isWorkingChat && !isExporting && !isModerating) {
            "Wait for the current task to finish before updating settings."
        }
        require(providerReady) { "Connect OpenRouter in Settings first." }
        val model = selectedModel ?: throw IllegalStateException("Choose a model first.")
        val update = customizationAssistant.create(config, model, kind, prompt)
        saveSettings(update.config)
        return update.summary
    }

    internal suspend fun improveCustomizationWithModel(target: CustomizationTarget, prompt: String): String {
        check(activePrompt == null && !isLoading && !isWorkingChat && !isExporting && !isModerating) {
            "Wait for the current task to finish before updating settings."
        }
        require(providerReady) { "Connect OpenRouter in Settings first." }
        val model = selectedModel ?: throw IllegalStateException("Choose a model first.")
        val update = customizationAssistant.improve(config, model, target, prompt)
        saveSettings(update.config)
        return update.summary
    }

    internal suspend fun createMiniAppWithModel(prompt: String): MiniApp {
        require(providerReady) { "Connect OpenRouter in Settings first." }
        val model = selectedModel ?: throw IllegalStateException("Choose a model first.")
        return miniAppGenerator.createMiniApp(config, model, miniAppRepository(app), prompt)
    }

    internal suspend fun editMiniAppWithModel(id: String, changeRequest: String): MiniApp {
        require(providerReady) { "Connect OpenRouter in Settings first." }
        val model = selectedModel ?: throw IllegalStateException("Choose a model first.")
        return miniAppGenerator.editMiniApp(config, model, miniAppRepository(app), id, changeRequest)
    }

    internal suspend fun searchSkillsDirectory(query: String): List<RemoteSkillSummary> =
        skillsDirectory.search(query)

    internal suspend fun fetchRemoteSkill(skill: RemoteSkillSummary): SavedAgentSkill =
        skillsDirectory.fetchSkill(skill)

    suspend fun saveSettings(updated: AgentConfig) = settingsMutex.withLock {
        check(activePrompt == null && !isLoading && !isWorkingChat && !isExporting && !isModerating && !isGeneratingImage)
        updated.settingsError()?.let { throw IllegalArgumentException(it) }
        val clean = updated.copy(apiKey = updated.apiKey.trim(),
            model = updated.model.trim(),
            mcpUrl = updated.mcpUrl.trim(),
            mcpToken = updated.mcpToken.trim(),
            extraToolsJson = updated.extraToolsJson.trim(),
            allowedDomainsCsv = updated.allowedDomainsCsv.trim(),
            systemInstructions = updated.systemInstructions.trim())
        isSavingSettings = true
        try {
            withContext(NonCancellable) {
                val previous = config
                val change = chatScope(previous) != chatScope(clean)
                val resetSandbox = !change &&
                    (previous.sandboxDomains() != clean.sandboxDomains() ||
                        previous.enableShellSandbox != clean.enableShellSandbox)
                val next = withContext(Dispatchers.IO) {
                    val loaded = if (change) loadChats(clean) else null
                    storage.saveConfig(clean)
                    loaded
                }
                config = clean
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
        workspace = saved
        val previous = saved.interruptedTurn
        attachedImages = previous?.images.orEmpty()
        generateInChat = previous?.generateImage == true
        promptText = previous?.prompt.orEmpty()
        turnError = previous?.error
        interrupted = previous?.let {
            AgentProgress(SystemClock.elapsedRealtime(), answer = it.reply, summary = it.reasoningSummary)
        }
        retryPrompt = previous?.prompt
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
                    RunCommands.STOP -> cancelTurn()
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
        library = withContext(Dispatchers.IO + NonCancellable) {
            chats.save(scope, next)
            chats.library(scope)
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

internal fun Throwable.userMessage(apiKey: String): String {
    if (this is java.net.SocketTimeoutException) return "The OpenRouter request timed out."
    if (this is java.net.UnknownHostException) return "Could not reach OpenRouter. Check your connection."
    val detail = when (this) {
        is javax.net.ssl.SSLException -> "A secure connection to OpenRouter could not be established."
        is org.json.JSONException -> "OpenRouter returned an unreadable response."
        else -> message ?: "The request could not be completed."
    }
    return if (apiKey.isBlank()) detail else detail.replace(apiKey, "[API key]")
}
