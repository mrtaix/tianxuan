package top.wkbin.tianxuan.ui.settings

import android.app.Application
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import top.wkbin.tianxuan.core.datastore.AgentPreferences
import top.wkbin.tianxuan.core.datastore.AgentServerPreferences
import top.wkbin.tianxuan.core.datastore.AppearancePreferences
import top.wkbin.tianxuan.core.datastore.FirstUseGuidePreferences
import top.wkbin.tianxuan.core.datastore.RuntimePreferences
import top.wkbin.tianxuan.core.datastore.TerminalPreferences
import top.wkbin.tianxuan.core.datastore.BrowserPreferences
import top.wkbin.tianxuan.core.database.AiModelRepository
import top.wkbin.tianxuan.core.database.AiModelEntity
import top.wkbin.tianxuan.core.database.AgentSkillRepository
import top.wkbin.tianxuan.core.database.McpServerRepository
import top.wkbin.tianxuan.core.database.StorageMountBindingRepository
import top.wkbin.tianxuan.core.tools.ProviderRepository
import top.wkbin.tianxuan.harness.ContextWindowPolicy
import top.wkbin.tianxuan.core.tools.ToolManager
import top.wkbin.tianxuan.core.tools.AiProfileWriter
import top.wkbin.tianxuan.core.tools.AiProfileBackupCodec
import top.wkbin.tianxuan.core.tools.AgentModelDiscovery
import top.wkbin.tianxuan.core.tools.AgentProviderCatalog
import top.wkbin.tianxuan.core.tools.AgentModelConnectionTester
import top.wkbin.tianxuan.core.tools.ProviderEndpointPolicy
import top.wkbin.tianxuan.core.model.ExecutionMode
import top.wkbin.tianxuan.core.model.McpConnectionState
import top.wkbin.tianxuan.core.model.McpAuthState
import top.wkbin.tianxuan.core.model.McpAuthMode
import top.wkbin.tianxuan.core.model.RuntimeState
import top.wkbin.tianxuan.runtime.LinuxEnvironmentManager
import top.wkbin.tianxuan.runtime.RuntimePathManager
import top.wkbin.tianxuan.runtime.proot.QemuCompatibilityLayout
import top.wkbin.tianxuan.runtime.privilege.PhantomProcessLimitStatus
import top.wkbin.tianxuan.runtime.privilege.PrivilegeManager
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import java.io.BufferedOutputStream
import top.wkbin.tianxuan.core.model.AiModelProfileExport


class SettingsViewModel(
    private val application: Application,
    private val logger: top.wkbin.tianxuan.core.common.logging.AppLogger,
    private val appearancePreferences: AppearancePreferences,
    private val terminalPreferences: TerminalPreferences,
    private val runtimePreferences: RuntimePreferences,
    private val agentPreferences: AgentPreferences,
    private val firstUseGuidePreferences: FirstUseGuidePreferences,
    private val providerRepository: ProviderRepository,
    private val aiModelDao: AiModelRepository,
    private val modelDiscovery: AgentModelDiscovery,
    private val providerCatalogRepository: AgentProviderCatalog,
    private val connectionTester: AgentModelConnectionTester,
    private val privilegeManager: PrivilegeManager,
    private val mcpManager: top.wkbin.tianxuan.harness.mcp.McpManager,
    private val linuxRuntime: top.wkbin.tianxuan.runtime.LinuxRuntime,
    private val pathManager: RuntimePathManager,
    private val linuxEnvironmentManager: LinuxEnvironmentManager,
    private val appUpdateManager: top.wkbin.tianxuan.core.network.AppUpdateManager,
    private val subagentRepository: top.wkbin.tianxuan.core.database.AgentSubagentRepository,
    private val agentSkillRepository: AgentSkillRepository,
    private val mcpServerRepository: McpServerRepository,
    private val mcpOAuthCoordinator: top.wkbin.tianxuan.harness.mcp.oauth.McpOAuthCoordinator,
    private val mcpOAuthCredentials: top.wkbin.tianxuan.core.database.McpOAuthCredentialRepository,
    private val storageMountBindingRepository: StorageMountBindingRepository,
    private val approvalRepository: top.wkbin.tianxuan.core.database.AgentApprovalRepository,
    private val backupService: top.wkbin.tianxuan.core.backup.BackupService,
    private val remotePluginService: top.wkbin.tianxuan.core.plugin.RemotePluginService,
    private val remotePluginStore: top.wkbin.tianxuan.core.plugin.RemotePluginStore,
    private val sessionDao: top.wkbin.tianxuan.core.database.HarnessSessionRepository,
    private val toolManager: ToolManager,
    private val quickPhraseRepository: top.wkbin.tianxuan.core.database.QuickPhraseRepository,
    private val profileWriter: AiProfileWriter,
    private val profileBackupCodec: AiProfileBackupCodec,
    private val webChatBridgeServer: top.wkbin.tianxuan.runtime.webchat.WebChatBridgeServer? = null,
    private val browserPrefs: BrowserPreferences,
    private val agentServerPreferences: AgentServerPreferences,
    private val translationManager: top.wkbin.tianxuan.core.common.translation.TranslationManager,
    private val skillInstallationManager: top.wkbin.tianxuan.core.tools.skill.SkillInstallationManager? = null,
    private val clawHubClient: top.wkbin.tianxuan.core.tools.skill.ClawHubClient? = null,
) : ViewModel() {
    val installedDistros = linuxRuntime.installedDistros
    val activeDistroId = linuxRuntime.activeDistroId
    val runtimeState = linuxRuntime.state

    val environmentVariables = linuxEnvironmentManager.variables
    val environmentValues = linuxEnvironmentManager.values
    val effectiveEnvironment = linuxEnvironmentManager.effectiveEnvironment

    private val _environmentLoading = MutableStateFlow(false)
    val environmentLoading: StateFlow<Boolean> = _environmentLoading.asStateFlow()

    private val _environmentError = MutableStateFlow<String?>(null)
    val environmentError: StateFlow<String?> = _environmentError.asStateFlow()

    init {
        viewModelScope.launch {
            subagentRepository.ensureInitialized()
            agentSkillRepository.ensureInitialized()
            mcpServerRepository.ensureInitialized()
            quickPhraseRepository.ensureInitialized()
            loadClawHubMarket()
        }
        viewModelScope.launch {
            combine(linuxRuntime.state, linuxRuntime.activeDistroId) { state, distroId ->
                (state is RuntimeState.Ready) to distroId
            }
                .distinctUntilChanged()
                .collectLatest { (ready, distroId) ->
                    if (ready) refreshEnvironmentVariables(distroId)
                }
        }
        viewModelScope.launch {
            combine(
                linuxRuntime.activeDistroId,
                toolManager.installProgress,
                toolManager.localPluginImportState,
            ) { distroId, _, _ ->
                QemuCompatibilityLayout.isReady(pathManager.tianxuanRootDir(distroId))
            }
                .flowOn(Dispatchers.IO)
                .distinctUntilChanged()
                .collectLatest { ready ->
                    _qemuCompatibilityReady.value = ready
                    if (ready) _qemuCompatibilityMessage.value = null
                }
        }
    }

    val environmentPrivacyMode: StateFlow<Boolean> = agentPreferences.environmentPrivacyMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setEnvironmentPrivacyMode(enabled: Boolean) {
        viewModelScope.launch { agentPreferences.setEnvironmentPrivacyMode(enabled) }
    }

    fun addEnvironmentVariable(key: String, value: String, note: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _environmentLoading.value = true
            val result = linuxEnvironmentManager.add(key, value, note)
            finishEnvironmentOperation(result, onResult)
        }
    }

    fun updateEnvironmentVariable(id: String, key: String, value: String?, note: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _environmentLoading.value = true
            val result = linuxEnvironmentManager.update(id, key, value, note)
            finishEnvironmentOperation(result, onResult)
        }
    }

    fun deleteEnvironmentVariable(id: String) {
        viewModelScope.launch {
            _environmentLoading.value = true
            finishEnvironmentOperation(linuxEnvironmentManager.delete(id))
        }
    }

    fun refreshEnvironmentVariables(distroId: String = linuxRuntime.activeDistroId.value) {
        viewModelScope.launch {
            _environmentLoading.value = true
            finishEnvironmentOperation(linuxEnvironmentManager.refresh(distroId))
        }
    }

    fun clearEnvironmentError() {
        _environmentError.value = null
    }

    private fun finishEnvironmentOperation(result: Result<Unit>, onResult: (Boolean) -> Unit = {}) {
        _environmentLoading.value = false
        _environmentError.value = result.exceptionOrNull()?.message
        onResult(result.isSuccess)
    }

    // ---- 终端外观与显示定制 ----      val terminalFontSize: StateFlow<Int> = terminalPreferences.terminalFontSize
        .stateIn(viewModelScope, SharingStarted.Eagerly, 13)

    val terminalColorScheme: StateFlow<String> = terminalPreferences.terminalColorScheme
        .stateIn(viewModelScope, SharingStarted.Eagerly, "obsidian")

    val terminalHapticsEnabled: StateFlow<Boolean> = terminalPreferences.terminalHapticsEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val appFontScale: StateFlow<Float> = appearancePreferences.appFontScale
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val chengmingBackgroundUri: StateFlow<String?> = appearancePreferences.chengmingBackgroundUri
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setTerminalFontSize(sizeSp: Int) {
        viewModelScope.launch { terminalPreferences.setTerminalFontSize(sizeSp) }
    }

    fun setTerminalColorScheme(scheme: String) {
        viewModelScope.launch { terminalPreferences.setTerminalColorScheme(scheme) }
    }

    fun setTerminalHapticsEnabled(enabled: Boolean) {
        viewModelScope.launch { terminalPreferences.setTerminalHapticsEnabled(enabled) }
    }

    fun setAppFontScale(scale: Float) {
        viewModelScope.launch { appearancePreferences.setAppFontScale(scale) }
    }

    fun setChengmingBackgroundUri(uri: String?) {
        viewModelScope.launch { appearancePreferences.setChengmingBackgroundUri(uri) }
    }

    // ---- 应用版本更新机制 ----      val autoCheckUpdates: StateFlow<Boolean> = appearancePreferences.autoCheckUpdates
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val webChatStatus: StateFlow<top.wkbin.tianxuan.runtime.webchat.WebChatServerStatus> =
        webChatBridgeServer?.status ?: MutableStateFlow(top.wkbin.tianxuan.runtime.webchat.WebChatServerStatus()).asStateFlow()

    fun toggleWebChatServer(enabled: Boolean, port: Int = 8899) {
        if (enabled) {
            webChatBridgeServer?.start(port)
        } else {
            webChatBridgeServer?.stop()
        }
    }

    private val _updateCheckState = MutableStateFlow<top.wkbin.tianxuan.core.model.UpdateCheckState>(top.wkbin.tianxuan.core.model.UpdateCheckState.Idle)
    val updateCheckState: StateFlow<top.wkbin.tianxuan.core.model.UpdateCheckState> = _updateCheckState.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    fun setAutoCheckUpdates(enabled: Boolean) {
        viewModelScope.launch { appearancePreferences.setAutoCheckUpdates(enabled) }
    }

    fun replayFirstUseGuides() {
        viewModelScope.launch { firstUseGuidePreferences.clearFirstUseGuides() }
    }

    fun checkForUpdates(currentVersion: String) {
        viewModelScope.launch {
            _updateCheckState.value = top.wkbin.tianxuan.core.model.UpdateCheckState.Checking
            val res = appUpdateManager.checkUpdate(currentVersion)
            res.onSuccess { info ->
                _updateCheckState.value = top.wkbin.tianxuan.core.model.UpdateCheckState.Success(info)
            }.onFailure { err ->
                _updateCheckState.value = top.wkbin.tianxuan.core.model.UpdateCheckState.Error(err.message ?: "Failed to check for updates. Please check your network connection")
            }
        }
    }

    fun downloadAndInstall(apkUrl: String) {
        viewModelScope.launch {
            _isDownloading.value = true
            _downloadProgress.value = 0f
            val res = appUpdateManager.downloadApk(apkUrl) { downloaded, total ->
                if (total != null && total > 0) {
                    _downloadProgress.value = downloaded.toFloat() / total.toFloat()
                } else {
                    _downloadProgress.value = null
                }
            }
            _isDownloading.value = false
            res.mapCatching { apkFile ->
                _downloadProgress.value = 1f
                appUpdateManager.installApk(apkFile)
            }.onFailure { err ->
                _downloadProgress.value = null
                _updateCheckState.value = top.wkbin.tianxuan.core.model.UpdateCheckState.Error("Failed to download the update package: ${err.message}")
            }
        }
    }

    fun clearUpdateState() {
        _updateCheckState.value = top.wkbin.tianxuan.core.model.UpdateCheckState.Idle
        _downloadProgress.value = null
        _isDownloading.value = false
    }

    private val _currentReleaseNotes = MutableStateFlow<String?>(null)
    val currentReleaseNotes: StateFlow<String?> = _currentReleaseNotes.asStateFlow()

    private val _isLoadingReleaseNotes = MutableStateFlow(false)
    val isLoadingReleaseNotes: StateFlow<Boolean> = _isLoadingReleaseNotes.asStateFlow()

    fun loadCurrentReleaseNotes(currentVersion: String) {
        viewModelScope.launch {
            _isLoadingReleaseNotes.value = true
            val bundled = appUpdateManager.getBundledReleaseNotes()
            if (bundled.isNotBlank()) {
                _currentReleaseNotes.value = bundled
            }
            val latestNotes = appUpdateManager.getOrFetchCurrentReleaseNotes(currentVersion)
            if (latestNotes.isNotBlank()) {
                _currentReleaseNotes.value = latestNotes
            }
            _isLoadingReleaseNotes.value = false
        }
    }

    fun switchActiveDistro(distroId: String) {
        viewModelScope.launch {
            linuxRuntime.switchActiveDistro(distroId)
        }
    }

    data class DistroInstallUiState(
        val isInstalling: Boolean = false,
        val progressText: String? = null,
        val progressFraction: Float = 0f,
        val errorMessage: String? = null,
    )

    private val _distroInstallState = MutableStateFlow(DistroInstallUiState())
    val distroInstallState: StateFlow<DistroInstallUiState> = _distroInstallState.asStateFlow()

    fun clearDistroInstallError() {
        _distroInstallState.value = _distroInstallState.value.copy(errorMessage = null)
    }

    fun installDistro(request: top.wkbin.tianxuan.runtime.RuntimeInstallRequest) {
        if (_distroInstallState.value.isInstalling) return
        viewModelScope.launch {
            _distroInstallState.value = DistroInstallUiState(
                isInstalling = true,
                progressText = "Preparing to download the image...",
                progressFraction = 0.05f,
            )
            val res = linuxRuntime.installDistro(request) { p ->
                _distroInstallState.value = _distroInstallState.value.copy(
                    progressText = if (p.totalMegabytes != null) {
                        "Downloading: ${p.downloadedMegabytes} / ${p.totalMegabytes} MB"
                    } else {
                        "Downloaded: ${p.downloadedMegabytes} MB"
                    },
                    progressFraction = (p.fraction ?: 0f) * 0.8f + 0.1f,
                )
            }
            if (res is top.wkbin.tianxuan.core.common.result.AppResult.Success) {
                // 安装成功：重置进度状态，UI 据此关闭安装弹窗                  _distroInstallState.value = DistroInstallUiState()
            } else {
                res.errorOrNull()?.let { logger.e("Distro install failed: ${it.message}", it.cause) }
                _distroInstallState.value = _distroInstallState.value.copy(
                    isInstalling = false,
                    errorMessage = "Installation failed. Check your network connection and storage space, then try again.",
                )
            }
        }
    }

    private val _restoringDistroId = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val restoringDistroId: StateFlow<String?> = _restoringDistroId.asStateFlow()

    fun resetDistro(distroId: String, onResult: ((Boolean, String) -> Unit)? = null) {
        if (_restoringDistroId.value != null) return
        _restoringDistroId.value = distroId
        viewModelScope.launch {
            val res = linuxRuntime.resetSandbox(distroId)
            if (res is top.wkbin.tianxuan.core.common.result.AppResult.Success) {
                toolManager.resetDistroState(distroId)
            }
            _restoringDistroId.value = null
            if (res is top.wkbin.tianxuan.core.common.result.AppResult.Success) {
                onResult?.invoke(true, "Restored to the initial state")
            } else {
                res.errorOrNull()?.let { logger.e("Distro reset failed: ${it.message}", it.cause) }
                onResult?.invoke(false, "Failed to reset the sandbox. Please try again later.")
            }
        }
    }

    private val _deletingDistroId = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val deletingDistroId: StateFlow<String?> = _deletingDistroId.asStateFlow()

    fun uninstallDistro(distroId: String, onResult: ((Boolean, String) -> Unit)? = null) {
        if (_deletingDistroId.value != null) return
        _deletingDistroId.value = distroId
        viewModelScope.launch {
            val res = linuxRuntime.uninstallDistro(distroId)
            _deletingDistroId.value = null
            if (res is top.wkbin.tianxuan.core.common.result.AppResult.Success) {
                onResult?.invoke(true, "System deleted successfully")
            } else {
                res.errorOrNull()?.let { logger.e("Distro uninstall failed: ${it.message}", it.cause) }
                onResult?.invoke(false, "Failed to delete the system. Please try again later.")
            }
        }
    }

    private val persistedMcpServers = mcpServerRepository.servers
        .stateIn(viewModelScope, SharingStarted.Eagerly, top.wkbin.tianxuan.core.model.BuiltinMcpPresets.presets)

    private val _mcpToggleOverrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val mcpToggleOverrides: StateFlow<Map<String, Boolean>> = _mcpToggleOverrides.asStateFlow()
    val mcpServers: StateFlow<List<top.wkbin.tianxuan.core.model.McpServerConfig>> = combine(
        persistedMcpServers, _mcpToggleOverrides,
    ) { servers, overrides ->
        servers.map { server ->
            overrides[server.id]?.let { server.copy(isEnabled = it) } ?: server
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, top.wkbin.tianxuan.core.model.BuiltinMcpPresets.presets)

    val mcpConnectionStates: StateFlow<Map<String, McpConnectionState>> = mcpManager.connectionStates

    private val _mcpAuthOverrides = MutableStateFlow<Map<String, McpAuthState>>(emptyMap())

    fun markMcpAuthorizing(serverId: String) {
        _mcpAuthOverrides.value = _mcpAuthOverrides.value + (serverId to McpAuthState.Authorizing)
    }

    fun markMcpAuthError(serverId: String, message: String) {
        _mcpAuthOverrides.value = _mcpAuthOverrides.value + (serverId to McpAuthState.Error(message))
    }

    fun clearMcpAuthOverride(serverId: String) {
        _mcpAuthOverrides.value = _mcpAuthOverrides.value - serverId
    }

    /** MCP OAuth 状态独立于在线状态，token 不进入 UI。 */
    val mcpAuthStates: StateFlow<Map<String, McpAuthState>> = combine(
        mcpServers,
        mcpOAuthCredentials.authorizedServerIds(),
        mcpOAuthCoordinator.states,
    ) { servers, authorizedIds, overrides ->
        servers.associate { server ->
            server.id to (overrides[server.id] ?: when {
                server.authMode != McpAuthMode.OAUTH -> McpAuthState.Unsupported
                server.id in authorizedIds -> McpAuthState.Authorized(expiresAt = null)
                else -> McpAuthState.Unauthenticated
            })
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    suspend fun beginMcpAuthorization(server: top.wkbin.tianxuan.core.model.McpServerConfig): String =
        mcpOAuthCoordinator.begin(server)

    fun logoutMcpAuthorization(serverId: String) {
        viewModelScope.launch {
            mcpOAuthCoordinator.logout(serverId)
            mcpManager.invalidateServer(serverId)
            mcpManager.refreshConnections()
        }
    }


    fun refreshMcpConnections() {
        viewModelScope.launch { mcpManager.refreshConnections() }
    }

    fun toggleMcpServer(serverId: String, enabled: Boolean) {
        _mcpToggleOverrides.value = _mcpToggleOverrides.value + (serverId to enabled)
        viewModelScope.launch {
            try {
                mcpServerRepository.setEnabled(serverId, enabled)
                persistedMcpServers.first { servers -> servers.any { it.id == serverId && it.isEnabled == enabled } }
                _mcpToggleOverrides.value = _mcpToggleOverrides.value - serverId
                mcpManager.refreshConnection(serverId)
            } catch (error: Exception) {
                _mcpToggleOverrides.value = _mcpToggleOverrides.value - serverId
                logger.e("Failed to toggle MCP switch: $serverId", error)
            }
        }
    }

    val browserGates: StateFlow<BrowserGateState> = combine(
        browserPrefs.allowRemoteConnect(),
        browserPrefs.allowEvalJs(),
        browserPrefs.allowHooks(),
        browserPrefs.allowCdp(),
        browserPrefs.allowVConsole(),
    ) { remote, evalJs, hooks, cdp, vConsole ->
        BrowserGateState(remote, evalJs, hooks, cdp, vConsole)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BrowserGateState())

    fun setBrowserAllowRemoteConnect(enabled: Boolean) {
        viewModelScope.launch { browserPrefs.setAllowRemoteConnect(enabled) }
    }

    fun setBrowserAllowEvalJs(enabled: Boolean) {
        viewModelScope.launch { browserPrefs.setAllowEvalJs(enabled) }
    }

    fun setBrowserAllowHooks(enabled: Boolean) {
        viewModelScope.launch { browserPrefs.setAllowHooks(enabled) }
    }

    fun setBrowserAllowCdp(enabled: Boolean) {
        viewModelScope.launch { browserPrefs.setAllowCdp(enabled) }
    }

    fun setBrowserAllowVConsole(enabled: Boolean) {
        viewModelScope.launch { browserPrefs.setAllowVConsole(enabled) }
    }

    /** Ảnh chụp cấu hình MCP server: bật/tắt, cổng, LAN, lớp ghi, token lưu bền. */
    val agentServerState: StateFlow<AgentServerState> = combine(
        agentServerPreferences.enabled,
        agentServerPreferences.port,
        agentServerPreferences.allowRemote,
        agentServerPreferences.allowWriteTools,
        agentServerPreferences.token,
    ) { enabled, port, allowRemote, allowWriteTools, token ->
        AgentServerState(enabled, port, allowRemote, allowWriteTools, token)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AgentServerState())

    fun setAgentServerEnabled(enabled: Boolean) {
        viewModelScope.launch { agentServerPreferences.setEnabled(enabled) }
    }

    fun setAgentServerPort(port: Int) {
        viewModelScope.launch { agentServerPreferences.setPort(port.coerceIn(1024, 65535)) }
    }

    fun setAgentServerAllowRemote(enabled: Boolean) {
        viewModelScope.launch { agentServerPreferences.setAllowRemote(enabled) }
    }

    fun setAgentServerAllowWriteTools(enabled: Boolean) {
        viewModelScope.launch { agentServerPreferences.setAllowWriteTools(enabled) }
    }

    /** 重置被控端令牌：外部客户端需同步更新配置。 */
    fun resetAgentServerToken() {
        viewModelScope.launch {
            agentServerPreferences.setToken(UUID.randomUUID().toString().replace("-", ""))
        }
    }

    fun saveMcpServer(server: top.wkbin.tianxuan.core.model.McpServerConfig) {
        viewModelScope.launch {
            mcpServerRepository.save(server)
            mcpManager.refreshConnections()
        }
    }

    fun deleteMcpServer(serverId: String) {
        viewModelScope.launch {
            mcpManager.invalidateServer(serverId)
            mcpOAuthCredentials.deleteForServer(serverId)
            mcpServerRepository.delete(serverId)
            mcpManager.refreshConnections()
        }
    }

    suspend fun testMcpServer(server: top.wkbin.tianxuan.core.model.McpServerConfig): Result<List<top.wkbin.tianxuan.core.model.McpToolInfo>> {
        return mcpManager.testServer(server)
    }

    private val _localMcpDiscovery = MutableStateFlow<LocalMcpDiscoveryState>(LocalMcpDiscoveryState.Idle)
    /** 127.0.0.1 上已完成 MCP 握手的服务；仅用于设置页展示，不会自动写入配置。 */
    val localMcpDiscovery: StateFlow<LocalMcpDiscoveryState> = _localMcpDiscovery.asStateFlow()

    /**
     * Dò cổng đang lắng nghe trên máy và xác nhận bằng MCP initialize + tools/list, không quét toàn bộ cổng.
     */
    fun discoverLocalMcpServers() {
        viewModelScope.launch {
            _localMcpDiscovery.value = LocalMcpDiscoveryState.Scanning
            val existingUrls = mcpServers.value.map { it.serverUrl.trimEnd('/') }.toSet()
            val candidates = withContext(Dispatchers.IO) { localLoopbackMcpCandidates() }
                .filterNot { it.serverUrl.trimEnd('/') in existingUrls }
            try {
                val probeLimiter = Semaphore(4)
                val found = candidates.map { candidate ->
                    async(Dispatchers.IO) {
                        val tools = probeLimiter.withPermit {
                            kotlinx.coroutines.withTimeoutOrNull(6_000) {
                                mcpManager.testServer(candidate.server).getOrNull()
                            }
                        }
                        tools?.let { candidate.copy(toolCount = it.size) }
                    }
                }.awaitAll().filterNotNull().sortedBy { it.serverUrl }
                _localMcpDiscovery.value = LocalMcpDiscoveryState.Results(found)
            } catch (throwable: Throwable) {
                _localMcpDiscovery.value = LocalMcpDiscoveryState.Error(
                    throwable.message ?: "Failed to discover local MCP servers",
                )
            }
        }
    }

    /** 用户首选模式；即使本次启动降级也保留，用于下次自动恢复。 */
    val executionMode: StateFlow<ExecutionMode> = runtimePreferences.preferredExecutionMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ExecutionMode.PROOT)
    val effectiveExecutionMode: StateFlow<ExecutionMode> = runtimePreferences.effectiveExecutionMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ExecutionMode.PROOT)
    val privilegeState = privilegeManager.state

    private val _switchingMode = MutableStateFlow(false)
    val switchingMode: StateFlow<Boolean> = _switchingMode.asStateFlow()

    fun switchExecutionMode(mode: ExecutionMode, onResult: (Boolean, String) -> Unit) {
        if (_switchingMode.value) return
        viewModelScope.launch {
            _switchingMode.value = true
            val result = privilegeManager.switchMode(mode)
            _switchingMode.value = false
            if (result.isSuccess) {
                val authorized = result.getOrNull()
                onResult(true, authorized?.details ?: "Switched to ${mode.title} successfully")
            } else {
                onResult(false, result.errorOrNull()?.message ?: "Authorization failed")
            }
        }
    }

    private val _phantomProcessStatus = MutableStateFlow<PhantomProcessLimitStatus?>(null)
    val phantomProcessStatus: StateFlow<PhantomProcessLimitStatus?> = _phantomProcessStatus.asStateFlow()

    private val _phantomProcessBusy = MutableStateFlow(false)
    val phantomProcessBusy: StateFlow<Boolean> = _phantomProcessBusy.asStateFlow()

    private val _phantomProcessMessage = MutableStateFlow<String?>(null)
    val phantomProcessMessage: StateFlow<String?> = _phantomProcessMessage.asStateFlow()

    val phantomProcessAdbCommand: String = PrivilegeManager.PHANTOM_PROCESS_ADB_COMMAND

    fun refreshPhantomProcessLimit() {
        if (_phantomProcessBusy.value) return
        viewModelScope.launch {
            _phantomProcessBusy.value = true
            try {
                _phantomProcessStatus.value = privilegeManager.checkPhantomProcessLimit()
            } finally {
                _phantomProcessBusy.value = false
            }
        }
    }

    fun removePhantomProcessLimit() {
        if (_phantomProcessBusy.value) return
        viewModelScope.launch {
            _phantomProcessBusy.value = true
            try {
                val result = privilegeManager.removePhantomProcessLimit()
                _phantomProcessMessage.value = if (result.success) {
                    "The unlock command succeeded, and the system status was refreshed."
                } else {
                    result.stderr.ifBlank { "Unlock failed (exit code ${result.exitCode})" }
                }
                _phantomProcessStatus.value = privilegeManager.checkPhantomProcessLimit()
            } finally {
                _phantomProcessBusy.value = false
            }
        }
    }

    fun clearPhantomProcessMessage() {
        _phantomProcessMessage.value = null
    }

    val providerCatalog = providerCatalogRepository.providers

    val models: StateFlow<List<AiModelEntity>> = aiModelDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val developerMode: StateFlow<Boolean> = appearancePreferences.developerMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val qemuCompatibilityEnabled: StateFlow<Boolean> = runtimePreferences.qemuCompatibilityEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _qemuCompatibilityMessage = MutableStateFlow<String?>(null)
    val qemuCompatibilityMessage: StateFlow<String?> = _qemuCompatibilityMessage.asStateFlow()

    private val _qemuCompatibilityReady = MutableStateFlow(false)
    val qemuCompatibilityReady: StateFlow<Boolean> = _qemuCompatibilityReady.asStateFlow()

    val themeMode: StateFlow<String> = appearancePreferences.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, "system")

    val themeStyle: StateFlow<String> = appearancePreferences.themeStyle
        .stateIn(viewModelScope, SharingStarted.Eagerly, "material_you")

    fun setThemeStyle(style: String) {
        viewModelScope.launch {
            appearancePreferences.setThemeStyle(style)
        }
    }

    val dynamicColorEnabled: StateFlow<Boolean> = appearancePreferences.dynamicColorEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setDynamicColorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            appearancePreferences.setDynamicColorEnabled(enabled)
        }
    }

    val provider: StateFlow<String> = providerRepository.provider
        .stateIn(viewModelScope, SharingStarted.Eagerly, "OpenAI")
    val apiKeyConfigured: StateFlow<Boolean> = providerRepository.apiKeyConfigured
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val baseUrl: StateFlow<String> = providerRepository.baseUrl
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val model: StateFlow<String> = providerRepository.model
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    // ---- Agent 配置与管理 ----      val thinkingExpanded: StateFlow<Boolean> = agentPreferences.thinkingExpanded
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val translationModelStatus: StateFlow<top.wkbin.tianxuan.core.common.translation.TranslationModelStatus> =
        translationManager.status

    val thinkingAutoTranslate: StateFlow<Boolean> = agentPreferences.thinkingAutoTranslate
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun downloadTranslationModel(requireWifi: Boolean = false) {
        viewModelScope.launch {
            translationManager.downloadModel(requireWifi)
        }
    }

    fun deleteTranslationModel() {
        viewModelScope.launch {
            translationManager.deleteModel()
        }
    }

    fun refreshTranslationModelStatus() {
        translationManager.refreshStatus()
    }

    fun setThinkingAutoTranslate(value: Boolean) {
        viewModelScope.launch {
            agentPreferences.setThinkingAutoTranslate(value)
        }
    }
    val chatRoundCollapse: StateFlow<Boolean> = agentPreferences.chatRoundCollapse
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun setChatRoundCollapse(value: Boolean) { viewModelScope.launch { agentPreferences.setChatRoundCollapse(value) } }

    private val remotePluginsController = RemotePluginController(remotePluginService, remotePluginStore, viewModelScope)
    val remotePlugins: StateFlow<List<InstalledRemotePlugin>> = remotePluginsController.plugins
    suspend fun installRemotePlugin(url: String) = remotePluginsController.install(url)
    suspend fun toggleRemotePlugin(id: String, on: Boolean) = remotePluginsController.toggle(id, on)
    suspend fun removeRemotePlugin(id: String) = remotePluginsController.remove(id)
    suspend fun checkRemotePluginUpdates() = remotePluginsController.checkUpdates()

    /** Xuất bản sao lưu (hội thoại + cài đặt đã chọn) ra chuỗi JSON. */
    suspend fun exportBackup(): String = backupService.export()

    /** Nhập bản sao lưu từ JSON; trả về thống kê để UI báo lại. */
    suspend fun importBackup(rawJson: String): Result<top.wkbin.tianxuan.core.backup.RestoreResult> =
        backupService.import(rawJson)

    val queueSendAfterToolBatch: StateFlow<Boolean> = agentPreferences.queueSendAfterToolBatch
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun setQueueSendAfterToolBatch(value: Boolean) { viewModelScope.launch { agentPreferences.setQueueSendAfterToolBatch(value) } }

    val customSystemPromptEnabled: StateFlow<Boolean> = agentPreferences.customSystemPromptEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setCustomSystemPromptEnabled(enabled: Boolean) {
        viewModelScope.launch { agentPreferences.setCustomSystemPromptEnabled(enabled) }
    }

    val customSystemPrompt: StateFlow<String> = agentPreferences.customSystemPrompt
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    fun setCustomSystemPrompt(prompt: String) {
        viewModelScope.launch { agentPreferences.setCustomSystemPrompt(prompt) }
    }

    val agentCharName: StateFlow<String> = agentPreferences.agentCharName
        .stateIn(viewModelScope, SharingStarted.Eagerly, top.wkbin.tianxuan.core.datastore.SettingsDataStore.DEFAULT_AGENT_CHAR_NAME)

    fun setAgentCharName(name: String) {
        viewModelScope.launch { agentPreferences.setAgentCharName(name) }
    }

    val agentUserName: StateFlow<String> = agentPreferences.agentUserName
        .stateIn(viewModelScope, SharingStarted.Eagerly, top.wkbin.tianxuan.core.datastore.SettingsDataStore.DEFAULT_AGENT_USER_NAME)

    fun setAgentUserName(name: String) {
        viewModelScope.launch { agentPreferences.setAgentUserName(name) }
    }

    val defaultReasoningDepth: StateFlow<String> = agentPreferences.defaultReasoningDepth
        .stateIn(viewModelScope, SharingStarted.Eagerly, "auto")

    val contextCompactionEnabled: StateFlow<Boolean> = agentPreferences.contextCompactionEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val maxToolRounds: StateFlow<Int> = agentPreferences.maxToolRounds
        .stateIn(viewModelScope, SharingStarted.Eagerly, 100)

    val roundLimitAutoContinuations: StateFlow<Int> = agentPreferences.roundLimitAutoContinuations
        .stateIn(viewModelScope, SharingStarted.Eagerly, agentPreferences.defaultRoundLimitAutoContinuations)

    val autoWorkspaceCwd: StateFlow<Boolean> = agentPreferences.autoWorkspaceCwd
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val commandOutputCompressionEnabled: StateFlow<Boolean> = agentPreferences.commandOutputCompressionEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val baseCommandTimeoutSeconds: StateFlow<Int> = agentPreferences.baseCommandTimeoutSeconds
        .stateIn(viewModelScope, SharingStarted.Eagerly, agentPreferences.defaultBaseCommandTimeoutSeconds)

    val approvalMode: StateFlow<top.wkbin.tianxuan.core.model.ApprovalMode> = approvalRepository.mode
        .stateIn(viewModelScope, SharingStarted.Eagerly, top.wkbin.tianxuan.core.model.ApprovalMode.ASSISTED)

    val runMode: StateFlow<top.wkbin.tianxuan.core.model.RunMode> = approvalRepository.runMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, top.wkbin.tianxuan.core.model.RunMode.BUILD)

    val contextBudgetTokens: StateFlow<Int> = agentPreferences.contextBudgetTokens
        .stateIn(viewModelScope, SharingStarted.Eagerly, 128_000)

    /**
     * Giới hạn ngữ cảnh hiệu lực của mô hình đang bật; null thì dùng ngân sách toàn cục.
     */
    val activeModelDeclaredTokens: StateFlow<Int?> = models.map { list ->
        list.firstOrNull { it.isActive }?.let { model ->
            ContextWindowPolicy.resolveContextWindow(model.contextTokens, model.model, model.provider)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Ngân sách ngữ cảnh thực tế, cùng cách tính với engine.
     *
     * 设置页的「折叠线预览」必须基于本值计算，才能做到「填多少、看到多少、按多少折叠」三处一致。
     */
    val effectiveContextBudget: StateFlow<Int> = combine(
        activeModelDeclaredTokens,
        contextBudgetTokens,
    ) { declared, fallback ->
        ContextWindowPolicy.clampedBudget(declared, fallback)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 128_000)

    /**
     * Tỉ lệ ngưỡng gấp lịch sử (%, mặc định 100); giảm xuống để tóm tắt sớm hơn.
     */
    val contextFoldingRatioPercent: StateFlow<Int> = agentPreferences.contextFoldingRatioPercent
        .stateIn(viewModelScope, SharingStarted.Eagerly, ContextWindowPolicy.DEFAULT_FOLDING_RATIO_PERCENT)

    fun setContextFoldingRatioPercent(value: Int) {
        viewModelScope.launch { agentPreferences.setContextFoldingRatioPercent(value) }
    }

    val maxToolsPerRound: StateFlow<Int> = agentPreferences.maxToolsPerRound
        .stateIn(viewModelScope, SharingStarted.Eagerly, 12)

    val maxConsecutiveFailures: StateFlow<Int> = agentPreferences.maxConsecutiveFailures
        .stateIn(viewModelScope, SharingStarted.Eagerly, 8)

    val allSkills: StateFlow<List<top.wkbin.tianxuan.core.model.AgentSkill>> = agentSkillRepository.allSkills
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _skillArchiveMessage = MutableStateFlow<String?>(null)
    val skillArchiveMessage: StateFlow<String?> = _skillArchiveMessage.asStateFlow()

    /** Skill 归档导入结果是否失败（类型化标记，避免 UI 用字符串匹配判断样式）。 */
    private val _skillArchiveMessageIsError = MutableStateFlow(false)
    val skillArchiveMessageIsError: StateFlow<Boolean> = _skillArchiveMessageIsError.asStateFlow()

    // ClawHub 市场与端侧静态安全审计状态      private val _clawHubMarketSkills = MutableStateFlow<List<top.wkbin.tianxuan.core.model.skill.ClawHubMarketItem>>(emptyList())
    val clawHubMarketSkills: StateFlow<List<top.wkbin.tianxuan.core.model.skill.ClawHubMarketItem>> = _clawHubMarketSkills.asStateFlow()

    private val _isMarketLoading = MutableStateFlow(false)
    val isMarketLoading: StateFlow<Boolean> = _isMarketLoading.asStateFlow()

    /** 当前市场列表是否来自内置离线精选包（远端 ClawHub 未接入或不可达）。 */
    private val _isMarketOfflinePreset = MutableStateFlow(true)
    val isMarketOfflinePreset: StateFlow<Boolean> = _isMarketOfflinePreset.asStateFlow()

    private val _isPreparingInstall = MutableStateFlow(false)
    val isPreparingInstall: StateFlow<Boolean> = _isPreparingInstall.asStateFlow()

    private val _preparingSkillId = MutableStateFlow<String?>(null)
    val preparingSkillId: StateFlow<String?> = _preparingSkillId.asStateFlow()

    private val _isCommittingInstallation = MutableStateFlow(false)
    val isCommittingInstallation: StateFlow<Boolean> = _isCommittingInstallation.asStateFlow()

    private val _pendingSkillInspection = MutableStateFlow<top.wkbin.tianxuan.core.tools.skill.SkillInstallInspection?>(null)
    val pendingSkillInspection: StateFlow<top.wkbin.tianxuan.core.tools.skill.SkillInstallInspection?> = _pendingSkillInspection.asStateFlow()

    fun loadClawHubMarket(query: String? = null, category: String? = null) {
        val client = clawHubClient ?: return
        viewModelScope.launch {
            _isMarketLoading.value = true
            when (val res = client.fetchMarketCatalog(query, category)) {
                is top.wkbin.tianxuan.core.common.result.AppResult.Success -> {
                    val installedIds = allSkills.value.map { it.id.removePrefix("custom_") }.toSet()
                    _clawHubMarketSkills.value = res.data.map { item ->
                        item.copy(isInstalled = item.id in installedIds || "custom_${item.id}" in allSkills.value.map { it.id }.toSet())
                    }
                    _isMarketOfflinePreset.value = client.lastCatalogUsedOfflineFallback
                }
                is top.wkbin.tianxuan.core.common.result.AppResult.Failure -> {
                    logger.w("Failed to load ClawHub skill marketplace: ${res.error.message}", res.error.cause)
                }
            }
            _isMarketLoading.value = false
        }
    }

    fun prepareInstallMarketSkill(skillId: String) {
        val installer = skillInstallationManager ?: run {
            _skillArchiveMessage.value = "The skill security audit and installation engine is not ready"
            _skillArchiveMessageIsError.value = true
            return
        }
        if (_isPreparingInstall.value) return
        viewModelScope.launch {
            _isPreparingInstall.value = true
            _preparingSkillId.value = skillId
            when (val res = installer.prepareMarketSkill(skillId)) {
                is top.wkbin.tianxuan.core.common.result.AppResult.Success -> {
                    _pendingSkillInspection.value = res.data
                }
                is top.wkbin.tianxuan.core.common.result.AppResult.Failure -> {
                    _skillArchiveMessage.value = "Failed to prepare the skill: ${res.error.message}"
                    _skillArchiveMessageIsError.value = true
                }
            }
            _isPreparingInstall.value = false
            _preparingSkillId.value = null
        }
    }

    fun inspectLocalSkillZip(uri: Uri) {
        val installer = skillInstallationManager ?: run {
            importSkillArchives(listOf(uri))
            return
        }
        viewModelScope.launch {
            try {
                val bos = java.io.ByteArrayOutputStream()
                application.contentResolver.openInputStream(uri)?.use { stream ->
                    top.wkbin.tianxuan.core.common.files.BoundedStreamCopy.copy(
                        input = stream,
                        output = bos,
                        maxBytes = top.wkbin.tianxuan.core.tools.skill.SkillPackageParser.MAX_ZIP_TOTAL_BYTES,
                        policy = top.wkbin.tianxuan.core.common.files.BoundedStreamCopy.OverflowPolicy.ABORT,
                    )
                } ?: error("Unable to read the selected ZIP file")
                val inspection = installer.inspectZipBytes(bos.toByteArray(), fallbackId = "custom_zip")
                _pendingSkillInspection.value = inspection
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // 取消必须透传
            } catch (e: Throwable) {
                _skillArchiveMessage.value = "Failed to parse or audit the skill package: ${e.message}"
                _skillArchiveMessageIsError.value = true
            }
        }
    }

    fun confirmSkillInstallation() {
        val inspection = _pendingSkillInspection.value ?: return
        val installer = skillInstallationManager ?: return
        if (!_isCommittingInstallation.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                val skillsDir = File(pathManager.attachmentsDir, "skills").apply { mkdirs() }
                val skill = installer.commitInstallation(inspection, skillsDir)
                _skillArchiveMessage.value = "Skill “${skill.name}” passed on-device static review and was installed successfully!"
                _skillArchiveMessageIsError.value = false
                _pendingSkillInspection.value = null
                loadClawHubMarket()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // 取消必须透传
            } catch (e: Throwable) {
                _skillArchiveMessage.value = "Installation failed: ${e.message}"
                _skillArchiveMessageIsError.value = true
            } finally {
                _isCommittingInstallation.value = false
            }
        }
    }

    fun dismissSkillInspection() {
        _pendingSkillInspection.value = null
    }

    val autoSubagentDelegationEnabled: StateFlow<Boolean> = subagentRepository.autoDelegationEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val allSubagents: StateFlow<List<top.wkbin.tianxuan.core.model.AgentSubagent>> = subagentRepository.profiles
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val allPlugins: StateFlow<List<top.wkbin.tianxuan.core.model.AgentPlugin>> = agentPreferences.allPlugins
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val skillEvolutionSuggestions: StateFlow<Boolean> = agentPreferences.skillEvolutionSuggestions
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setSkillEvolutionSuggestions(enabled: Boolean) {
        viewModelScope.launch { agentPreferences.setSkillEvolutionSuggestions(enabled) }
    }

    fun setThinkingExpanded(value: Boolean) { viewModelScope.launch { agentPreferences.setThinkingExpanded(value) } }

    fun setDefaultReasoningDepth(value: String) {
        viewModelScope.launch { agentPreferences.setDefaultReasoningDepth(value) }
    }

    fun setContextCompactionEnabled(value: Boolean) { viewModelScope.launch { agentPreferences.setContextCompactionEnabled(value) } }

    fun setMaxToolRounds(value: Int) {
        viewModelScope.launch { agentPreferences.setMaxToolRounds(value) }
    }

    fun setRoundLimitAutoContinuations(value: Int) {
        viewModelScope.launch { agentPreferences.setRoundLimitAutoContinuations(value) }
    }

    fun setAutoWorkspaceCwd(value: Boolean) {
        viewModelScope.launch { agentPreferences.setAutoWorkspaceCwd(value) }
    }

    fun setCommandOutputCompressionEnabled(value: Boolean) {
        viewModelScope.launch { agentPreferences.setCommandOutputCompressionEnabled(value) }
    }

    fun setBaseCommandTimeoutSeconds(value: Int) {
        viewModelScope.launch { agentPreferences.setBaseCommandTimeoutSeconds(value) }
    }

    fun setApprovalMode(mode: top.wkbin.tianxuan.core.model.ApprovalMode) {
        viewModelScope.launch {
            approvalRepository.setMode(mode)
            // 会话创建时快照了当时的全局模式；全局改动必须传导到已有会话，
            // 否则执行层（ToolExecutor 优先读会话模式）仍按旧模式要求审批。              sessionDao.setApprovalModeForAll(mode.id, System.currentTimeMillis())
        }
    }

    fun setRunMode(mode: top.wkbin.tianxuan.core.model.RunMode) {
        // 仅作为新建会话的初始值，不传导到已有会话：运行意图是会话内的临时选择，
        // 聊天顶部可随时单独切换，全局改动若覆盖会丢失用户的显式设置。          viewModelScope.launch { approvalRepository.setRunMode(mode) }
    }

    fun setContextBudgetTokens(value: Int) {
        viewModelScope.launch { agentPreferences.setContextBudgetTokens(value) }
    }

    fun setMaxToolsPerRound(value: Int) {
        viewModelScope.launch { agentPreferences.setMaxToolsPerRound(value) }
    }

    fun setMaxConsecutiveFailures(value: Int) {
        viewModelScope.launch { agentPreferences.setMaxConsecutiveFailures(value) }
    }

    fun toggleSkill(skillId: String, enabled: Boolean) {
        viewModelScope.launch { agentSkillRepository.setEnabled(skillId, enabled) }
    }

    fun addCustomSkill(name: String, description: String, systemPrompt: String, command: String?) {
        val trimmedName = name.trim()
        val trimmedPrompt = systemPrompt.trim()
        if (trimmedName.isBlank() || trimmedPrompt.isBlank()) return
        val id = "custom_" + java.util.UUID.randomUUID().toString().take(8)
        val skill = top.wkbin.tianxuan.core.model.AgentSkill(
            id = id,
            name = trimmedName,
            description = description.trim().ifBlank { "Custom skill" },
            systemPrompt = trimmedPrompt,
            triggerCommand = command?.trim()?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("/")) it else "/$it" },
            iconName = "Code",
            isEnabled = true,
            isBuiltin = false,
            category = "自定义",
        )
        viewModelScope.launch { agentSkillRepository.addCustom(skill) }
    }

    fun deleteCustomSkill(skillId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val resourcePath = allSkills.value.firstOrNull { it.id == skillId }?.resourcePath
            agentSkillRepository.deleteCustom(skillId)
            resourcePath?.let(::deleteOwnedSkillDirectory)
        }
    }

    fun importSkillArchives(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val successes = mutableListOf<String>()
            val failures = mutableListOf<String>()
            uris.forEach { uri ->
                runCatching { importSingleSkillArchive(uri) }
                    .onSuccess { successes += it }
                    .onFailure { failures += it.message ?: "Failed to import the Skill archive" }
            }
            if (failures.isEmpty()) {
                _skillArchiveMessageIsError.value = false
                _skillArchiveMessage.value = if (successes.size == 1) successes.first() else "Batch import complete: ${successes.size} items\n${successes.joinToString("\n")}"
            } else if (successes.isEmpty()) {
                _skillArchiveMessageIsError.value = true
                _skillArchiveMessage.value = if (failures.size == 1) failures.first() else "Batch import failed: ${failures.size} items\n${failures.joinToString("\n")}"
            } else {
                _skillArchiveMessageIsError.value = true
                _skillArchiveMessage.value = "Batch import complete: ${successes.size} succeeded, ${failures.size} failed\n\nSucceeded:\n${successes.joinToString("\n")}\n\nFailed:\n${failures.joinToString("\n")}"
            }
        }
    }

    /** 手动批量导入：扫描 attachments/skills 与工作区 skills 目录，把未入库的 Skill 文件夹一次性注册。 */
    fun scanSkillDirectories() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { agentSkillRepository.syncFromDirectories(skillScanRoots()) }
                .onSuccess { imported ->
                    _skillArchiveMessageIsError.value = false
                    _skillArchiveMessage.value = when (imported.size) {
                        0 -> "Directory scan complete. No new Skills found (already imported Skills are not registered again)."
                        1 -> "Directory scan complete. Imported 1 item: “${imported.first().name}”"
                        else -> "Directory scan complete. Imported ${imported.size} items:\n${imported.joinToString("\n") { "· ${it.name}" }}"
                    }
                }
                .onFailure {
                    _skillArchiveMessageIsError.value = true
                    _skillArchiveMessage.value = it.message ?: "Failed to scan the Skill directory"
                }
        }
    }

    /**
     * Nhập Skill từ thư mục SAF: tìm đệ quy thư mục có SKILL.md, copy cả cây vào attachments/skills rồi quét.
     */
    fun importSkillsFromTree(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val treeRoot = DocumentFile.fromTreeUri(application, uri) ?: error("Unable to access the selected directory")
                val targetRoot = File(pathManager.attachmentsDir, "skills").apply { mkdirs() }
                val copied = importDocumentTree(treeRoot, targetRoot)
                check(copied > 0) { "No Skill folders containing SKILL.md were found in the selected directory or its subdirectories" }
                val imported = agentSkillRepository.syncFromDirectories(skillScanRoots())
                "Custom directory import complete. Found and registered ${imported.size} Skills"
            }.onSuccess {
                _skillArchiveMessageIsError.value = false
                _skillArchiveMessage.value = it
            }.onFailure {
                _skillArchiveMessageIsError.value = true
                _skillArchiveMessage.value = it.message ?: "Failed to import from the custom directory"
            }
        }
    }

    /** 递归遍历 SAF 目录，把顶层 Skill 目录复制到 [targetRoot]；返回复制的目录数。 */
    private fun importDocumentTree(dir: DocumentFile, targetRoot: File): Int {
        var count = 0
        dir.listFiles().filter { it.isDirectory }.forEach { child ->
            if (isDocumentSkillDir(child)) {
                val name = uniqueDirName(targetRoot, child.name ?: "skill")
                copyDocumentTree(child, File(targetRoot, name))
                count++
            } else {
                count += importDocumentTree(child, targetRoot)
            }
        }
        return count
    }

    private fun isDocumentSkillDir(dir: DocumentFile): Boolean =
        dir.listFiles().any { it.isFile && it.name?.lowercase() in AgentSkillRepository.SKILL_PROMPT_FILE_NAMES }

    /** 递归复制 SAF 目录到宿主文件系统；脚本文件标记为可执行。 */
    private fun copyDocumentTree(src: DocumentFile, dest: File) {
        dest.mkdirs()
        src.listFiles().forEach { entry ->
            val name = entry.name ?: return@forEach
            if (entry.isDirectory) {
                copyDocumentTree(entry, File(dest, name))
            } else {
                val out = File(dest, name)
                application.contentResolver.openInputStream(entry.uri)?.use { input ->
                    BufferedOutputStream(out.outputStream()).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (name.substringAfterLast('.', "").lowercase() in setOf("sh", "py", "js")) {
                    out.setExecutable(true, false)
                }
            }
        }
    }

    /** 生成不冲突的目标目录名：已存在则追加序号。 */
    private fun uniqueDirName(targetRoot: File, base: String): String {
        val safe = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "skill" }
        var candidate = safe
        var index = 2
        while (File(targetRoot, candidate).exists()) {
            candidate = "${safe}_$index"
            index++
        }
        return candidate
    }

    private suspend fun importSingleSkillArchive(uri: Uri): String {
        var target: File? = null
        try {
            val id = "custom_" + UUID.randomUUID().toString().take(8)
            target = File(pathManager.attachmentsDir, "skills/$id").apply { mkdirs() }
            var entryCount = 0
            var totalBytes = 0L
            application.contentResolver.openInputStream(uri)?.use { source ->
                ZipInputStream(source).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        check(++entryCount <= MAX_SKILL_ARCHIVE_ENTRIES) { "The Skill archive exceeds the maximum of $MAX_SKILL_ARCHIVE_ENTRIES files" }
                        val relative = entry.name.replace('\\', '/')
                        check(relative.isNotBlank() && !relative.startsWith('/')) { "The Skill archive contains an invalid path" }
                        val out = File(target, relative)
                        require(out.canonicalPath.startsWith(target.canonicalPath + File.separator)) { "The Skill archive contains an invalid path" }
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else {
                            out.parentFile?.mkdirs()
                            var entryBytes = 0L
                            BufferedOutputStream(out.outputStream()).use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read < 0) break
                                    entryBytes += read
                                    totalBytes += read
                                    check(entryBytes <= MAX_SKILL_ENTRY_BYTES) { "A single Skill file cannot exceed 8 MB" }
                                    check(totalBytes <= MAX_SKILL_ARCHIVE_BYTES) { "The extracted Skill archive cannot exceed 32 MB" }
                                    output.write(buffer, 0, read)
                                }
                            }
                            if (relative.startsWith("scripts/") || relative.contains("/scripts/") || out.extension.lowercase() in setOf("sh", "py", "js")) {
                                out.setExecutable(true, false)
                            }
                        }
                        entry = zip.nextEntry
                    }
                }
            } ?: error("Unable to read the Skill archive")
            val promptFile = target.walkTopDown()
                .maxDepth(3)
                .filter { it.isFile && it.name.lowercase() in setOf("skill.md", "prompt.md") }
                .singleOrNull()
                ?: error("SKILL.md was not found in the archive")
            val markdown = promptFile.readText().trim()
            require(markdown.isNotBlank()) { "SKILL.md is empty" }
            val skillName = AgentSkillRepository.extractSkillMetadata(markdown, "name")
                ?: markdown.lineSequence().firstOrNull { it.startsWith("# ") }?.removePrefix("# ")?.trim()
                ?: promptFile.parentFile?.name
                ?: id
            val description = AgentSkillRepository.extractSkillMetadata(markdown, "description") ?: "Skill imported from an archive"
            val guestPath = "/attachments/skills/$id"
            val prompt = markdown + "\n\n[Skill resource directory] $guestPath\nBefore running any scripts included with this Skill, review their contents and arguments, then invoke them from this directory."
            agentSkillRepository.addCustom(top.wkbin.tianxuan.core.model.AgentSkill(id, skillName, description, prompt, isBuiltin = false, category = "自定义", resourcePath = target.absolutePath))
            return "Skill “$skillName” imported successfully. Script resources are located at $guestPath"
        } catch (error: Throwable) {
            target?.let(::deleteOwnedSkillDirectory)
            throw error
        }
    }

    fun clearSkillArchiveMessage() {
        _skillArchiveMessage.value = null
        _skillArchiveMessageIsError.value = false
    }

    private fun deleteOwnedSkillDirectory(directory: File) {
        val candidate = runCatching { directory.canonicalFile }.getOrNull() ?: return
        val roots = listOf(File(pathManager.attachmentsDir, "skills"), File(application.filesDir, "skills"), File(pathManager.workspaceDir, "skills"))
            .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        if (roots.any { candidate.path.startsWith(it.path + File.separator) }) candidate.deleteRecursively()
    }

    private fun deleteOwnedSkillDirectory(path: String) = deleteOwnedSkillDirectory(File(path))

    /** Skill 自动发现目录：共享附件区、工作区及项目根 `.agents/skills`（社区规范）。 */
    private fun skillScanRoots() = top.wkbin.tianxuan.core.database.AgentSkillRepository.standardScanRoots(
        attachmentsDir = pathManager.attachmentsDir,
        workspaceDir = pathManager.workspaceDir,
    )

    private companion object {
        const val MAX_SKILL_ARCHIVE_ENTRIES = 256
        const val MAX_SKILL_ENTRY_BYTES = 8L * 1024 * 1024
        const val MAX_SKILL_ARCHIVE_BYTES = 32L * 1024 * 1024
    }

    fun setAutoSubagentDelegationEnabled(enabled: Boolean) {
        viewModelScope.launch { subagentRepository.setAutoDelegationEnabled(enabled) }
    }

    fun toggleSubagent(profileId: String, enabled: Boolean) {
        viewModelScope.launch { subagentRepository.setEnabled(profileId, enabled) }
    }

    fun saveSubagent(
        previous: top.wkbin.tianxuan.core.model.AgentSubagent?,
        roleId: String,
        name: String,
        description: String,
        systemPrompt: String,
        defaultModelId: String?,
        defaultModelVariant: String?,
    ) {
        val normalizedId = roleId.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_')
        val trimmedName = name.trim()
        val trimmedPrompt = systemPrompt.trim()
        val normalizedDefaultModelId = defaultModelId?.trim()?.takeIf { it.isNotBlank() }
        if (normalizedId.isBlank() || trimmedName.isBlank() || trimmedPrompt.isBlank()) return
        viewModelScope.launch {
            val profile = top.wkbin.tianxuan.core.model.AgentSubagent(
                id = normalizedId,
                name = trimmedName,
                description = description.trim().ifBlank { "Custom subagent role" },
                systemPrompt = trimmedPrompt,
                defaultModelId = normalizedDefaultModelId,
                defaultModelVariant = normalizedDefaultModelId?.let {
                    defaultModelVariant?.trim()?.takeIf { variant -> variant.isNotBlank() }
                },
                departmentId = previous?.departmentId ?: top.wkbin.tianxuan.core.model.AgentDepartments.CUSTOM_ID,
                isEnabled = previous?.isEnabled ?: true,
                isBuiltin = previous?.isBuiltin ?: false,
                sortOrder = previous?.sortOrder ?: subagentRepository.nextSortOrder(),
            )
            subagentRepository.replace(previous?.id, profile)
        }
    }

    fun deleteSubagent(profileId: String) {
        viewModelScope.launch { subagentRepository.delete(profileId) }
    }

    fun togglePlugin(pluginId: String, enabled: Boolean) {
        viewModelScope.launch { agentPreferences.setPluginEnabled(pluginId, enabled) }
    }

    private val _apiKeyDraft = MutableStateFlow("")
    val apiKeyDraft: StateFlow<String> = _apiKeyDraft.asStateFlow()
    private val _discoveredModels = MutableStateFlow<List<String>>(emptyList())
    val discoveredModels: StateFlow<List<String>> = _discoveredModels.asStateFlow()
    private val _discoveringModels = MutableStateFlow(false)
    val discoveringModels: StateFlow<Boolean> = _discoveringModels.asStateFlow()
    private val _modelDiscoveryError = MutableStateFlow<String?>(null)
    val modelDiscoveryError: StateFlow<String?> = _modelDiscoveryError.asStateFlow()
    private val _profileSaveError = MutableStateFlow<String?>(null)
    val profileSaveError: StateFlow<String?> = _profileSaveError.asStateFlow()
    private val _testingConnection = MutableStateFlow(false)
    val testingConnection: StateFlow<Boolean> = _testingConnection.asStateFlow()
    private val _connectionResult = MutableStateFlow<String?>(null)
    val connectionResult: StateFlow<String?> = _connectionResult.asStateFlow()

    fun setDeveloperMode(enabled: Boolean) {
        viewModelScope.launch {
            appearancePreferences.setDeveloperMode(enabled)
        }
    }

    fun setQemuCompatibilityEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled) {
                val distroId = linuxRuntime.activeDistroId.value
                if (!QemuCompatibilityLayout.isReady(pathManager.tianxuanRootDir(distroId))) {
                    _qemuCompatibilityMessage.value = "QEMU x86_64 compatibility environment not detected; cannot enable. Install the qemu-x86-64-compat plugin from the plugin center first."
                    return@launch
                }
            }
            _qemuCompatibilityMessage.value = null
            runtimePreferences.setQemuCompatibilityEnabled(enabled)
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            appearancePreferences.setThemeMode(mode)
        }
    }

    fun setProvider(value: String) {
        viewModelScope.launch { providerRepository.setProvider(value) }
    }

    fun setBaseUrl(value: String) {
        viewModelScope.launch { providerRepository.setBaseUrl(value) }
    }

    fun setModel(value: String) {
        viewModelScope.launch { providerRepository.setModel(value) }
    }

    fun onApiKeyChanged(value: String) {
        _apiKeyDraft.value = value
    }

    fun discoverModels(providerId: String, baseUrl: String, apiKey: String = "") {
        val cleanUrl = ProviderEndpointPolicy.normalizeUrl(baseUrl)
        if (!ProviderEndpointPolicy.isSafeBaseUrl(cleanUrl)) return
        val provider = providerCatalogRepository.find(providerId)
        _discoveringModels.value = true
        _modelDiscoveryError.value = null
        _discoveredModels.value = emptyList()
        viewModelScope.launch {
            val discoveryKey = profileWriter.parseApiKeys(apiKey).firstOrNull() ?: providerRepository.readApiKey()
            // Nhà cung cấp cần API Key: key rỗng thì không gọi, báo lỗi thân thiện.
            if (!provider.apiKeyOptional && discoveryKey.isNullOrBlank()) {
                _modelDiscoveryError.value = "This provider requires an API key to retrieve the model list. Enter an API key before refreshing."
                _discoveringModels.value = false
                return@launch
            }
            runCatching { modelDiscovery.discover(provider, cleanUrl, discoveryKey) }
                .onSuccess { models ->
                    _discoveredModels.value = models
                    if (models.isEmpty()) _modelDiscoveryError.value = "The endpoint returned no available Agent models"
                }
                .onFailure {
                    logger.w("Model discovery failed: ${it.message}", it)
                    _modelDiscoveryError.value = "Failed to retrieve the model list. Check the Base URL, API key, and network connection, then try again."
                }
            _discoveringModels.value = false
        }
    }

    fun clearDiscoveredModels() {
        _discoveredModels.value = emptyList()
        _modelDiscoveryError.value = null
    }

    fun testConnection(
        baseUrl: String,
        model: String,
        apiKey: String,
        useResponsesApi: Boolean = false,
        providerId: String? = null,
    ) {
        val provider = providerId?.let { providerCatalogRepository.find(it) }
        viewModelScope.launch {
            _testingConnection.value = true
            _connectionResult.value = null
            runCatching {
                connectionTester.test(
                    baseUrl = baseUrl,
                    model = model,
                    apiKey = profileWriter.parseApiKeys(apiKey).firstOrNull(),
                    useResponsesApi = useResponsesApi,
                    protocol = provider?.protocol ?: top.wkbin.tianxuan.core.tools.ProviderProtocol.OPENAI,
                    providerName = provider?.name,
                )
            }
                .onSuccess { _connectionResult.value = "连接成功" }
                .onFailure {
                    logger.w("Connection test failed: ${it.message}", it)
                    _connectionResult.value = "Connection failed. Check the endpoint URL, API key, and network connection, then try again."
                }
            _testingConnection.value = false
        }
    }

    fun saveApiKey() {
        viewModelScope.launch {
            providerRepository.setApiKey(_apiKeyDraft.value)
            _apiKeyDraft.value = ""
        }
    }

    fun clearApiKey() {
        viewModelScope.launch {
            providerRepository.setApiKey("")
            _apiKeyDraft.value = ""
        }
    }

    fun saveModel(
        id: String?,
        name: String,
        provider: String,
        model: String,
        baseUrl: String,
        apiKey: String,
        requestsPerMinutePerKey: Int = 0,
        temperature: Float? = null,
        maxTokens: Int? = null,
        topP: Float? = null,
        reasoningMode: String? = null,
        reasoningEffort: String? = null,
        toolCallMode: String? = null,
        contextTokens: Int? = null,
        compactionKeepRecentTokens: Int? = null,
        compactionReserveTokens: Int? = null,
        customHeaders: String = "",
        pureChatMode: Boolean = false,
        visionEnabled: Boolean = true,
        imageGenerationEnabled: Boolean = false,
        responseApiEnabled: Boolean = false,
        promptCachingEnabled: Boolean = true,
        promptCacheTtl1h: Boolean = false,
    ): Boolean {
        val cleanUrl = ProviderEndpointPolicy.normalizeUrl(baseUrl)
        if (!ProviderEndpointPolicy.isSafeBaseUrl(cleanUrl)) {
            _profileSaveError.value = "Invalid Base URL: enter a valid http(s) endpoint URL without embedded credentials"
            return false
        }
        _profileSaveError.value = null
        viewModelScope.launch {
            profileWriter.upsertProfile(
                AiProfileWriter.UpsertRequest(
                    id = id,
                    name = name,
                    provider = provider,
                    model = model,
                    baseUrl = cleanUrl,
                    apiKey = apiKey,
                    requestsPerMinutePerKey = requestsPerMinutePerKey,
                    temperature = temperature,
                    maxTokens = maxTokens,
                    topP = topP,
                    reasoningMode = reasoningMode,
                    reasoningEffort = reasoningEffort,
                    toolCallMode = toolCallMode,
                    contextTokens = contextTokens,
                    compactionKeepRecentTokens = compactionKeepRecentTokens,
                    compactionReserveTokens = compactionReserveTokens,
                    customHeaders = customHeaders,
                    pureChatMode = pureChatMode,
                    visionEnabled = visionEnabled,
                    imageGenerationEnabled = imageGenerationEnabled,
                    responseApiEnabled = responseApiEnabled,
                    promptCachingEnabled = promptCachingEnabled,
                    promptCacheTtl1h = promptCacheTtl1h,
                ),
            )
        }
        return true
    }

    fun saveModels(
        id: String? = null,
        models: List<String>,
        name: String = "",
        provider: String,
        baseUrl: String,
        apiKey: String,
        requestsPerMinutePerKey: Int = 0,
        temperature: Float? = null,
        maxTokens: Int? = null,
        topP: Float? = null,
        reasoningMode: String? = null,
        reasoningEffort: String? = null,
        toolCallMode: String? = null,
        contextTokens: Int? = null,
        compactionKeepRecentTokens: Int? = null,
        compactionReserveTokens: Int? = null,
        customHeaders: String = "",
        pureChatMode: Boolean = false,
        visionEnabled: Boolean = true,
        imageGenerationEnabled: Boolean = false,
        responseApiEnabled: Boolean = false,
        promptCachingEnabled: Boolean = true,
        promptCacheTtl1h: Boolean = false,
        onSaved: () -> Unit = {},
    ): Boolean {
        // 与 discoverModels 同源的端点策略：不安全的 Base URL（非 http(s)、内嵌凭据、
        // 无法解析）拒绝落库，否则请求期才在 OkHttp 解析处崩溃。
        val cleanUrl = ProviderEndpointPolicy.normalizeUrl(baseUrl)
        if (!ProviderEndpointPolicy.isSafeBaseUrl(cleanUrl)) {
            _profileSaveError.value = "Invalid Base URL: enter a valid http(s) endpoint URL without embedded credentials"
            return false
        }
        _profileSaveError.value = null
        viewModelScope.launch {
            try {
                val cleanModels = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val profileName = name.trim().ifBlank {
                    if (cleanModels.size == 1) cleanModels.first() else provider.trim()
                }
                profileWriter.upsertProfile(
                    AiProfileWriter.UpsertRequest(
                        id = id,
                        name = profileName,
                        provider = provider,
                        model = cleanModels.joinToString(", "),
                        baseUrl = cleanUrl,
                        apiKey = apiKey,
                        requestsPerMinutePerKey = requestsPerMinutePerKey,
                        temperature = temperature,
                        maxTokens = maxTokens,
                        topP = topP,
                        reasoningMode = reasoningMode,
                        reasoningEffort = reasoningEffort,
                        toolCallMode = toolCallMode,
                        contextTokens = contextTokens,
                        compactionKeepRecentTokens = compactionKeepRecentTokens,
                        compactionReserveTokens = compactionReserveTokens,
                        customHeaders = customHeaders,
                        pureChatMode = pureChatMode,
                        visionEnabled = visionEnabled,
                        imageGenerationEnabled = imageGenerationEnabled,
                        responseApiEnabled = responseApiEnabled,
                        promptCachingEnabled = promptCachingEnabled,
                        promptCacheTtl1h = promptCacheTtl1h,
                    ),
                )
                onSaved()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _profileSaveError.value = "Save failed: ${e.message ?: e::class.simpleName}"
            }
        }
        return true
    }

    suspend fun readModelApiKey(secretRef: String): String {
        return providerRepository.readModelApiKeys(secretRef).joinToString("\n")
    }

    fun setActiveModel(id: String) {
        viewModelScope.launch {
            // Đổi model kích hoạt trong một giao dịch để không rơi vào trạng thái 0 model.
            aiModelDao.activate(id)
        }
    }

    fun deleteModel(id: String) {
        viewModelScope.launch {
            profileWriter.deleteProfile(id)
        }
    }

    suspend fun exportAllProfilesJson(includeApiKeys: Boolean): String =
        profileBackupCodec.exportAll(includeApiKeys)

    suspend fun exportSingleProfileJson(modelId: String, includeApiKeys: Boolean): String? =
        profileBackupCodec.exportSingle(modelId, includeApiKeys)

    fun parseProfilesFromJson(rawJson: String): Result<List<AiModelProfileExport>> =
        profileBackupCodec.parseProfiles(rawJson)

    suspend fun importProfilesFromJson(rawJson: String): Result<Int> =
        profileBackupCodec.importProfiles(rawJson)


    // ---- Gắn kết bộ nhớ host/sandbox (PRoot -b) ----
    val mountDownloadEnabled: StateFlow<Boolean> = runtimePreferences.mountDownloadEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val mountDocumentsEnabled: StateFlow<Boolean> = runtimePreferences.mountDocumentsEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val mountSharedStorageEnabled: StateFlow<Boolean> = runtimePreferences.mountSharedStorageEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val customMountBindings: StateFlow<List<top.wkbin.tianxuan.core.model.StorageMountBinding>> = storageMountBindingRepository.bindings
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun setMountDownloadEnabled(enabled: Boolean) {
        viewModelScope.launch { runtimePreferences.setMountDownloadEnabled(enabled) }
    }

    fun setMountDocumentsEnabled(enabled: Boolean) {
        viewModelScope.launch { runtimePreferences.setMountDocumentsEnabled(enabled) }
    }

    fun setMountSharedStorageEnabled(enabled: Boolean) {
        viewModelScope.launch { runtimePreferences.setMountSharedStorageEnabled(enabled) }
    }

    /**
     * Thêm điểm gắn kết tùy chỉnh; kiểm tra an toàn như lúc chạy để chặn đường dẫn vượt phạm vi.
     */
    fun addCustomMountBinding(name: String, hostPath: String, guestPath: String): Result<Unit> {
        val binding = top.wkbin.tianxuan.core.model.StorageMountBinding(
            id = java.util.UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Custom mount" },
            hostPath = hostPath.trim(),
            guestPath = if (guestPath.trim().startsWith("/")) guestPath.trim() else "/${guestPath.trim()}",
            enabled = true,
            isSystemDefault = false,
        )
        val error = top.wkbin.tianxuan.core.model.StorageMountBinding.validationError(binding)
        if (error != null) {
            return Result.failure(IllegalArgumentException(error))
        }
        viewModelScope.launch { storageMountBindingRepository.add(binding) }
        return Result.success(Unit)
    }

    fun removeCustomMountBinding(bindingId: String) {
        viewModelScope.launch { storageMountBindingRepository.remove(bindingId) }
    }

    fun toggleCustomMountBinding(bindingId: String, enabled: Boolean) {
        viewModelScope.launch { storageMountBindingRepository.setEnabled(bindingId, enabled) }
    }

    // ---- Câu nhanh và lệnh thường dùng ----
    val quickPhrases: StateFlow<List<top.wkbin.tianxuan.core.model.QuickPhrase>> = quickPhraseRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun saveQuickPhrase(
        id: String?,
        title: String,
        content: String,
        description: String = "",
        iconName: String = "Play",
        targetProjectType: String? = null,
        isEnabled: Boolean = true,
    ) {
        viewModelScope.launch {
            val existing = if (id != null) quickPhraseRepository.findById(id) else null
            val phrase = top.wkbin.tianxuan.core.model.QuickPhrase(
                id = id ?: java.util.UUID.randomUUID().toString(),
                title = title.trim(),
                content = content.trim(),
                description = description.trim(),
                iconName = iconName.ifBlank { "Play" },
                targetProjectType = targetProjectType?.ifBlank { null },
                isEnabled = isEnabled,
                sortOrder = existing?.sortOrder ?: 99,
                isBuiltin = existing?.isBuiltin ?: false,
            )
            quickPhraseRepository.upsert(phrase)
        }
    }

    fun deleteQuickPhrase(id: String) {
        viewModelScope.launch {
            quickPhraseRepository.delete(id)
        }
    }

    fun toggleQuickPhrase(id: String, enabled: Boolean) {
        viewModelScope.launch {
            quickPhraseRepository.setEnabled(id, enabled)
        }
    }

    fun resetQuickPhrasesToDefault() {
        viewModelScope.launch {
            quickPhraseRepository.resetToDefault()
        }
    }
}

sealed interface LocalMcpDiscoveryState {
    data object Idle : LocalMcpDiscoveryState
    data object Scanning : LocalMcpDiscoveryState
    data class Results(val servers: List<DetectedLocalMcpServer>) : LocalMcpDiscoveryState
    data class Error(val message: String) : LocalMcpDiscoveryState
}

data class DetectedLocalMcpServer(
    val server: top.wkbin.tianxuan.core.model.McpServerConfig,
    val toolCount: Int,
) {
    val serverUrl: String get() = server.serverUrl
}

/** 从 Linux proc socket 表提取可由 127.0.0.1 访问的监听端口。 */
private fun localLoopbackMcpCandidates(): List<DetectedLocalMcpServer> {
    val ports = linkedSetOf<Int>()
    listOf("/proc/net/tcp", "/proc/net/tcp6").forEach { path ->
        runCatching { File(path).readLines() }.getOrDefault(emptyList()).drop(1).forEach { line ->
            val fields = line.trim().split(Regex("\\s+"))
            val local = fields.getOrNull(1) ?: return@forEach
            if (fields.getOrNull(3) != "0A") return@forEach // TCP_LISTEN
            val address = local.substringBefore(':')
            val port = local.substringAfter(':', "").toIntOrNull(16) ?: return@forEach
            val loopbackOrAny = address == "0100007F" || address.all { it == '0' } || address.endsWith("00000001")
            if (loopbackOrAny && port in 1..65535) ports += port
        }
    }
    // Một số bản Android hạn chế /proc; giữ vài cổng dev phổ biến làm phương án dự phòng.
    if (ports.isEmpty()) ports += listOf(3000, 3001, 4000, 5000, 5173, 8000, 8080, 8787, 9000)

    return ports.take(32).flatMap { port ->
        listOf("mcp", "sse").map { path ->
            val url = "http://127.0.0.1:$port/$path"
            DetectedLocalMcpServer(
                server = top.wkbin.tianxuan.core.model.McpServerConfig(
                    id = "local_probe_${port}_$path",
                    name = "Local MCP ($port)",
                    description = "MCP server automatically discovered at 127.0.0.1:$port",
                    transportType = top.wkbin.tianxuan.core.model.McpTransportType.SSE,
                    serverUrl = url,
                    isEnabled = true,
                    isBuiltin = false,
                ),
                toolCount = 0,
            )
        }
    }
}

/** 浏览器 MCP 安全门禁状态（默认全部关闭，最小权限）。 */
data class BrowserGateState(
    val allowRemoteConnect: Boolean = false,
    val allowEvalJs: Boolean = false,
    val allowHooks: Boolean = false,
    val allowCdp: Boolean = false,
    val allowVConsole: Boolean = false,
)

/** MCP 被控端配置快照（运行状态另由 AgentMcpAccess 提供）。 */
data class AgentServerState(
    val enabled: Boolean = false,
    val port: Int = AgentServerPreferences.DEFAULT_PORT,
    val allowRemote: Boolean = false,
    val allowWriteTools: Boolean = false,
    val token: String = "",
)
