package com.yahea.bot.data

import kotlinx.serialization.Serializable

enum class ThinkingSupportType {
    NONE,
    LEVEL,
    BUDGET
}

enum class ThinkingLevelOption(
    val apiValue: String,
    val labelAr: String,
    val descAr: String
) {
    MINIMAL("MINIMAL", "أدنى (Minimal)", "أسرع استجابة بأقل استهلاك للتفكير"),
    LOW("LOW", "منخفض (Low)", "تفكير سريع وموفر للحصة"),
    MEDIUM("MEDIUM", "متوسط (Medium)", "توازن ممتاز بين السرعة والعمق"),
    HIGH("HIGH", "مرتفع (High)", "استنتاج عميق للمهام المعقدة"),
    XHIGH("XHIGH", "فائق (XHigh)", "أقصى عمق تفكير للتحليل المعقد");

    companion object {
        fun fromApi(value: String?): ThinkingLevelOption {
            return entries.firstOrNull { it.apiValue.equals(value, ignoreCase = true) } ?: MEDIUM
        }
    }
}

data class ModelThinkingSpec(
    val type: ThinkingSupportType,
    val supportedLevels: List<ThinkingLevelOption> = emptyList(),
    val defaultLevel: ThinkingLevelOption = ThinkingLevelOption.MEDIUM,
    val minBudget: Int = 0,
    val maxBudget: Int = 24576,
    val supportsOffBudget: Boolean = true,
    val defaultBudget: Int = -1
)

object ModelCapabilityResolver {

    fun resolveThinkingSpec(model: GeminiModelEntity?): ModelThinkingSpec {
        if (model == null) {
            return ModelThinkingSpec(
                type = ThinkingSupportType.LEVEL,
                supportedLevels = listOf(
                    ThinkingLevelOption.LOW,
                    ThinkingLevelOption.MEDIUM,
                    ThinkingLevelOption.HIGH
                ),
                defaultLevel = ThinkingLevelOption.MEDIUM
            )
        }
        return resolveThinkingSpec(model.modelId, model.supportsThinking)
    }

    fun resolveThinkingSpec(modelId: String, supportsThinkingFromApi: Boolean?): ModelThinkingSpec {
        val id = modelId.lowercase().removePrefix("models/")

        if (id.contains("transcribe") ||
            id.contains("-tts") ||
            id.contains("embedding") ||
            id.contains("imagen") ||
            id.contains("veo") ||
            id.contains("lyria") ||
            id.contains("decision") ||
            id.contains("aqa")
        ) {
            return ModelThinkingSpec(type = ThinkingSupportType.NONE)
        }

        if (supportsThinkingFromApi == false) {
            return ModelThinkingSpec(type = ThinkingSupportType.NONE)
        }

        if (id.contains("gemini-2.5")) {
            return when {
                id.contains("pro") -> ModelThinkingSpec(
                    type = ThinkingSupportType.BUDGET,
                    minBudget = 128,
                    maxBudget = 32768,
                    supportsOffBudget = false,
                    defaultBudget = -1
                )
                id.contains("flash-lite") -> ModelThinkingSpec(
                    type = ThinkingSupportType.BUDGET,
                    minBudget = 512,
                    maxBudget = 24576,
                    supportsOffBudget = true,
                    defaultBudget = 0
                )
                else -> ModelThinkingSpec(
                    type = ThinkingSupportType.BUDGET,
                    minBudget = 0,
                    maxBudget = 24576,
                    supportsOffBudget = true,
                    defaultBudget = -1
                )
            }
        }

        if (id.contains("gemini-4")) {
            return when {
                id.contains("neon") || id.contains("hydrogen") -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH,
                        ThinkingLevelOption.XHIGH
                    ),
                    defaultLevel = ThinkingLevelOption.HIGH
                )
                id.contains("carbon") || id.contains("argon") -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH
                    ),
                    defaultLevel = ThinkingLevelOption.MEDIUM
                )
                else -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH,
                        ThinkingLevelOption.XHIGH
                    ),
                    defaultLevel = ThinkingLevelOption.HIGH
                )
            }
        }

        if (id.contains("gemini-3")) {
            return when {
                id.contains("3.8-flash") -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH
                    ),
                    defaultLevel = ThinkingLevelOption.MEDIUM
                )
                id.contains("3.1-pro") -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH
                    ),
                    defaultLevel = ThinkingLevelOption.HIGH
                )
                id.contains("3-pro") -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.HIGH
                    ),
                    defaultLevel = ThinkingLevelOption.HIGH
                )
                id.contains("flash") || id.contains("robotics") -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.MINIMAL,
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH
                    ),
                    defaultLevel = if (id.contains("lite")) ThinkingLevelOption.MINIMAL else ThinkingLevelOption.MEDIUM
                )
                else -> ModelThinkingSpec(
                    type = ThinkingSupportType.LEVEL,
                    supportedLevels = listOf(
                        ThinkingLevelOption.LOW,
                        ThinkingLevelOption.MEDIUM,
                        ThinkingLevelOption.HIGH
                    ),
                    defaultLevel = ThinkingLevelOption.MEDIUM
                )
            }
        }

        if (supportsThinkingFromApi == true || id.contains("thinking")) {
            return ModelThinkingSpec(
                type = ThinkingSupportType.LEVEL,
                supportedLevels = listOf(
                    ThinkingLevelOption.LOW,
                    ThinkingLevelOption.MEDIUM,
                    ThinkingLevelOption.HIGH
                ),
                defaultLevel = ThinkingLevelOption.MEDIUM
            )
        }

        return ModelThinkingSpec(type = ThinkingSupportType.NONE)
    }

    fun supportsSamplingParams(modelId: String): Boolean {
        val id = modelId.lowercase()
        return !id.contains("gemini-4")
    }
}

enum class KeyStatus {
    ACTIVE,
    COOLDOWN_RPM,
    EXHAUSTED_RPD,
    INVALID
}

@Serializable
data class AttachmentItem(
    val id: String,
    val localPath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isImage: Boolean,
    val geminiFileUri: String? = null
)

@Serializable
data class GroundingSource(
    val title: String,
    val uri: String
)

@Serializable
data class ToolExecutionLog(
    val toolName: String,
    val summary: String,
    val success: Boolean = true
)

@Serializable
data class TaskStepItem(
    val index: Int,
    val title: String,
    val status: String = "pending",
    val notes: String = ""
)

data class PendingAttachment(
    val id: String,
    val localPath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isImage: Boolean,
    val isPreparing: Boolean = false
)
