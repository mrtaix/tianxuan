package top.wkbin.tianxuan.ui.chat

import androidx.lifecycle.ViewModel
import top.wkbin.tianxuan.harness.btw.BtwQuestionService
import androidx.lifecycle.viewModelScope
import top.wkbin.tianxuan.core.tools.AiProfileWriter
import top.wkbin.tianxuan.core.model.ExecutionMode
import top.wkbin.tianxuan.core.model.McpConnectionState
import top.wkbin.tianxuan.core.model.ApprovalMode
import top.wkbin.tianxuan.core.model.RunMode
import top.wkbin.tianxuan.core.database.AiModelRepository
import top.wkbin.tianxuan.core.database.AiModelEntity
import top.wkbin.tianxuan.core.database.HarnessSessionRepository
import top.wkbin.tianxuan.core.database.HarnessSessionEntity
import top.wkbin.tianxuan.core.database.AgentSkillRepository
import top.wkbin.tianxuan.core.database.McpServerRepository
import top.wkbin.tianxuan.core.database.AgentApprovalRepository
import top.wkbin.tianxuan.core.database.AgentApprovalRequestEntity
import top.wkbin.tianxuan.core.datastore.AgentPreferences
import top.wkbin.tianxuan.harness.HarnessLoop
import top.wkbin.tianxuan.harness.HarnessMessage
import top.wkbin.tianxuan.harness.SkillSuggestion
import top.wkbin.tianxuan.harness.UserMessage
import top.wkbin.tianxuan.harness.AssistantText
import top.wkbin.tianxuan.harness.ToolCall
import top.wkbin.tianxuan.harness.ToolResult
import top.wkbin.tianxuan.harness.PendingMessage
import top.wkbin.tianxuan.harness.QueuedPrompt
import top.wkbin.tianxuan.harness.ContextWindowPolicy
import top.wkbin.tianxuan.harness.ContextUsageBreakdown
import top.wkbin.tianxuan.harness.compaction.CompactedContext
import top.wkbin.tianxuan.harness.ToolCallMode
import top.wkbin.tianxuan.harness.prompt.SystemPromptBuilder
import top.wkbin.tianxuan.harness.events.HarnessEvent
import top.wkbin.tianxuan.harness.events.HarnessEventBus
import top.wkbin.tianxuan.harness.workflow.ProactiveWorkflowAdvisor
import top.wkbin.tianxuan.harness.workflow.ProactiveWorkflowSuggestion
import top.wkbin.tianxuan.harness.mcp.McpManager
import top.wkbin.tianxuan.harness.queue.PromptQueue
import top.wkbin.tianxuan.harness.session.ConversationBranch
import top.wkbin.tianxuan.harness.session.ConversationBranchKind
import top.wkbin.tianxuan.harness.session.LaneManager
import top.wkbin.tianxuan.runtime.WorkspaceManager
import top.wkbin.tianxuan.runtime.WorkspaceProject
import top.wkbin.tianxuan.core.tools.AgentModelDiscovery
import top.wkbin.tianxuan.core.tools.AgentProviderCatalog
import top.wkbin.tianxuan.core.tools.ProviderEndpointPolicy
import top.wkbin.tianxuan.core.tools.ProviderRepository
import android.content.Context
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import top.wkbin.tianxuan.feature.chat.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

import top.wkbin.tianxuan.runtime.terminal.TerminalSessionManager

private const val MAX_RUNTIME_EVENTS = 160
private const val TAG = "ChatViewModel"
private const val KEY_INPUT_DRAFT = "chat_input_draft"

data class SubagentResultUiState(
    val sessionId: String,
    val branch: ConversationBranch,
    val messages: List<HarnessMessage> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

data class WorkflowLaunchRequest(
    val workflowId: String?,
    val projectName: String,
    val initialVariables: Map<String, String> = emptyMap(),
)

/** 空会话首屏的权限感知引导档位；决定开场提示卡的文案与色调。 */
enum class OnboardingPrivilege { SANDBOX, SANDBOX_UNLOCKABLE, SHIZUKU_READY, ROOT_READY }

class ChatViewModel(
    private val context: Context,
    private val savedStateHandle: SavedStateHandle,
    private val harnessLoop: HarnessLoop,
    private val systemPromptBuilder: SystemPromptBuilder,
    private val sessionDao: HarnessSessionRepository,
    private val aiModelDao: AiModelRepository,
    private val workspaceManager: WorkspaceManager,
    private val settingsDataStore: AgentPreferences,
    private val linuxRuntime: top.wkbin.tianxuan.runtime.LinuxRuntime,
    private val terminalSessionManager: TerminalSessionManager,
    private val mcpManager: McpManager,
    private val agentSkillRepository: AgentSkillRepository,
    private val mcpServerRepository: McpServerRepository,
    private val approvalRepository: AgentApprovalRepository,
    private val agentContextDao: top.wkbin.tianxuan.core.database.AgentContextRepository,
    private val compactionManager: top.wkbin.tianxuan.harness.compaction.CompactionManager,
    private val sessionModelSwitcher: top.wkbin.tianxuan.harness.session.SessionModelSwitcher,
    private val quickPhraseRepository: top.wkbin.tianxuan.core.database.QuickPhraseRepository,
    private val laneManager: LaneManager,

    private val eventBus: HarnessEventBus,
    private val proactiveWorkflowAdvisor: ProactiveWorkflowAdvisor,
    private val modelDiscovery: AgentModelDiscovery,
    private val providerCatalog: AgentProviderCatalog,
    private val providerRepository: ProviderRepository,
    private val profileWriter: top.wkbin.tianxuan.core.tools.AiProfileWriter,
    private val privilegeManager: top.wkbin.tianxuan.runtime.privilege.PrivilegeManager,
    private val pathManager: top.wkbin.tianxuan.runtime.RuntimePathManager,
    private val workflowRepository: top.wkbin.tianxuan.core.database.WorkflowRepository,
    val translationManager: top.wkbin.tianxuan.core.common.translation.TranslationManager? = null,
    val globalNavigationBus: top.wkbin.tianxuan.core.common.navigation.GlobalNavigationBus? = null,
    val btwQuestionService: top.wkbin.tianxuan.harness.btw.BtwQuestionService? = null,
) : ViewModel() {
    /** Kết quả câu hỏi phụ /btw; không nằm trong lịch sử hội thoại. */
    private val _btwAnswer = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val btwAnswer: kotlinx.coroutines.flow.StateFlow<String?> = _btwAnswer
    private val _btwLoading = kotlinx.coroutines.flow.MutableStateFlow(false)
    val btwLoading: kotlinx.coroutines.flow.StateFlow<Boolean> = _btwLoading
    /** Các cặp hỏi–đáp của cuộc trò chuyện phụ /btw (không thuộc lịch sử chính). */
    private val _btwThread = kotlinx.coroutines.flow.MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val btwThread: kotlinx.coroutines.flow.StateFlow<List<Pair<String, String>>> = _btwThread

    fun clearBtwAnswer() { _btwAnswer.value = null; _btwLoading.value = false; _btwThread.value = emptyList() }

    /** Câu hỏi /btw đầu tiên: mở dialog ngay rồi mới gọi model. */
    private fun askBtwFirst(question: String) {
        val service = btwQuestionService
        if (service == null) { _btwAnswer.value = "Tính năng /btw chưa sẵn sàng (thiếu dịch vụ)."; return }
        if (question.isBlank()) { _btwAnswer.value = "Dùng cú pháp: /btw <câu hỏi>"; return }
        _btwAnswer.value = ""; _btwThread.value = listOf(question to ""); _btwLoading.value = true
        viewModelScope.launch {
            val reply = service.ask(currentSessionId.value, question, sessionBoundModel.value?.id)
            _btwLoading.value = false
            _btwThread.value = listOf(question to reply.getOrElse { "Lỗi: ${it.message}" })
        }
    }

    /** Hỏi tiếp trong dialog /btw, dùng đúng model của phiên chat hiện tại. */
    fun askBtwFollowUp(question: String) {
        val service = btwQuestionService ?: return
        val trimmed = question.trim()
        if (trimmed.isBlank() || _btwLoading.value) return
        val history = _btwThread.value
        _btwThread.value = history + (trimmed to "")
        _btwLoading.value = true
        viewModelScope.launch {
            val reply = service.askFollowUp(currentSessionId.value, history, trimmed, sessionBoundModel.value?.id)
            _btwLoading.value = false
            _btwThread.value = history + (trimmed to reply.getOrElse { "Lỗi: ${it.message}" })
        }
    }

    private val _workflowLaunchRequests = kotlinx.coroutines.flow.MutableSharedFlow<WorkflowLaunchRequest>(extraBufferCapacity = 2)
    val workflowLaunchRequests: kotlinx.coroutines.flow.SharedFlow<WorkflowLaunchRequest> = _workflowLaunchRequests
    private val _workflowSuggestions = MutableStateFlow<List<ProactiveWorkflowSuggestion>>(emptyList())
    val workflowSuggestions: StateFlow<List<ProactiveWorkflowSuggestion>> = _workflowSuggestions.asStateFlow()

    /**
     * Ánh xạ đường dẫn tuyệt đối trong sandbox (vd /workspace/xxx.jpg) sang thư mục thật trên host để hiển thị media.
     */
    val sandboxHostRoots: Map<String, java.io.File> = mapOf(
        "workspace" to pathManager.workspaceDir,
        "attachments" to pathManager.attachmentsDir,
    )

    /** 空会话首屏权限感知引导：按实际特权状态给出不同玩法提示。 */
    val privilegeOnboarding: StateFlow<OnboardingPrivilege?> =
        flow { emit(privilegeManager.getPrivilegeInfo()) }
            .map { info ->
                when {
                    info.mode == ExecutionMode.ROOT && info.modeActive -> OnboardingPrivilege.ROOT_READY
                    info.mode == ExecutionMode.SHIZUKU && info.modeActive -> OnboardingPrivilege.SHIZUKU_READY
                    info.shizukuAvailable || info.rootAvailable -> OnboardingPrivilege.SANDBOX_UNLOCKABLE
                    else -> OnboardingPrivilege.SANDBOX
                }
            }
            .stateIn(viewModelScope, SharingStarted.Lazily, null)

    private val _eventHistory = MutableStateFlow<Map<String, List<HarnessEvent>>>(emptyMap())
    private val _permissionRequests = kotlinx.coroutines.flow.MutableSharedFlow<HarnessEvent.PermissionRequired>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val permissionRequests: kotlinx.coroutines.flow.SharedFlow<HarnessEvent.PermissionRequired> = _permissionRequests

    init {
        A2uiChatBridge.bind(harnessLoop)
        viewModelScope.launch {
            quickPhraseRepository.ensureInitialized()
            workflowRepository.ensureBuiltins()
        }
        viewModelScope.launch {
            eventBus.events.collect { event ->
                _eventHistory.value = _eventHistory.value.toMutableMap().apply {
                    this[event.sessionId] = (this[event.sessionId].orEmpty() + event).takeLast(MAX_RUNTIME_EVENTS)
                }
                if (event is HarnessEvent.PermissionRequired) {
                    _permissionRequests.tryEmit(event)
                }
            }
        }
        viewModelScope.launch {
            proactiveWorkflowAdvisor.observeSuggestions().collect { suggestion ->
                _workflowSuggestions.update { current ->
                    (listOf(suggestion) + current.filterNot { it.workflowId == suggestion.workflowId }).take(3)
                }
            }
        }
    }

    val quickPhrases: StateFlow<List<top.wkbin.tianxuan.core.model.QuickPhrase>> = quickPhraseRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeDistroId: StateFlow<String> = linuxRuntime.activeDistroId
    val installedDistros: StateFlow<List<top.wkbin.tianxuan.core.model.InstalledDistro>> = linuxRuntime.installedDistros

    fun switchDistro(distroId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // 先关闭所有旧系统 PTY 会话，再切换发行版
            terminalSessionManager.closeAllSessions()
            linuxRuntime.switchActiveDistro(distroId)
        }
    }

    val messages: StateFlow<List<HarnessMessage>> = harnessLoop.messages
    val running: StateFlow<Boolean> = harnessLoop.running
    val error: StateFlow<String?> = harnessLoop.error
    val status: StateFlow<String?> = harnessLoop.status
    val thinkingLive: StateFlow<Boolean> = harnessLoop.thinkingLive
    val workspace: StateFlow<String> = harnessLoop.workspace
    val projectType: StateFlow<String> = harnessLoop.projectType
    /** 基于当前工作区内容自动推荐的 MCP 预设（已启用的已过滤），仅提示不自动启用。 */
    val mcpRecommendations: StateFlow<List<top.wkbin.tianxuan.harness.mcp.McpWorkspaceRecommender.Recommendation>> =
        harnessLoop.mcpRecommendations

    fun enableMcpRecommendation(presetId: String) = harnessLoop.enableRecommendedMcp(presetId)
    fun dismissMcpRecommendation(presetId: String) = harnessLoop.dismissMcpRecommendation(presetId)
    fun dismissWorkflowSuggestion(workflowId: String) {
        _workflowSuggestions.update { suggestions -> suggestions.filterNot { it.workflowId == workflowId } }
    }

    private val _localHiddenSkillSuggestions = MutableStateFlow<Set<String>>(emptySet())
    /** 已应用或忽略的技能进化建议 id；卡片从列表隐藏，转写消息本身保留。通过 DataStore 持久化防杀进程重复展示。 */
    val hiddenSkillSuggestions: StateFlow<Set<String>> = combine(
        settingsDataStore.dismissedSkillSuggestions,
        _localHiddenSkillSuggestions,
        agentSkillRepository.allSkills,
        harnessLoop.messages,
    ) { persisted, local, skills, messages ->
        SkillSuggestionActions.computeHiddenSuggestionIds(persisted, local, skills, messages)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptySet(),
    )

    fun dismissSkillSuggestion(id: String) {
        val suggestionId = id.trim()
        if (suggestionId.isEmpty()) return
        _localHiddenSkillSuggestions.update { it + suggestionId }
        viewModelScope.launch {
            settingsDataStore.dismissSkillSuggestion(suggestionId)
        }
    }

    /**
     * Áp dụng gợi ý tiến hóa kỹ năng; [createNew] = true thì luôn tạo mới thay vì ghi đè kỹ năng có sẵn.
     */
    fun applySkillSuggestion(suggestion: SkillSuggestion, createNew: Boolean) {
        val trimmedName = suggestion.skillName.trim()
        val trimmedPrompt = suggestion.systemPrompt.trim()
        if (trimmedName.isBlank() || trimmedPrompt.isBlank()) {
            dismissSkillSuggestion(suggestion.id)
            return
        }
        viewModelScope.launch {
            try {
                val skills = agentSkillRepository.allSkills.first()
                val existing = SkillSuggestionActions.resolveExisting(suggestion, createNew, skills)
                val skill = SkillSuggestionActions.toCustomSkill(suggestion, existing)
                agentSkillRepository.addCustom(skill)
                dismissSkillSuggestion(suggestion.id)
                _notice.value = if (existing != null) {
                    context.getString(R.string.chat_skill_suggestion_updated, skill.name)
                } else {
                    context.getString(R.string.chat_skill_suggestion_created, skill.name)
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t // 取消必须透传
            } catch (t: Throwable) {
                Log.w(TAG, "applySkillSuggestion failed", t)
                _notice.value = context.getString(
                    R.string.chat_skill_suggestion_apply_failed,
                    t.message ?: context.getString(R.string.chat_unknown_error),
                )
            }
        }
    }

    fun launchWorkflowSuggestion(suggestion: ProactiveWorkflowSuggestion) {
        dismissWorkflowSuggestion(suggestion.workflowId)
        _workflowLaunchRequests.tryEmit(
            WorkflowLaunchRequest(suggestion.workflowId, suggestion.projectName, suggestion.initialVariables),
        )
    }
    /** 运行中排队的待发送消息（当前任务结束后自动接续）。 */
    val pendingMessages: StateFlow<List<PendingMessage>> = harnessLoop.pendingMessages
    val queuedPrompts: StateFlow<List<QueuedPrompt>> = harnessLoop.queuedPrompts

    private val _sendMode = MutableStateFlow(ComposerSendMode.NEXT_RUN)
    val sendMode: StateFlow<ComposerSendMode> = _sendMode.asStateFlow()

    init {
        // Khôi phục chế độ gửi đã chọn ở phiên trước để không phải bật lại mỗi lần mở app.
        viewModelScope.launch {
            val saved = runCatching { settingsDataStore.composerSendMode.first() }.getOrNull()
            ComposerSendMode.entries.firstOrNull { it.name == saved }?.let { _sendMode.value = it }
        }
    }

    val runtimeEvents: StateFlow<List<HarnessEvent>> = combine(
        harnessLoop.currentSessionId,
        _eventHistory,
        // Đóng gói (revision, list) rồi distinctUntilChanged theo revision để chỉ phát khi thật sự thêm/thay một tin.
        messages.map { list -> (list.size to list.lastOrNull()?.id) to list }
            .distinctUntilChanged { a, b -> a.first == b.first },
    ) { sessionId, history, revisionAndList ->
        val live = history[sessionId].orEmpty()
        mergeHistoricalAndLiveEvents(sessionId, revisionAndList.second, live)
    }
        // synthesizeHistoricalEvents là O(n); chuyển khỏi Main để lần đăng ký đầu không chặn khung hình.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _branchRefresh = MutableStateFlow(0)
    private val branchMessageRevision = messages.map { list -> list.size to list.lastOrNull()?.id }.distinctUntilChanged()
    // Agent con chạy ở lane riêng nên tin nhắn phiên chính không đổi; dùng sự kiện chạy để chiếu lại nhánh.
    private val branchEventRevision = runtimeEvents.map { events ->
        events.size to (events.lastOrNull()?.hashCode() ?: 0)
    }.distinctUntilChanged()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val branches: StateFlow<List<ConversationBranch>> = combine(
        harnessLoop.currentSessionId,
        branchMessageRevision,
        _branchRefresh,
        branchEventRevision,
    ) { sessionId, messageRevision, refresh, eventRevision ->
        // Gộp bốn luồng thành một tín hiệu so sánh được; trước đây chỉ giữ sessionId nên mất tín hiệu của ba luồng còn lại.
        ProjectionKey(
            sessionId = sessionId,
            messageRevision = messageRevision,
            refresh = refresh,
            eventRevision = eventRevision,
        )
    }.distinctUntilChanged().mapLatest { key ->
        val sessionId = key.sessionId
        if (sessionId.isBlank()) emptyList() else runCatching { laneManager.branches(sessionId) }.getOrDefault(emptyList())
    }
        // laneManager.branches() đọc toàn bộ entry (O(n)) nên phải chạy ngoài Main, tránh chặn khung hình đầu.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 当前选中的会话 ID */
    val currentSessionId: StateFlow<String> = harnessLoop.currentSessionId
    /** 所有会话的多 Agent 并发运行状态映射 (IDLE / RUNNING / COMPLETED / FAILED) */
    val sessionRunStates: StateFlow<Map<String, top.wkbin.tianxuan.core.model.SessionRunState>> = harnessLoop.sessionRunStates
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val pendingApprovals: StateFlow<List<AgentApprovalRequestEntity>> = harnessLoop.currentSessionId.flatMapLatest { sessionId ->
        if (sessionId.isBlank()) kotlinx.coroutines.flow.flowOf(emptyList()) else approvalRepository.pendingForSession(sessionId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Kế hoạch tác vụ đang hoạt động của phiên; đọc lại theo (sessionId, status) để gần thời gian thực.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activePlan: StateFlow<top.wkbin.tianxuan.core.database.AgentPlanEntity?> =
        combine(harnessLoop.currentSessionId, harnessLoop.status) { sessionId, status ->
            // Cho status tham gia khóa để bảng tiến độ cập nhật theo từng thay đổi trạng thái.
            sessionId to status
        }
            .distinctUntilChanged()
            .flatMapLatest { (sessionId, _) ->
                kotlinx.coroutines.flow.flow {
                    emit(if (sessionId.isBlank()) null else agentContextDao.getActivePlan(sessionId)?.takeIf { it.status == "active" })
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Ảnh chụp lần nén gần nhất; null khi chưa nén (UI ẩn banner).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeCompaction: StateFlow<top.wkbin.tianxuan.harness.compaction.CompactionSnapshot?> =
        // Dùng (sessionId, status) làm tín hiệu chiếu lại vì nén luôn kèm chuyển trạng thái.
        combine(harnessLoop.currentSessionId, harnessLoop.status) { sessionId, status ->
            sessionId to status
        }
            .distinctUntilChanged()
            .flatMapLatest { (sessionId, _) ->
                kotlinx.coroutines.flow.flow {
                    emit(if (sessionId.isBlank()) null else compactionManager.latestSnapshot(sessionId))
                }
            }
            // latestSnapshot đọc DB nên chạy ở Default, không chặn Main lúc đăng ký đầu.
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 全量长期记忆（memory 工具写入），供记忆抽屉管理与模型上下文核对。 */
    val memories: StateFlow<List<top.wkbin.tianxuan.core.database.AgentMemoryEntity>> =
        agentContextDao.observeAllMemories()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val scratchpadRefresh = MutableStateFlow(0)

    /** 当前会话的草稿便签；随运行状态变化与手动刷新重建。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val scratchpads: StateFlow<List<top.wkbin.tianxuan.core.database.AgentScratchpadEntity>> =
        combine(
            harnessLoop.currentSessionId,
            harnessLoop.status,
            scratchpadRefresh,
        ) { sessionId, status, refresh -> Triple(sessionId, status, refresh) }
            .distinctUntilChanged()
            .flatMapLatest { (sessionId, _, _) ->
                flow {
                    emit(if (sessionId.isBlank()) emptyList() else agentContextDao.listScratchpads(sessionId))
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun deleteMemory(id: String) {
        viewModelScope.launch { agentContextDao.deleteMemoryById(id) }
    }

    fun deleteScratchpad(key: String) {
        val sessionId = currentSessionId.value
        if (sessionId.isBlank()) return
        viewModelScope.launch {
            agentContextDao.deleteScratchpad(sessionId, key)
            scratchpadRefresh.value++
        }
    }

    fun clearScratchpads() {
        val sessionId = currentSessionId.value
        if (sessionId.isBlank()) return
        viewModelScope.launch {
            agentContextDao.clearScratchpads(sessionId)
            scratchpadRefresh.value++
        }
    }

    fun resolveApproval(requestId: String, approved: Boolean, rememberForSession: Boolean = false) {
        harnessLoop.resolveApproval(requestId, approved, rememberForSession)
    }

    /** 提交 ask_user 问题卡的回答；答案作为该工具调用的结果落库并续跑会话。 */
    fun resolveQuestion(requestId: String, answersJson: String) {
        harnessLoop.resolveQuestion(requestId, answersJson)
    }

    val sessions: StateFlow<List<HarnessSessionEntity>> = sessionDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setCurrentSessionApprovalMode(mode: ApprovalMode) {
        val sessionId = currentSessionId.value
        if (sessionId.isBlank()) return
        viewModelScope.launch {
            sessionDao.setApprovalMode(sessionId, mode.id, System.currentTimeMillis())
        }
    }

    /** 切换当前会话的运行意图（BUILD / PLAN）；下次工具调用即按新模式门禁。 */
    fun setCurrentSessionRunMode(mode: RunMode) {
        val sessionId = currentSessionId.value
        if (sessionId.isBlank()) return
        viewModelScope.launch {
            sessionDao.setRunMode(sessionId, mode.id, System.currentTimeMillis())
        }
    }

    val models: StateFlow<List<AiModelEntity>> = aiModelDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Hồ sơ mô hình gắn với phiên; không rơi về model isActive toàn cục.
     */
    private val sessionBoundModel: StateFlow<AiModelEntity?> = combine(
        models,
        sessions,
        currentSessionId,
    ) { currentModels, currentSessions, sessionId ->
        val session = currentSessions.firstOrNull { it.id == sessionId }
        session?.modelId?.let { id -> currentModels.firstOrNull { it.id == id } }
            ?: currentModels.firstOrNull { it.isActive }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val workspaces: StateFlow<List<WorkspaceProject>> = workspaceManager.observeProjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 思考过程块是否默认展开（持久化，重启后保留）。 */
    val thinkingExpanded: StateFlow<Boolean> = settingsDataStore.thinkingExpanded
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setThinkingExpanded(value: Boolean) { viewModelScope.launch { settingsDataStore.setThinkingExpanded(value) } }
    /** 思考过程是否在展开时自动翻译为中文。 */
    val thinkingAutoTranslate: StateFlow<Boolean> = settingsDataStore.thinkingAutoTranslate
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    /** 历史轮次中间过程自动折叠（默认关闭；仅用户主动开启后生效）。 */
    val chatRoundCollapse: StateFlow<Boolean> = settingsDataStore.chatRoundCollapse
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun navigateToAgentSettings() {
        globalNavigationBus?.navigateTo(top.wkbin.tianxuan.core.common.navigation.AppNavigationTarget.AgentSettings)
    }

    // 输入草稿：同步写入 SavedStateHandle，进程重建 / 旋转后可恢复
    private val _input = MutableStateFlow(savedStateHandle.get<String>(KEY_INPUT_DRAFT) ?: "")
    val input: StateFlow<String> = _input.asStateFlow()

    /** 统一输入写入入口：StateFlow 供组合使用，SavedStateHandle 供状态恢复使用 */
    private fun setInput(value: String) {
        _input.value = value
        savedStateHandle[KEY_INPUT_DRAFT] = value
    }

    val activeSkills: StateFlow<List<top.wkbin.tianxuan.core.model.AgentSkill>> = agentSkillRepository.activeSkills
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val allSkills: StateFlow<List<top.wkbin.tianxuan.core.model.AgentSkill>> = agentSkillRepository.allSkills
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val mcpServers: StateFlow<List<top.wkbin.tianxuan.core.model.McpServerConfig>> = mcpServerRepository.servers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Cache chiếu nén thật theo (sessionId, compactionRevision); khóa phải kèm revision nếu không tín hiệu nén bị nuốt.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val compactedContext: StateFlow<CompactedContext?> =
        combine(harnessLoop.currentSessionId, compactionManager.compactionRevision) { sessionId, revision ->
            sessionId to revision
        }
            .distinctUntilChanged()
            .mapLatest { (sessionId, _) -> compactionManager.project(sessionId) }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Ước lượng mức dùng ngữ cảnh cho UI; chỉ là xấp xỉ, không phải số tokenizer chính xác của provider.
     */
    val contextUsage: StateFlow<ContextUsage> = combine(
        // Nén tín hiệu theo revision để không tính lại O(n) mỗi token khi đang stream.
        messages.map { list ->
            Triple(
                list.size,
                list.lastOrNull()?.id,
                list.lastOrNull()?.let { m ->
                    when (m) {
                        is AssistantText -> m.text.length
                        is ToolResult -> m.output.length
                        is UserMessage -> m.text.length
                        else -> 0
                    }
                },
            ) to list
        }.distinctUntilChanged { a, b -> a.first == b.first },
        sessionBoundModel,
        settingsDataStore.contextBudgetTokens,
    ) { revisionAndMessages, boundModel, defaultBudget ->
        ContextUsageInputs(
            currentMessages = revisionAndMessages.second,
            // 与顶栏同源：会话绑定模型优先，回退全局 isActive（详见 sessionBoundModel）。
            activeModel = boundModel,
            defaultBudget = defaultBudget,
        )
    }.combine(currentSessionId) { inputs, sessionId ->
        inputs to sessionId
    }.combine(settingsDataStore.contextCompactionEnabled) { (inputs, sessionId), compactionEnabled ->
        Triple(inputs, sessionId, compactionEnabled)
    }.combine(settingsDataStore.contextFoldingRatioPercent) { (inputs, sessionId, compactionEnabled), foldingRatioPercent ->
        ContextUsageCalculation(inputs, sessionId, compactionEnabled, foldingRatioPercent)
    }.combine(systemPromptBuilder.usageSnapshots) { calculation, snapshots ->
        calculation to snapshots
    }.combine(compactedContext) { (calculation, snapshots), compacted ->
        val (inputs, sessionId, compactionEnabled, foldingRatioPercent) = calculation
        val activeModel = inputs.activeModel
        val pureChat = activeModel?.pureChatMode == true
        val toolDisabled = pureChat || activeModel?.toolCallMode.equals("disabled", ignoreCase = true)
        val toolCallMode = when {
            toolDisabled -> ToolCallMode.DISABLED
            activeModel?.toolCallMode.equals("json", ignoreCase = true) -> ToolCallMode.JSON_TEXT
            else -> ToolCallMode.NATIVE
        }
        val snapshot = snapshots[sessionId]?.takeIf { it.toolCallMode == toolCallMode }

        val systemPromptTokens = if (pureChat) 0 else snapshot?.systemTokens ?: ContextWindowPolicy.DEFAULT_SYSTEM_PROMPT_TOKENS
        // Schema tools chiếm ngữ cảnh thật; chỉ bằng 0 khi chat thuần hoặc tắt công cụ.
        val toolDefinitionTokens = if (toolDisabled) 0 else
            snapshot?.toolDefinitionTokens ?: ContextWindowPolicy.DEFAULT_NATIVE_TOOL_TOKENS
        val rulesTokens = if (pureChat) 0 else snapshot?.rulesTokens ?: ContextWindowPolicy.DEFAULT_RULES_TOKENS
        // 技能正文仅在被 @ 提及后注入。尚无请求快照时不把所有已启用技能误算为常驻正文。
        val skillTokens = if (pureChat) 0 else snapshot?.skillsTokens ?: 0
        val mcpTokens = if (pureChat) 0 else snapshot?.mcpTokens ?: 0
        val subagentTokens = if (toolDisabled) 0 else snapshot?.subagentTokens ?: ContextWindowPolicy.DEFAULT_SUBAGENT_TOKENS

        val totalSystemTokens = systemPromptTokens + toolDefinitionTokens + rulesTokens + skillTokens + mcpTokens + subagentTokens
        // Chỉ trừ khoản dự phòng thật; toolDefinitionTokens đã được foldingLimitFor trừ, không trừ lại.
        val promptOverheadTokens = systemPromptTokens + rulesTokens + skillTokens + mcpTokens + subagentTokens
        // 与引擎 ApiContextAssembler 同口径按模式取工具 schema 预留
        val toolSchemaReserveTokens = ContextWindowPolicy.toolSchemaReserveTokensFor(pureChat, toolDisabled)
        val declaredTokens = activeModel?.contextTokens
        val effectiveContextWindow = ContextWindowPolicy.resolveContextWindow(
            declaredContextTokens = declaredTokens,
            modelId = activeModel?.model,
            providerId = activeModel?.provider,
        )
        // 与引擎 ApiContextAssembler 同源：占用判定与折叠都走 clampedBudget。
        val budget = ContextWindowPolicy.clampedBudget(
            declaredTokens,
            inputs.defaultBudget,
            modelId = activeModel?.model,
            providerId = activeModel?.provider,
        )

        // Chiếu đúng "phần thực sự gửi đi" trước khi ước lượng để không báo用量 quá cao.
        //
        // Chiếu phải dựa trên compacted (CompactionManager.project()) chứ không phải toàn bộ currentMessages.
        val projectedMessages = ContextWindowPolicy.projectForUsage(
            messages = compacted?.messages ?: inputs.currentMessages,
            compactionEnabled = compactionEnabled,
        )

        // Trừ đúng khoản dự phòng như engine để ngưỡng hiển thị khớp hành vi thật.
        val summaryTokens = if (compactionEnabled) {
            ContextWindowPolicy.estimateTokens(compacted?.summaryLayer.orEmpty())
        } else 0
        val recallTokens = if (compactionEnabled) {
            ContextWindowPolicy.estimateTokens(compacted?.recallBlocks?.values.orEmpty().joinToString("\n"))
        } else 0
        val foldingOverheadTokens = promptOverheadTokens + summaryTokens + recallTokens

        val effectiveUsage = ContextWindowPolicy.estimateEffectiveUsage(
            messages = projectedMessages,
            budget = budget,
            systemTokens = foldingOverheadTokens,
            compactionEnabled = compactionEnabled,
            systemPromptTokens = systemPromptTokens,
            toolDefinitionTokens = toolDefinitionTokens,
            rulesTokens = rulesTokens,
            skillsTokens = skillTokens,
            mcpTokens = mcpTokens,
            subagentTokens = subagentTokens,
            foldingRatioPercent = foldingRatioPercent,
            toolSchemaReserveTokens = toolSchemaReserveTokens,
        )
        val totalPromptTokens = inputs.currentMessages.filterIsInstance<AssistantText>().mapNotNull { it.promptTokens?.toLong() }.sum()
        val totalCachedTokens = inputs.currentMessages.filterIsInstance<AssistantText>().mapNotNull { it.cachedTokens?.toLong() }.sum()
        val cacheHitPct = if (totalPromptTokens > 0L && totalCachedTokens > 0L) {
            ((totalCachedTokens * 100L) / totalPromptTokens).toInt().coerceIn(1, 100)
        } else null

        val compactionThresholdTokens = ContextWindowPolicy.foldingLimitFor(
            budget = budget,
            ratioPercent = foldingRatioPercent,
            systemTokens = foldingOverheadTokens,
            toolSchemaReserveTokens = toolSchemaReserveTokens,
        ).coerceAtLeast(1)

        // Hậu tố recall được gửi kèm tin user nên phải cộng vào tổng đã dùng, nếu không sẽ báo thiếu.
        val foldedBreakdown = effectiveUsage.breakdown.copy(
            summarizedTokens = effectiveUsage.breakdown.summarizedTokens + summaryTokens,
            conversationTokens = effectiveUsage.breakdown.conversationTokens + recallTokens,
        )
        ContextUsage(
            usedTokens = foldedBreakdown.totalTokens,
            limitTokens = budget,
            compactionThresholdTokens = compactionThresholdTokens,
            declaredTokens = effectiveContextWindow ?: budget,
            systemTokens = totalSystemTokens,
            toolTokens = effectiveUsage.toolTokens,
            conversationTokens = effectiveUsage.conversationTokens + recallTokens,
            compacted = summaryTokens > 0 || effectiveUsage.keepFromIndex > 0,
            cachedTokens = totalCachedTokens,
            cacheHitRatePercent = cacheHitPct,
            foldingRatioPercent = foldingRatioPercent,
            breakdown = foldedBreakdown,
        )

    }
        // estimateEffectiveUsage là O(n) và stateIn chạy trên Main; chuyển khỏi Main để không chặn khung hình đầu.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ContextUsage())

    /** 各 MCP 服务的实时连通性状态（与 McpManager 共享，聊天挂载面板 / 设置页联动）。 */
    val mcpConnectionStates: StateFlow<Map<String, McpConnectionState>> = mcpManager.connectionStates

    fun refreshMcpConnections() {
        viewModelScope.launch { mcpManager.refreshConnections() }
    }

    fun setSkillEnabled(skillId: String, enabled: Boolean) {
        viewModelScope.launch {
            agentSkillRepository.setEnabled(skillId, enabled)
        }
    }

    fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        viewModelScope.launch {
            mcpServerRepository.setEnabled(serverId, enabled)
            mcpManager.refreshConnections()
        }
    }

    /** 斜杠指令建议列表（当输入以 / 开头时实时过滤展示，自动合并已激活的专精技能与可用工作流）。 */
    val matchingCommands: StateFlow<List<SlashCommandItem>> = kotlinx.coroutines.flow.combine(
        _input,
        agentSkillRepository.activeSkills,
        workflowRepository.observeDefinitions(),
    ) { text, skills, workflows ->
        if (text.startsWith("/")) SlashCommands.filterCommands(context, text, skills, workflows)
        else emptyList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun skillToMentionItem(skill: top.wkbin.tianxuan.core.model.AgentSkill): MentionItem = MentionItem(
        id = skill.id,
        name = skill.name,
        description = skill.description,
        category = context.getString(R.string.chat_skill_category),
        type = MentionType.SKILL,
        icon = top.wkbin.tianxuan.ui.components.RuntimeIconName.Brain,
    )

    private fun mcpToMentionItem(
        mcp: top.wkbin.tianxuan.core.model.McpServerConfig,
        description: String = mcp.description,
    ): MentionItem = MentionItem(
        id = mcp.id,
        name = mcp.name,
        description = description,
        category = context.getString(R.string.chat_mcp_category),
        type = MentionType.MCP_SERVER,
        icon = top.wkbin.tianxuan.ui.components.RuntimeIconName.Cpu,
    )

    /** @ 艾特唤醒建议列表（当输入包含 @ 时实时过滤技能与 MCP 插件）。 */
    val matchingMentions: StateFlow<List<MentionItem>> = kotlinx.coroutines.flow.combine(
        _input,
        agentSkillRepository.allSkills,
        mcpServerRepository.servers,
    ) { text, skills, mcps ->
        val atIndex = text.lastIndexOf('@')
        if (atIndex < 0) return@combine emptyList()
        val mentionToken = text.substring(atIndex + 1)
        if (mentionToken.any { it.isWhitespace() }) return@combine emptyList()
        val query = mentionToken.lowercase()

        val skillMentions = skills.filter { it.isEnabled }.map(::skillToMentionItem)
        val mcpMentions = mcps.filter { it.isEnabled && !it.isBuiltin }.map { mcp ->
            mcpToMentionItem(mcp, context.getString(R.string.chat_mcp_service_description, mcp.transportType))
        }
        val all = skillMentions + mcpMentions
        if (query.isEmpty()) all
        else all.filter { it.name.lowercase().contains(query) || it.description.lowercase().contains(query) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 当前会话中明确被用户手动钉选常驻的技能与 MCP ID 集合（默认为空，不默认常驻）。 */
    private val _pinnedMentionIds = MutableStateFlow<Set<String>>(emptySet())
    val pinnedMentionIds: StateFlow<Set<String>> = _pinnedMentionIds.asStateFlow()

    /** 当前会话中已钉选常驻的技能与 MCP 列表（默认为空，仅在用户显式钉选后常驻展示并生效）。 */
    val pinnedCapabilities: StateFlow<List<MentionItem>> = kotlinx.coroutines.flow.combine(
        _pinnedMentionIds,
        agentSkillRepository.allSkills,
        mcpServerRepository.servers,
    ) { pinnedIds, skills, mcps ->
        if (pinnedIds.isEmpty()) return@combine emptyList()
        val skillItems = skills
            .filter { it.isEnabled && (it.id in pinnedIds || it.name.lowercase() in pinnedIds) }
            .map(::skillToMentionItem)
        val mcpItems = mcps
            .filter { it.isEnabled && !it.isBuiltin && (it.id in pinnedIds || it.name.lowercase() in pinnedIds) }
            .map(::mcpToMentionItem)
        skillItems + mcpItems
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun togglePinMention(id: String) {
        val target = id.trim().lowercase()
        _pinnedMentionIds.update { current ->
            if (target in current || current.any { it.equals(id, ignoreCase = true) }) {
                current.filterNot { it.equals(id, ignoreCase = true) || it == target }.toSet()
            } else {
                current + target
            }
        }
    }

    fun unpinMention(id: String) {
        val target = id.trim().lowercase()
        _pinnedMentionIds.update { current ->
            current.filterNot { it.equals(id, ignoreCase = true) || it == target }.toSet()
        }
    }

    fun pinMention(id: String) {
        val target = id.trim().lowercase()
        _pinnedMentionIds.update { it + target }
    }

    /** 当前输入框中已挂载的技能与 MCP 标签列表（用于输入框顶部展示高亮双排 Chips）。 */
    val attachedMentions: StateFlow<List<MentionItem>> = kotlinx.coroutines.flow.combine(
        _input,
        agentSkillRepository.allSkills,
        mcpServerRepository.servers,
    ) { text, skills, mcps ->
        if (!text.contains("@")) return@combine emptyList()
        val regex = Regex("""@([^\s@,，:：\n]+)""")
        val matchedNames = regex.findAll(text).map { it.groupValues[1].trim().lowercase() }.toSet()
        if (matchedNames.isEmpty()) return@combine emptyList()

        val matchedSkills = skills
            .filter { skill ->
                skill.isEnabled && (
                    skill.name.lowercase() in matchedNames || skill.id.lowercase() in matchedNames
                    )
            }
            .map(::skillToMentionItem)

        val matchedMcps = mcps
            .filter { mcp ->
                mcp.isEnabled && !mcp.isBuiltin && (
                    mcp.name.lowercase() in matchedNames || mcp.id.lowercase() in matchedNames
                    )
            }
            .map(::mcpToMentionItem)

        matchedSkills + matchedMcps
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _initializing = MutableStateFlow(true)
    val initializing: StateFlow<Boolean> = _initializing.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // 恢复最近会话；没有则新建
            val latest = sessionDao.observeAll().first().firstOrNull()
            if (latest != null) {
                harnessLoop.loadSession(latest.id)
            } else {
                harnessLoop.newSession(context.getString(R.string.chat_new_session))
            }
            _initializing.value = false
        }
    }

    fun onInputChanged(value: String) {
        setInput(value)
    }

    fun applySlashCommand(command: SlashCommandItem) {
        if (command.command == "/clear") {
            createSession(context.getString(R.string.chat_new_session))
            setInput("")
            notifyNewSessionCreated()
        } else {
            setInput(command.template)
        }
    }

    fun applyQuickPhrase(phrase: top.wkbin.tianxuan.core.model.QuickPhrase) {
        if (phrase.content.trim() == "/clear") {
            createSession(context.getString(R.string.chat_new_session))
            setInput("")
            notifyNewSessionCreated()
        } else {
            setInput(phrase.content)
        }
    }

    /** /clear 会静默重建会话，用 Toast 明确告知用户上下文已重置 */
    private fun notifyNewSessionCreated() {
        Toast.makeText(context, context.getString(R.string.chat_new_session_created), Toast.LENGTH_SHORT).show()
    }

    fun applyMention(item: MentionItem) {
        val text = _input.value
        val atIndex = text.lastIndexOf('@')
        val prefix = if (atIndex >= 0) text.substring(0, atIndex) else text
        // Persist the stable id so names containing spaces or punctuation cannot be
        // truncated by the mention parser; the attached chip still shows the friendly name.
        setInput("${prefix}@${item.id} ")
    }

    /** 从输入框中整块移除某个已挂载的 @能力 标签 */
    fun removeMention(item: MentionItem) {
        val current = _input.value
        // 正则替换 @name 及其后可能跟随的空格
        val updated = current.replace(Regex("""@${Regex.escape(item.name)}\s*"""), "")
            .replace(Regex("""@${Regex.escape(item.id)}\s*"""), "")
            .trimStart()
        setInput(updated)
    }

    fun triggerMentionInput() {
        val current = _input.value
        if (!current.endsWith("@")) {
            setInput(if (current.isBlank()) "@" else "$current @")
        }
    }

    fun setSendMode(mode: ComposerSendMode) {
        _sendMode.value = mode
        viewModelScope.launch { runCatching { settingsDataStore.setComposerSendMode(mode.name) } }
    }

    private val _pendingAttachments = MutableStateFlow<List<ChatAttachment>>(emptyList())

    /** 待发送附件；处理（复制/压缩/编码）在 IO 线程完成 */
    val pendingAttachments: StateFlow<List<ChatAttachment>> = _pendingAttachments.asStateFlow()

    /** 附件处理中（复制/压缩/编码期间为 true，UI 据此展示加载指示） */
    private val _attachmentsProcessing = MutableStateFlow(false)
    val attachmentsProcessing: StateFlow<Boolean> = _attachmentsProcessing.asStateFlow()

    /** 需要以 Toast 提示用户的轻量通知（附件失败、模型档案已存在等），展示后调用 clearNotice() */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun clearNotice() {
        _notice.value = null
    }

    fun onAttachmentsPicked(uris: List<Uri>, isImage: Boolean) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            _attachmentsProcessing.value = true
            val items = uris.mapNotNull { AttachmentHelper.processUri(context, it, isImage) }
            val failed = uris.size - items.size
            if (failed > 0) {
                _notice.value = context.getString(R.string.chat_attachment_process_failed, failed)
            }
            _pendingAttachments.update { it + items }
            _attachmentsProcessing.value = false
        }
    }

    fun removeAttachment(attachment: ChatAttachment) {
        _pendingAttachments.update { list -> list.filter { it.id != attachment.id } }
    }

    /** 组装附件挂载说明并委托 send() 发送；View 只需在输入框非空或有附件时触发 */
    fun sendFromComposer() {
        val trimmedInput = _input.value.trim()
        val attachments = _pendingAttachments.value
        if (trimmedInput.isBlank() && attachments.isEmpty()) return
        val imageUrls = attachments.mapNotNull { it.base64DataUrl }
        val nonImageFiles = attachments.filter { !it.isImage }
        val fullMessage = buildString {
            if (trimmedInput.isNotBlank()) {
                append(trimmedInput)
            } else if (nonImageFiles.isNotEmpty()) {
                append(context.getString(R.string.chat_attachment_files_prompt))
            } else if (imageUrls.isNotEmpty()) {
                append(context.getString(R.string.chat_attachment_images_prompt))
            }
            if (attachments.isNotEmpty()) {
                append(context.getString(R.string.chat_attachment_mount_header))
                attachments.forEachIndexed { i, att ->
                    val guestPath = att.guestFilePath ?: "/attachments/${att.name}"
                    val kind = context.getString(if (att.isImage) R.string.chat_attachment_image else R.string.chat_attachment_file)
                    append(context.getString(R.string.chat_attachment_line, i + 1, kind, att.name, AttachmentHelper.formatFileSize(att.sizeBytes), guestPath))
                }
                append(context.getString(R.string.chat_attachment_access_hint))
            }
        }
        _pendingAttachments.value = emptyList()
        send(fullMessage, imageUrls)
    }

    fun send(customText: String? = null, imageUrls: List<String> = emptyList()) {
        val rawText = (customText ?: _input.value).trim()
        if (rawText.isBlank() && imageUrls.isEmpty()) return
        // /btw: câu hỏi phụ — trả lời riêng, không ghi vào lịch sử và không ngắt agent đang chạy.
        if (rawText.startsWith(BtwQuestionService.COMMAND)) {
            setInput("")
            askBtwFirst(rawText.removePrefix(BtwQuestionService.COMMAND).trim())
            return
        }
        WORKFLOW_COMMAND.matchEntire(rawText)?.let { match ->
            setInput("")
            val projectName = workspace.value.trim('/').removePrefix("workspace/").substringBefore('/').takeIf(String::isNotBlank).orEmpty()
            _workflowLaunchRequests.tryEmit(WorkflowLaunchRequest(match.groupValues[1].takeIf(String::isNotBlank), projectName))
            return
        }
        setInput("")

        val pinnedIds = _pinnedMentionIds.value
        val effectiveText = if (pinnedIds.isNotEmpty()) {
            val existingMentions = top.wkbin.tianxuan.harness.MentionExtractor.parse(rawText)
            val missingPins = pinnedIds.filter { pin ->
                pin.lowercase() !in existingMentions
            }
            if (missingPins.isNotEmpty()) {
                rawText + missingPins.joinToString(prefix = " ", separator = " ") { "@$it" }
            } else {
                rawText
            }
        } else {
            rawText
        }

        if (!running.value) {
            harnessLoop.send(effectiveText, imageUrls = imageUrls)
        } else {
            when (_sendMode.value) {
                ComposerSendMode.STEER -> harnessLoop.steer(effectiveText, imageUrls = imageUrls)
                ComposerSendMode.NEXT_RUN -> harnessLoop.send(effectiveText, imageUrls = imageUrls)
            }
        }
    }

    private companion object {
        val WORKFLOW_COMMAND = Regex("^/wf(?:\\s+([A-Za-z0-9_.-]+))?$")
    }

    /** 创建针对工具安装或沙箱异常的专属自愈会话并立即启动诊断 */
    fun startHealingTask(title: String, prompt: String) {
        viewModelScope.launch {
            harnessLoop.newSession(title = title)
            setInput("")
            harnessLoop.send(prompt)
        }
    }

    /** 重新生成最后一次回复 */
    fun regenerateLast() {
        if (running.value) return
        harnessLoop.regenerateLast()
    }

    fun retryToolCall(toolCallId: String) {
        if (running.value) return
        harnessLoop.retryToolCall(toolCallId)
    }

    fun createBranch(messageId: String, displayName: String) {
        val sessionId = currentSessionId.value
        if (sessionId.isBlank() || running.value) return
        viewModelScope.launch {
            runCatching {
                laneManager.createConversationBranch(sessionId, displayName, messageId)
                harnessLoop.activateBranch(messageId, sessionId)
            }
            _branchRefresh.value++
        }
    }

    fun switchBranch(branch: ConversationBranch) {
        val sessionId = currentSessionId.value
        if (sessionId.isBlank() || running.value) return
        viewModelScope.launch {
            harnessLoop.activateBranch(branch.leafId, sessionId)
            _branchRefresh.value++
        }
    }

    /** 编辑并重新发送某条用户消息 */
    fun editAndResend(userMessageId: String, newText: String) {
        if (running.value || newText.isBlank()) return
        harnessLoop.truncateAndResend(userMessageId, newText)
    }

    /** 删除单条消息 */
    fun deleteMessage(messageId: String) {
        viewModelScope.launch {
            harnessLoop.deleteMessage(messageId)
        }
    }

    fun stop() = harnessLoop.cancel()

    fun removePendingMessage(index: Int) = harnessLoop.removePendingMessage(index)

    fun removeQueuedPrompt(prompt: QueuedPrompt) {
        val sameQueue = queuedPrompts.value.filter { it.queue == prompt.queue }
        val index = sameQueue.indexOfFirst { it.id == prompt.id }
        if (index >= 0) harnessLoop.removeQueuedPrompt(prompt.queue, index)
    }

    /** 将排队消息转为即时修正（Steer）指令并插入下一轮 */
    fun convertQueuedPromptToSteer(prompt: QueuedPrompt) {
        removeQueuedPrompt(prompt)
        harnessLoop.steer(prompt.message.text, imageUrls = prompt.message.imageUrls)
    }

    /** 编辑排队消息：先移出队列（不发送），把原文回显到输入框，修改后由用户手动发送。 */
    fun editQueuedPrompt(prompt: QueuedPrompt) {
        removeQueuedPrompt(prompt)
        setInput(prompt.message.text)
    }

    fun clearPendingMessages() = harnessLoop.clearPendingMessages()

    fun clearError() = harnessLoop.clearError()

    /** 新建会话（支持自定义标题并关联工作区）。 */
    fun createSession(title: String = "", workspace: String = "", projectType: String = "") {
        viewModelScope.launch {
            harnessLoop.newSession(title.trim().ifBlank { context.getString(R.string.chat_new_session) }, workspace, projectType)
        }
    }

    fun switchSession(id: String) {
        viewModelScope.launch { harnessLoop.loadSession(id) }
    }

    fun deleteSession(id: String) {
        viewModelScope.launch { harnessLoop.deleteSession(id) }
    }

    fun renameSession(id: String, title: String) {
        viewModelScope.launch { harnessLoop.renameSession(id, title) }
    }

    // ---- 撤回到此轮（Checkpoint Rewind） ----

    /**
     * Quay lại lượt chứa [messageId] theo mốc checkpoint; CONVERSATION/BOTH sẽ tạo nhánh mới và chuyển sang.
     */
    fun rewindToMessage(messageId: String, scope: top.wkbin.tianxuan.harness.checkpoint.RewindScope) {
        viewModelScope.launch(Dispatchers.IO) {
            val sessionId = harnessLoop.currentSessionId.value
            val target = harnessLoop.sessionCheckpoints(sessionId)
                .firstOrNull { it.anchorMessageId == messageId }
            if (target == null) {
                _notice.value = context.getString(R.string.chat_rewind_no_checkpoint)
                return@launch
            }
            runCatching {
                val plan = harnessLoop.prepareRewind(sessionId, target.turn, scope)
                val result = harnessLoop.commitRewind(plan, workspace.value)
                val forkedSessionId = result.forkedSessionId
                if (forkedSessionId != null) {
                    harnessLoop.loadSession(forkedSessionId)
                }
                // Rewind thành công dùng Snackbar có nút hoàn tác; lỗi/không mốc thì dùng _notice.
                _rewindCompletedEvents.tryEmit(
                    buildString {
                        append(context.getString(R.string.chat_rewind_done, result.filesRestored, result.filesDeleted))
                        if (forkedSessionId != null) append(" · ").append(context.getString(R.string.chat_rewind_switched))
                        result.note?.let { append("\n").append(it) }
                    },
                )
            }.onFailure { throwable ->
                _notice.value = context.getString(R.string.chat_rewind_failed, throwable.message ?: context.getString(R.string.chat_unknown_error))
            }
        }
    }

    private val _rewindCompletedEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 4,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** rewind 成功完成的事件（消息正文）；UI 以 Snackbar 呈现并附「撤销回滚」动作。 */
    val rewindCompletedEvents: kotlinx.coroutines.flow.SharedFlow<String> = _rewindCompletedEvents

    /** 撤销最近一次 rewind：文件还原到 rewind 前状态（对话侧切回原会话即可）。 */
    fun undoLastRewind() {
        viewModelScope.launch(Dispatchers.IO) {
            val sessionId = harnessLoop.currentSessionId.value
            runCatching { harnessLoop.undoRewind(sessionId, workspace.value) }.getOrNull()
                ?.let { result ->
                    _notice.value = buildString {
                        append(context.getString(R.string.chat_rewind_undone, result.filesRestored, result.filesDeleted))
                        result.note?.let { append("\n").append(it) }
                    }
                }
                ?: run { _notice.value = context.getString(R.string.chat_rewind_no_undo) }
        }
    }

    // ---- 模型管理 ----

    private val _providerModelIds = MutableStateFlow<List<String>>(emptyList())
    val providerModelIds: StateFlow<List<String>> = _providerModelIds.asStateFlow()

    private val _discoveringProviderModels = MutableStateFlow(false)
    val discoveringProviderModels: StateFlow<Boolean> = _discoveringProviderModels.asStateFlow()

    private val _providerModelDiscoveryError = MutableStateFlow<String?>(null)
    val providerModelDiscoveryError: StateFlow<String?> = _providerModelDiscoveryError.asStateFlow()

    private val _modelPickerProfileId = MutableStateFlow<String?>(null)
    val modelPickerProfileId: StateFlow<String?> = _modelPickerProfileId.asStateFlow()

    fun addModel(name: String, provider: String, model: String, baseUrl: String) {
        val trimmedName = name.trim().ifBlank { model }
        val trimmedModel = model.trim()
        if (trimmedModel.isBlank()) return
        viewModelScope.launch {
            try {
                val id = "${provider.trim().lowercase()}-${trimmedModel.lowercase()}"
                    .replace(Regex("[^a-z0-9-]"), "-")
                if (aiModelDao.findById(id) != null) {
                    _notice.value = context.getString(R.string.chat_model_profile_exists)
                    return@launch
                }
                profileWriter.upsertProfile(
                    AiProfileWriter.UpsertRequest(
                        id = id,
                        name = trimmedName,
                        provider = provider.trim().ifBlank { trimmedModel },
                        model = trimmedModel,
                        baseUrl = baseUrl.trim(),
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _notice.value = context.getString(R.string.chat_model_save_failed, e.message ?: e::class.simpleName)
            }
        }
    }

    fun setActiveModel(id: String) {
        selectModel(id)
    }

    private val _subagentResult = MutableStateFlow<SubagentResultUiState?>(null)
    val subagentResult: StateFlow<SubagentResultUiState?> = _subagentResult.asStateFlow()

    fun openSubagentResult(branch: ConversationBranch) {
        if (branch.kind != ConversationBranchKind.SUBAGENT || branch.laneName.isNullOrBlank()) return
        val sessionId = currentSessionId.value.takeIf { it.isNotBlank() } ?: return
        _subagentResult.value = SubagentResultUiState(sessionId = sessionId, branch = branch)
        loadSubagentResult(sessionId, branch)
    }

    fun refreshSubagentResult() {
        val current = _subagentResult.value ?: return
        _subagentResult.value = current.copy(loading = true, error = null)
        loadSubagentResult(current.sessionId, current.branch)
    }

    fun closeSubagentResult() {
        _subagentResult.value = null
    }

    private fun loadSubagentResult(sessionId: String, branch: ConversationBranch) {
        val laneName = branch.laneName ?: return
        viewModelScope.launch {
            runCatching {
                val latestBranch = laneManager.branches(sessionId)
                    .firstOrNull { it.kind == ConversationBranchKind.SUBAGENT && it.laneName == laneName }
                    ?: branch
                latestBranch to laneManager.subagentTranscript(sessionId, laneName)
            }.onSuccess { (latestBranch, transcript) ->
                val current = _subagentResult.value
                if (current?.sessionId == sessionId && current.branch.laneName == laneName) {
                    _subagentResult.value = current.copy(
                        branch = latestBranch,
                        messages = transcript,
                        loading = false,
                        error = null,
                    )
                }
            }.onFailure { throwable ->
                val current = _subagentResult.value
                if (current?.sessionId == sessionId && current.branch.laneName == laneName) {
                    _subagentResult.value = current.copy(
                        loading = false,
                        error = throwable.message ?: context.getString(R.string.chat_subagent_result_read_failed),
                    )
                }
            }
        }
    }

    fun selectModel(id: String, subModel: String? = null) {
        viewModelScope.launch {
            val sessionId = currentSessionId.value.takeIf { it.isNotBlank() } ?: return@launch
            sessionModelSwitcher.switchModel(
                sessionId = sessionId,
                profileId = id,
                variant = subModel,
                compactIfNeeded = !running.value,
            )
        }
    }

    /** 打开某供应商档案后，通过 v1/models 拉取同端点可用模型列表。 */
    fun openProviderModelPicker(profileId: String) {
        _modelPickerProfileId.value = profileId
        discoverProviderModels(profileId)
    }

    fun closeProviderModelPicker() {
        _modelPickerProfileId.value = null
        _providerModelIds.value = emptyList()
        _providerModelDiscoveryError.value = null
        _discoveringProviderModels.value = false
    }

    fun discoverProviderModels(profileId: String) {
        viewModelScope.launch {
            val profile = aiModelDao.findById(profileId) ?: return@launch
            _discoveringProviderModels.value = true
            _providerModelDiscoveryError.value = null
            _providerModelIds.value = emptyList()
            val provider = providerCatalog.find(profile.provider)
            val baseUrl = profile.baseUrl.ifBlank { provider.baseUrl }
            val cleanUrl = ProviderEndpointPolicy.normalizeUrl(baseUrl)
            if (!ProviderEndpointPolicy.isSafeBaseUrl(cleanUrl)) {
                _providerModelDiscoveryError.value = context.getString(R.string.chat_model_discovery_bad_url)
                _discoveringProviderModels.value = false
                return@launch
            }
            val apiKey = profile.secretRef.takeIf { it.isNotBlank() }
                ?.let { providerRepository.readModelApiKeys(it).firstOrNull() }
                ?: providerRepository.readApiKey()
            runCatching { modelDiscovery.discover(provider, cleanUrl, apiKey) }
                .onSuccess { ids ->
                    _providerModelIds.value = ids
                    if (ids.isEmpty()) {
                        _providerModelDiscoveryError.value = context.getString(R.string.chat_model_discovery_empty)
                    }
                }
                .onFailure {
                    Log.w(TAG, "Khám phá mô hình thất bại profile=$profileId", it)
                    _providerModelDiscoveryError.value = context.getString(R.string.chat_model_discovery_failed)
                }
            _discoveringProviderModels.value = false
        }
    }

    /**
     * Chọn model ID cho phiên hiện tại trong cùng hồ sơ, không đổi hồ sơ để khỏi ảnh hưởng phiên khác.
     */
    fun switchModelInProfile(profileId: String, modelId: String) {
        val trimmed = modelId.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            val sessionId = currentSessionId.value.takeIf { it.isNotBlank() } ?: return@launch
            sessionModelSwitcher.switchModel(
                sessionId = sessionId,
                profileId = profileId,
                variant = trimmed,
                compactIfNeeded = !running.value,
            )
            closeProviderModelPicker()
        }
    }

    fun updateActiveModelReasoning(mode: String?, effort: String?) {
        viewModelScope.launch {
            val sessionModelId = currentSessionId.value.takeIf { it.isNotBlank() }
                ?.let { sessionDao.findById(it)?.modelId }
            val profile = sessionModelId?.let { aiModelDao.findById(it) } ?: aiModelDao.activeModel() ?: return@launch
            aiModelDao.updateReasoning(profile.id, mode, effort)
        }
    }

    fun deleteModel(id: String) {
        viewModelScope.launch {
            profileWriter.deleteProfile(id)
        }
    }
}

internal fun mergeHistoricalAndLiveEvents(
    sessionId: String,
    messages: List<HarnessMessage>,
    live: List<HarnessEvent>,
): List<HarnessEvent> {
    if (sessionId.isBlank()) return emptyList()
    if (live.isEmpty()) return synthesizeHistoricalEvents(sessionId, messages)
    if (messages.isEmpty()) return live

    val liveEntryIds = mutableSetOf<String>()
    live.forEach { event ->
        when (event) {
            is HarnessEvent.ProviderRoundSettled -> event.entryId?.let { liveEntryIds.add(it) }
            is HarnessEvent.ToolCallStarted -> liveEntryIds.add(event.toolCallId)
            is HarnessEvent.ToolCallSettled -> liveEntryIds.add(event.toolCallId)
            else -> Unit
        }
    }

    val liveMinTimestamp = live.minOfOrNull { it.timestamp } ?: Long.MAX_VALUE
    val priorMessages = messages.filter { msg ->
        msg.createdAt < liveMinTimestamp && !liveEntryIds.contains(msg.id)
    }

    if (priorMessages.isEmpty()) return live

    val priorEvents = synthesizeHistoricalEvents(sessionId, priorMessages)
    return priorEvents + live
}

private fun synthesizeHistoricalEvents(sessionId: String, messages: List<HarnessMessage>): List<HarnessEvent> {
    if (sessionId.isBlank() || messages.isEmpty()) return emptyList()
    val events = mutableListOf<HarnessEvent>()
    var currentRound = 0
    var opId = "hist-$sessionId"
    val toolCallMap = messages.filterIsInstance<ToolCall>().associateBy { it.id }

    messages.forEach { msg ->
        when (msg) {
            is UserMessage -> {
                currentRound++
                opId = "hist-${msg.id}"
                events.add(
                    HarnessEvent.OperationStarted(
                        sessionId = sessionId,
                        timestamp = msg.createdAt,
                        operationId = opId,
                        laneName = "main",
                    )
                )
            }
            is AssistantText -> {
                events.add(
                    HarnessEvent.ProviderRoundStarted(
                        sessionId = sessionId,
                        timestamp = msg.createdAt,
                        operationId = opId,
                        round = currentRound,
                        attempt = 1,
                        modelId = null,
                    )
                )
                events.add(
                    HarnessEvent.ProviderRoundSettled(
                        sessionId = sessionId,
                        timestamp = msg.createdAt,
                        operationId = opId,
                        round = currentRound,
                        entryId = msg.id,
                        inputTokens = 0L,
                        outputTokens = msg.text.length.toLong(),
                    )
                )
            }
            is ToolCall -> {
                events.add(
                    HarnessEvent.ToolCallStarted(
                        sessionId = sessionId,
                        timestamp = msg.createdAt,
                        operationId = opId,
                        toolCallId = msg.id,
                        toolName = msg.tool.name.lowercase(),
                    )
                )
            }
            is ToolResult -> {
                val call = toolCallMap[msg.toolCallId]
                val toolName = call?.tool?.name?.lowercase() ?: "tool"
                events.add(
                    HarnessEvent.ToolCallSettled(
                        sessionId = sessionId,
                        timestamp = msg.createdAt,
                        operationId = opId,
                        toolCallId = msg.toolCallId,
                        toolName = toolName,
                        success = msg.success,
                        durationMs = msg.durationMs,
                    )
                )
            }
            else -> Unit
        }
    }
    return events
}

enum class ComposerSendMode(val queue: PromptQueue) {
    STEER(PromptQueue.STEER),
    NEXT_RUN(PromptQueue.NEXT_RUN),
}

private data class ContextUsageInputs(
    val currentMessages: List<HarnessMessage>,
    val activeModel: AiModelEntity?,
    val defaultBudget: Int,
)

private data class ContextUsageCalculation(
    val inputs: ContextUsageInputs,
    val sessionId: String,
    val compactionEnabled: Boolean,
    val foldingRatioPercent: Int,
)

data class ContextUsage(
    val usedTokens: Int = 0,
    /**
     * Cửa sổ ngữ cảnh của mô hình (mẫu số của phần trăm); ngưỡng gấp thật xem [compactionThresholdTokens].
     */
    val limitTokens: Int = 128_000,
    /** 达到该 token 数后下一次请求会触发历史压缩。 */
    val compactionThresholdTokens: Int = 116_000,
    /**
     * Cửa sổ ngữ cảnh hiệu lực của mô hình; chỉ để chú thích, không tính phần trăm.
     */
    val declaredTokens: Int = 128_000,
    /** 历史折叠线比例（%）。面板据此标注「按 X% 折叠」，使折叠决策对用户可见。 */
    val foldingRatioPercent: Int = ContextWindowPolicy.DEFAULT_FOLDING_RATIO_PERCENT,
    val systemTokens: Int = 0,
    val toolTokens: Int = 0,
    val conversationTokens: Int = 0,
    val compacted: Boolean = false,
    val cachedTokens: Long = 0L,
    val cacheHitRatePercent: Int? = null,
    val breakdown: ContextUsageBreakdown = ContextUsageBreakdown(),
)

data class MentionItem(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val type: MentionType,
    val icon: top.wkbin.tianxuan.ui.components.RuntimeIconName,
)

enum class MentionType {
    SKILL, MCP_SERVER
}

/**
 * 分支列表重投影的触发键。
 *
 * Gộp nhiều luồng thành một khóa so sánh được để chỉ chiếu lại khi thật sự có thay đổi.
 */
private data class ProjectionKey(
    val sessionId: String,
    val messageRevision: Pair<Int, String?>,
    val refresh: Int,
    val eventRevision: Pair<Int, Int>,
)
