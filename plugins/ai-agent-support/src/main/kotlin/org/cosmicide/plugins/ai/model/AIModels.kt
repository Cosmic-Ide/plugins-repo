package org.cosmicide.plugins.ai.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class LlmProviderType(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String
) {
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4o"),
    ANTHROPIC("Anthropic", "https://api.anthropic.com", "claude-sonnet-4-20250514"),
    GEMINI("Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4"),
    OLLAMA("Ollama (Local)", "http://127.0.0.1:11434/v1", "qwen2.5-coder"),
    CUSTOM_OPENAI("Custom OpenAI-Compatible", "", "")
}

@Serializable
data class ByokProfile(
    val id: String,
    val name: String,
    val providerType: LlmProviderType,
    val baseUrl: String,
    val apiKey: String = "",
    val model: String,
    val maxTokens: Int = 4096,
    val temperature: Double = 0.2
)

@Serializable
enum class AcpAgentPreset(
    val displayName: String,
    val defaultCommand: String,
    val defaultArgs: List<String>,
    val installHint: String,
    val authCommand: String
) {
    ANTIGRAVITY(
        "Antigravity",
        "agy",
        listOf("acp"),
        "export PATH=\"\$HOME/.local/bin:\$PATH\" && curl -fsSL https://antigravity.google/cli/install.sh | bash && echo '' && echo 'Starting Antigravity login...' && agy",
        "agy"
    ),
    CLAUDE_CODE(
        "Claude Code",
        "claude-agent-acp",
        emptyList(),
        "pacman -Syu --needed --noconfirm bun && bun add -g @anthropic-ai/claude-code @zed-industries/claude-agent-acp && echo '' && echo 'Starting Claude Code login...' && claude auth login",
        "claude auth login"
    ),
    GEMINI_CLI(
        "Gemini CLI",
        "gemini",
        listOf("--acp"),
        "pacman -Syu --needed --noconfirm gemini-cli && echo '' && echo 'Starting Gemini CLI login...' && gemini",
        "gemini"
    ),
    CODEX(
        "Codex CLI",
        "codex-acp",
        emptyList(),
        "pacman -Syu --needed --noconfirm bun && bun add -g @openai/codex @zed-industries/codex-acp && echo '' && echo 'Starting Codex login...' && codex login",
        "codex login"
    ),
    OPENCODE(
        "OpenCode",
        "opencode",
        listOf("acp"),
        "pacman -Syu --needed --noconfirm opencode && echo '' && echo 'Starting OpenCode authentication...' && opencode auth login",
        "opencode auth login"
    ),
    CUSTOM("Custom ACP Agent", "", emptyList(), "", "")
}

@Serializable
data class AcpAgentProfile(
    val id: String,
    val name: String,
    val preset: AcpAgentPreset,
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val apiKeyEnvName: String = "",
    val apiKeyEnvValue: String = ""
)

enum class AgentRunMode {
    BYOK,
    ACP
}

@Serializable
enum class ApprovalPolicy {
    ASK_FOR_WRITES_AND_COMMANDS,
    AUTO_APPROVE_READS_ONLY,
    AUTO_APPROVE_ALL
}

@Serializable
data class ToolCallRecord(
    val id: String,
    val name: String,
    val argumentsJson: String = "{}",
    val output: String = "",
    val isError: Boolean = false,
    val completed: Boolean = false
)

@Serializable
enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM
}

@Serializable
data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val text: String,
    val thinking: String = "",
    val toolCalls: List<ToolCallRecord> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class ChatSession(
    val id: String,
    val title: String,
    val messages: List<ChatMessage> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class PendingAgentPermission(
    val id: String,
    val title: String,
    val detail: String,
    val options: List<PermissionOptionChoice>,
    val onRespond: (String?) -> Unit
)

data class PermissionOptionChoice(
    val optionId: String,
    val label: String,
    val isDestructive: Boolean = false
)

data class LlmToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JsonObject
)
