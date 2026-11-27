package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.protocol.SessionConfigOption
import kotlinx.serialization.Serializable

/**
 * Reasoning / thinking effort levels supported by Antigravity CLI (`--effort`),
 * ACP `thought_level` config options, and OpenAI-compatible `reasoning_effort` bridges.
 */
enum class ReasoningEffortLevel(
    val cliValue: String,
    val shortBadge: String,
    val title: String,
    val description: String,
) {
    DEFAULT(
        cliValue = "",
        shortBadge = "默认",
        title = "跟随默认",
        description = "使用当前模型默认推理预算，不额外强制覆盖",
    ),
    LOW(
        cliValue = "low",
        shortBadge = "Low",
        title = "Low (极速轻量)",
        description = "最小思考开销，响应最快，适合简单问答与轻量修改",
    ),
    MEDIUM(
        cliValue = "medium",
        shortBadge = "Medium",
        title = "Medium (均衡标准)",
        description = "平衡推理深度与响应速度，适合日常编码与调试",
    ),
    HIGH(
        cliValue = "high",
        shortBadge = "High",
        title = "High (深度推理)",
        description = "充分展开多步推理，适合复杂排障与多文件重构",
    ),
    XHIGH(
        cliValue = "xhigh",
        shortBadge = "Extra",
        title = "Extra / xhigh (超高预算)",
        description = "高强度深度思考档位（对应 CLI xhigh / Extra）",
    ),
    MAX(
        cliValue = "max",
        shortBadge = "Max",
        title = "Max (极限推演)",
        description = "最高思考令牌预算，适合系统架构设计与疑难算法攻坚",
    ),
    ;

    fun toOpenAiReasoningEffort(): String? = when (this) {
        DEFAULT -> null
        LOW -> "low"
        MEDIUM -> "medium"
        HIGH, XHIGH, MAX -> "high"
    }

    companion object {
        fun fromCliValue(raw: String?): ReasoningEffortLevel {
            val clean = raw?.trim()?.lowercase().orEmpty()
            if (clean.isEmpty() || clean == "default" || clean == "auto") return DEFAULT
            if (clean == "extra") return XHIGH
            return entries.firstOrNull { it.cliValue == clean } ?: DEFAULT
        }
    }
}

@Serializable
enum class ThirdPartyProtocol {
    OPENAI_COMPATIBLE,
    GEMINI_COMPATIBLE,
}

@Serializable
data class ThirdPartyApiConfig(
    val presetId: String = "DEEPSEEK",
    val protocol: ThirdPartyProtocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
    val baseUrl: String = "https://api.deepseek.com/v1",
    val modelId: String = "deepseek-chat",
    val displayLabel: String = "DeepSeek (deepseek-chat)",
    val maxTokens: Int = 128_000,
    val supportsImages: Boolean = true,
    val supportsThinking: Boolean = true,
    val nativeToolCalling: Boolean = true,
) {
    val effectiveLabel: String
        get() = displayLabel.trim().ifBlank { modelId.trim().ifBlank { "Custom API Model" } }
}

data class ThirdPartyProviderPreset(
    val id: String,
    val name: String,
    val protocol: ThirdPartyProtocol,
    val defaultBaseUrl: String,
    val defaultModelId: String,
    val suggestedModels: List<String>,
    val supportsImagesByDefault: Boolean = true,
    val supportsThinkingByDefault: Boolean = true,
)

data class ModelChoiceItem(
    val value: String,
    val label: String,
    val subtitle: String,
    val sourceTag: String,
)

object ModelAndEffortCatalog {
    const val BRIDGE_PLACEHOLDER_GEMINI_MODEL = "gemini-2.5-pro"

    val THIRD_PARTY_PRESETS: List<ThirdPartyProviderPreset> = listOf(
        ThirdPartyProviderPreset(
            id = "DEEPSEEK",
            name = "DeepSeek",
            protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.deepseek.com/v1",
            defaultModelId = "deepseek-chat",
            suggestedModels = listOf("deepseek-chat", "deepseek-reasoner"),
            supportsImagesByDefault = false,
            supportsThinkingByDefault = true,
        ),
        ThirdPartyProviderPreset(
            id = "SILICONFLOW",
            name = "硅基流动",
            protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.siliconflow.cn/v1",
            defaultModelId = "deepseek-ai/DeepSeek-V3",
            suggestedModels = listOf(
                "deepseek-ai/DeepSeek-V3",
                "deepseek-ai/DeepSeek-R1",
                "Qwen/Qwen2.5-Coder-32B-Instruct",
            ),
            supportsImagesByDefault = true,
            supportsThinkingByDefault = true,
        ),
        ThirdPartyProviderPreset(
            id = "OPENROUTER",
            name = "OpenRouter",
            protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://openrouter.ai/api/v1",
            defaultModelId = "anthropic/claude-3.7-sonnet",
            suggestedModels = listOf(
                "anthropic/claude-3.7-sonnet",
                "openai/gpt-4.1",
                "google/gemini-2.5-pro",
                "deepseek/deepseek-r1",
            ),
            supportsImagesByDefault = true,
            supportsThinkingByDefault = true,
        ),
        ThirdPartyProviderPreset(
            id = "ALIYUN_BAILIAN",
            name = "阿里百炼",
            protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModelId = "qwen-plus",
            suggestedModels = listOf("qwen-plus", "qwen-max", "qwen3-235b-a22b", "qwq-plus"),
            supportsImagesByDefault = true,
            supportsThinkingByDefault = true,
        ),
        ThirdPartyProviderPreset(
            id = "MOONSHOT_KIMI",
            name = "Kimi (Moonshot)",
            protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.moonshot.cn/v1",
            defaultModelId = "kimi-k2-0711-preview",
            suggestedModels = listOf("kimi-k2-0711-preview", "moonshot-v1-128k"),
            supportsImagesByDefault = true,
            supportsThinkingByDefault = true,
        ),
        ThirdPartyProviderPreset(
            id = "CUSTOM_OPENAI",
            name = "自定义 OpenAI 兼容",
            protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
            defaultBaseUrl = "https://api.openai.com/v1",
            defaultModelId = "gpt-4o",
            suggestedModels = listOf("gpt-4o", "o3-mini", "gpt-4.1"),
            supportsImagesByDefault = true,
            supportsThinkingByDefault = true,
        ),
        ThirdPartyProviderPreset(
            id = "CUSTOM_GEMINI",
            name = "自定义 Gemini 中转",
            protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE,
            defaultBaseUrl = "https://generativelanguage.googleapis.com",
            defaultModelId = "gemini-2.5-pro",
            suggestedModels = listOf("gemini-2.5-pro", "gemini-2.5-flash"),
            supportsImagesByDefault = true,
            supportsThinkingByDefault = true,
        ),
    )

    val OFFICIAL_MODEL_PRESETS: List<ModelChoiceItem> = listOf(
        ModelChoiceItem(
            value = "",
            label = "跟随默认 (账号 / CLI 默认)",
            subtitle = "不强制锁定模型，交由当前账号与 CLI 自动选择",
            sourceTag = "默认",
        ),
        ModelChoiceItem(
            value = "Orchestrator",
            label = "Orchestrator",
            subtitle = "Antigravity 多子智能体协同编排模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 4 Neon",
            label = "Gemini 4 Neon",
            subtitle = "新一代前沿主力编码与多步推理模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 4 Carbon",
            label = "Gemini 4 Carbon",
            subtitle = "高吞吐均衡软件工程模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 4 Hydrogen",
            label = "Gemini 4 Hydrogen",
            subtitle = "低延迟高速轻量模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 3.8 Flash",
            label = "Gemini 3.8 Flash",
            subtitle = "高频工具调用与快速问答模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 3.1 Pro",
            label = "Gemini 3.1 Pro",
            subtitle = "长上下文分析与复杂推理模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Claude Opus 5.5",
            label = "Claude Opus 5.5",
            subtitle = "深度架构设计与复杂代码审阅 (Google OAuth)",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Claude Sonnet 5.5",
            label = "Claude Sonnet 5.5",
            subtitle = "敏捷编码与日常重构主力 (Google OAuth)",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "gemini-2.5-pro",
            label = "gemini-2.5-pro",
            subtitle = "Gemini API Key 模式常用旗舰推理模型",
            sourceTag = "Gemini API",
        ),
        ModelChoiceItem(
            value = "gemini-2.5-flash",
            label = "gemini-2.5-flash",
            subtitle = "Gemini API Key 模式常用高速模型",
            sourceTag = "Gemini API",
        ),
    )

    fun buildMergedModelChoices(
        authMode: AgyAuthManager.AuthMode,
        thirdPartyConfig: ThirdPartyApiConfig?,
        acpModelOption: SessionConfigOption?,
        cliDiscoveredModels: List<String>,
    ): List<ModelChoiceItem> {
        val seen = LinkedHashMap<String, ModelChoiceItem>()

        if (authMode == AgyAuthManager.AuthMode.THIRD_PARTY_API && thirdPartyConfig != null) {
            val activeModel = thirdPartyConfig.modelId.trim()
            if (activeModel.isNotEmpty()) {
                seen[activeModel] = ModelChoiceItem(
                    value = activeModel,
                    label = "${thirdPartyConfig.effectiveLabel} ($activeModel)",
                    subtitle = "当前生效的第三方 API 模型 (${thirdPartyConfig.baseUrl})",
                    sourceTag = "第三方当前",
                )
            }
            val preset = THIRD_PARTY_PRESETS.firstOrNull { it.id == thirdPartyConfig.presetId }
            preset?.suggestedModels?.forEach { candidate ->
                if (candidate !in seen) {
                    seen[candidate] = ModelChoiceItem(
                        value = candidate,
                        label = candidate,
                        subtitle = "${preset.name} 常用模型 ID（选择后将直接切换第三方模型）",
                        sourceTag = preset.name,
                    )
                }
            }
        }

        acpModelOption?.options?.forEach { item ->
            if (item.value.isNotBlank() && item.value !in seen) {
                val grpPrefix = item.groupName?.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
                seen[item.value] = ModelChoiceItem(
                    value = item.value,
                    label = item.name.ifBlank { item.value },
                    subtitle = grpPrefix + (item.description?.takeIf { it.isNotBlank() } ?: "当前 ACP 会话实时上报可用模型"),
                    sourceTag = "ACP 实时",
                )
            }
        }

        cliDiscoveredModels.forEach { rawModel ->
            val clean = rawModel.trim()
            if (clean.isNotEmpty() && clean !in seen) {
                seen[clean] = ModelChoiceItem(
                    value = clean,
                    label = clean,
                    subtitle = "由本机 agy models 命令探测返回",
                    sourceTag = "CLI 探测",
                )
            }
        }

        if (authMode != AgyAuthManager.AuthMode.THIRD_PARTY_API) {
            OFFICIAL_MODEL_PRESETS.forEach { preset ->
                if (preset.value !in seen) {
                    seen[preset.value] = preset
                }
            }
        }

        return seen.values.toList()
    }

    fun formatActiveModelBadge(
        authMode: AgyAuthManager.AuthMode,
        selectedModelId: String?,
        thirdPartyConfig: ThirdPartyApiConfig?,
        acpModelOption: SessionConfigOption?,
    ): String {
        if (authMode == AgyAuthManager.AuthMode.THIRD_PARTY_API && thirdPartyConfig != null) {
            return thirdPartyConfig.modelId.ifBlank { thirdPartyConfig.effectiveLabel }.take(24)
        }
        val acpCur = acpModelOption?.currentValue?.takeIf { it.isNotBlank() }
        if (acpCur != null) {
            val matchedName = acpModelOption.options.firstOrNull { it.value == acpCur }?.name
            return (matchedName ?: acpCur).take(24)
        }
        val cleanSelected = selectedModelId?.trim().orEmpty()
        return if (cleanSelected.isEmpty()) "默认" else cleanSelected.take(24)
    }
}
