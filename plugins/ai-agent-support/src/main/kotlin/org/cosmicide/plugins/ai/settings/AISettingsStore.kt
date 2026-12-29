package org.cosmicide.plugins.ai.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.cosmicide.plugin.api.PluginSettings
import org.cosmicide.plugin.api.PluginStorage
import org.cosmicide.plugins.ai.model.AcpAgentPreset
import org.cosmicide.plugins.ai.model.AcpAgentProfile
import org.cosmicide.plugins.ai.model.AgentRunMode
import org.cosmicide.plugins.ai.model.ApprovalPolicy
import org.cosmicide.plugins.ai.model.ByokProfile
import org.cosmicide.plugins.ai.model.ChatSession
import org.cosmicide.plugins.ai.model.LlmProviderType
import java.io.File

class AISettingsStore(
    private val settings: PluginSettings?,
    private val storage: PluginStorage?
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val _byokProfiles = MutableStateFlow<List<ByokProfile>>(emptyList())
    val byokProfiles: StateFlow<List<ByokProfile>> = _byokProfiles.asStateFlow()

    private val _acpProfiles = MutableStateFlow<List<AcpAgentProfile>>(emptyList())
    val acpProfiles: StateFlow<List<AcpAgentProfile>> = _acpProfiles.asStateFlow()

    private val _activeMode = MutableStateFlow(AgentRunMode.BYOK)
    val activeMode: StateFlow<AgentRunMode> = _activeMode.asStateFlow()

    private val _activeByokId = MutableStateFlow("default-openai")
    val activeByokId: StateFlow<String> = _activeByokId.asStateFlow()

    private val _activeAcpId = MutableStateFlow("default-antigravity-acp")
    val activeAcpId: StateFlow<String> = _activeAcpId.asStateFlow()

    private val _approvalPolicy = MutableStateFlow(ApprovalPolicy.ASK_FOR_WRITES_AND_COMMANDS)
    val approvalPolicy: StateFlow<ApprovalPolicy> = _approvalPolicy.asStateFlow()

    init {
        load()
    }

    private fun load() {
        val rawByok = settings?.getString(KEY_BYOK_PROFILES, "").orEmpty()
        val loadedByok = if (rawByok.isNotBlank()) {
            runCatching { json.decodeFromString(ListSerializer(ByokProfile.serializer()), rawByok) }
                .getOrDefault(defaultByokProfiles())
        } else {
            defaultByokProfiles()
        }
        _byokProfiles.value = loadedByok.ifEmpty { defaultByokProfiles() }

        val rawAcp = settings?.getString(KEY_ACP_PROFILES, "").orEmpty()
        val loadedAcp = if (rawAcp.isNotBlank()) {
            runCatching { json.decodeFromString(ListSerializer(AcpAgentProfile.serializer()), rawAcp) }
                .getOrDefault(defaultAcpProfiles())
        } else {
            defaultAcpProfiles()
        }
        _acpProfiles.value = loadedAcp.ifEmpty { defaultAcpProfiles() }

        val modeStr = settings?.getString(KEY_ACTIVE_MODE, AgentRunMode.BYOK.name).orEmpty()
        _activeMode.value = runCatching { AgentRunMode.valueOf(modeStr) }.getOrDefault(AgentRunMode.BYOK)

        _activeByokId.value = settings?.getString(KEY_ACTIVE_BYOK_ID, _byokProfiles.value.first().id)
            ?.ifBlank { _byokProfiles.value.first().id }
            ?: _byokProfiles.value.first().id

        _activeAcpId.value = settings?.getString(KEY_ACTIVE_ACP_ID, _acpProfiles.value.first().id)
            ?.ifBlank { _acpProfiles.value.first().id }
            ?: _acpProfiles.value.first().id

        val policyStr = settings?.getString(KEY_APPROVAL_POLICY, ApprovalPolicy.ASK_FOR_WRITES_AND_COMMANDS.name).orEmpty()
        _approvalPolicy.value = runCatching { ApprovalPolicy.valueOf(policyStr) }
            .getOrDefault(ApprovalPolicy.ASK_FOR_WRITES_AND_COMMANDS)
    }

    fun saveByokProfile(profile: ByokProfile) {
        val list = _byokProfiles.value.toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list += profile
        _byokProfiles.value = list
        settings?.putString(KEY_BYOK_PROFILES, json.encodeToString(ListSerializer(ByokProfile.serializer()), list))
    }

    fun deleteByokProfile(id: String) {
        val list = _byokProfiles.value.filterNot { it.id == id }
        _byokProfiles.value = list
        settings?.putString(KEY_BYOK_PROFILES, json.encodeToString(ListSerializer(ByokProfile.serializer()), list))
        if (_activeByokId.value == id && list.isNotEmpty()) {
            setActiveByokId(list.first().id)
        }
    }

    fun saveAcpProfile(profile: AcpAgentProfile) {
        val list = _acpProfiles.value.toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list += profile
        _acpProfiles.value = list
        settings?.putString(KEY_ACP_PROFILES, json.encodeToString(ListSerializer(AcpAgentProfile.serializer()), list))
    }

    fun deleteAcpProfile(id: String) {
        val list = _acpProfiles.value.filterNot { it.id == id }
        _acpProfiles.value = list
        settings?.putString(KEY_ACP_PROFILES, json.encodeToString(ListSerializer(AcpAgentProfile.serializer()), list))
        if (_activeAcpId.value == id && list.isNotEmpty()) {
            setActiveAcpId(list.first().id)
        }
    }

    fun setActiveMode(mode: AgentRunMode) {
        _activeMode.value = mode
        settings?.putString(KEY_ACTIVE_MODE, mode.name)
    }

    fun setActiveByokId(id: String) {
        _activeByokId.value = id
        settings?.putString(KEY_ACTIVE_BYOK_ID, id)
    }

    fun setActiveAcpId(id: String) {
        _activeAcpId.value = id
        settings?.putString(KEY_ACTIVE_ACP_ID, id)
    }

    fun setApprovalPolicy(policy: ApprovalPolicy) {
        _approvalPolicy.value = policy
        settings?.putString(KEY_APPROVAL_POLICY, policy.name)
    }

    fun activeByokProfile(): ByokProfile? =
        _byokProfiles.value.firstOrNull { it.id == _activeByokId.value } ?: _byokProfiles.value.firstOrNull()

    fun activeAcpProfile(): AcpAgentProfile? =
        _acpProfiles.value.firstOrNull { it.id == _activeAcpId.value } ?: _acpProfiles.value.firstOrNull()

    fun loadSessions(projectRoot: File?): List<ChatSession> {
        val file = sessionsFile(projectRoot) ?: return emptyList()
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(ChatSession.serializer()), file.readText())
        }.getOrDefault(emptyList())
    }

    fun saveSessions(projectRoot: File?, sessions: List<ChatSession>) {
        val file = sessionsFile(projectRoot) ?: return
        try {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(ListSerializer(ChatSession.serializer()), sessions.takeLast(20)))
        } catch (_: Throwable) {
        }
    }

    private fun sessionsFile(projectRoot: File?): File? {
        val safeKey = (projectRoot?.absolutePath ?: "global")
            .hashCode()
            .toUInt()
            .toString(16)
        return storage?.resolveData("sessions/$safeKey.json")
    }

    private fun defaultByokProfiles(): List<ByokProfile> = listOf(
        ByokProfile(
            id = "default-openai",
            name = "OpenAI",
            providerType = LlmProviderType.OPENAI,
            baseUrl = LlmProviderType.OPENAI.defaultBaseUrl,
            model = LlmProviderType.OPENAI.defaultModel
        ),
        ByokProfile(
            id = "default-anthropic",
            name = "Anthropic Claude",
            providerType = LlmProviderType.ANTHROPIC,
            baseUrl = LlmProviderType.ANTHROPIC.defaultBaseUrl,
            model = LlmProviderType.ANTHROPIC.defaultModel
        ),
        ByokProfile(
            id = "default-gemini",
            name = "Google Gemini",
            providerType = LlmProviderType.GEMINI,
            baseUrl = LlmProviderType.GEMINI.defaultBaseUrl,
            model = LlmProviderType.GEMINI.defaultModel
        )
    )

    private fun defaultAcpProfiles(): List<AcpAgentProfile> = listOf(
        AcpAgentProfile(
            id = "default-antigravity-acp",
            name = AcpAgentPreset.ANTIGRAVITY.displayName,
            preset = AcpAgentPreset.ANTIGRAVITY,
            command = AcpAgentPreset.ANTIGRAVITY.defaultCommand,
            args = AcpAgentPreset.ANTIGRAVITY.defaultArgs
        ),
        AcpAgentProfile(
            id = "default-claude-acp",
            name = AcpAgentPreset.CLAUDE_CODE.displayName,
            preset = AcpAgentPreset.CLAUDE_CODE,
            command = AcpAgentPreset.CLAUDE_CODE.defaultCommand,
            args = AcpAgentPreset.CLAUDE_CODE.defaultArgs,
            apiKeyEnvName = "ANTHROPIC_API_KEY"
        ),
        AcpAgentProfile(
            id = "default-gemini-acp",
            name = AcpAgentPreset.GEMINI_CLI.displayName,
            preset = AcpAgentPreset.GEMINI_CLI,
            command = AcpAgentPreset.GEMINI_CLI.defaultCommand,
            args = AcpAgentPreset.GEMINI_CLI.defaultArgs,
            apiKeyEnvName = "GEMINI_API_KEY"
        ),
        AcpAgentProfile(
            id = "default-codex-acp",
            name = AcpAgentPreset.CODEX.displayName,
            preset = AcpAgentPreset.CODEX,
            command = AcpAgentPreset.CODEX.defaultCommand,
            args = AcpAgentPreset.CODEX.defaultArgs,
            apiKeyEnvName = "OPENAI_API_KEY"
        ),
        AcpAgentProfile(
            id = "default-opencode-acp",
            name = AcpAgentPreset.OPENCODE.displayName,
            preset = AcpAgentPreset.OPENCODE,
            command = AcpAgentPreset.OPENCODE.defaultCommand,
            args = AcpAgentPreset.OPENCODE.defaultArgs
        )
    )

    private companion object {
        const val KEY_BYOK_PROFILES = "byok_profiles"
        const val KEY_ACP_PROFILES = "acp_profiles"
        const val KEY_ACTIVE_MODE = "active_mode"
        const val KEY_ACTIVE_BYOK_ID = "active_byok_id"
        const val KEY_ACTIVE_ACP_ID = "active_acp_id"
        const val KEY_APPROVAL_POLICY = "approval_policy"
    }
}
