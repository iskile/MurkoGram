package tw.nekomimi.nekogram.summary

/**
 * How long a model thinks before it answers. Every provider names it in its own way, and not every model has every level:
 * the nearest one is asked for, and [next] is for a model that refuses it anyway.
 * Has no Android or app dependencies, so it is unit-tested on the JVM (AiEffortTest).
 */
enum class AiEffort(@JvmField val id: Int, internal val word: String) {

    /** Nothing is asked for: the provider decides. */
    DEFAULT(0, ""),
    MINIMAL(1, "minimal"),
    LOW(2, "low"),
    MEDIUM(3, "medium"),
    HIGH(4, "high");

    /** What to ask for when the model has refused this: [DEFAULT] is refused by none. */
    internal fun next(): AiEffort = if (this == MINIMAL) LOW else DEFAULT

    companion object {

        @JvmStatic
        fun byId(id: Int): AiEffort = entries.firstOrNull { it.id == id } ?: DEFAULT

        private val aboutEffort = Regex("reasoning|effort|think", RegexOption.IGNORE_CASE)

        /** Whether a request can have been refused because of the effort: the providers name the field in the text. */
        internal fun isRefused(code: Int, message: String?): Boolean = code in setOf(400, 404, 422) && message != null && aboutEffort.containsMatchIn(message)

        private val claude = Regex("claude-(?:[a-z]+-)?(\\d+)(?:-(\\d{1,2})(?!\\d))?")

        /** "output_config.effort" of Anthropic, null if the model does not take it. There is nothing below "low". */
        internal fun ofAnthropic(effort: AiEffort, model: String): String? {
            val version = getClaude(model)
            // since 4.6, and Opus since 4.5
            val takesIt = version >= 406 || version == 405 && "opus" in model
            return if (!takesIt || effort == DEFAULT) null else if (effort == MINIMAL) LOW.word else effort.word
        }

        /** 406 for "claude-opus-4-6", 0 for another model. */
        private fun getClaude(model: String): Int {
            val match = claude.find(model) ?: return 0
            return match.groupValues[1].toInt() * 100 + (match.groupValues[2].toIntOrNull() ?: 0)
        }

        /** These models of Anthropic answer without thinking until they are told to think; the ones after them always do, and the ones before know it only in another form. */
        internal fun hasToAskForThoughts(effort: AiEffort, model: String): Boolean = effort >= MEDIUM && getClaude(model) in 406..499

        private val gpt = Regex("(?:^|/)gpt-(\\d+)(?:\\.(\\d+))?")
        private val oldGpt = Regex("(?:^|/)(?:gpt-[34]|chatgpt-4)")

        /**
         * "reasoning_effort" of OpenAI and the servers that speak its language, null if the model has none.
         * [isLocal]: a server at home, where the models think or do not think at all.
         */
        internal fun ofOpenAi(effort: AiEffort, model: String, isLocal: Boolean): String? {
            if (effort == DEFAULT || !isLocal && oldGpt.containsMatchIn(model)) {
                return null
            }
            if (effort != MINIMAL) {
                return effort.word
            }
            if (isLocal) {
                return "none"
            }
            val version = gpt.find(model) ?: return effort.word
            // only the first ones had it
            return if (version.groupValues[1] == "5" && version.groupValues[2].isEmpty()) effort.word else LOW.word
        }

        private val gemini = Regex("gemini-(\\d+)(?:\\.(\\d+))?")

        /** A level of "thinkingLevel" of Gemini, or a number of tokens for "thinkingBudget" of the models before it; null if the model has neither. */
        internal fun ofGemini(effort: AiEffort, model: String): Any? {
            if (effort == DEFAULT) {
                return null
            }
            val match = gemini.find(model) ?: return effort.word.uppercase()
            val version = match.groupValues[1].toInt() * 10 + (match.groupValues[2].toIntOrNull() ?: 0)
            val isPro = "pro" in model
            return when {
                version < 25 -> null
                version < 30 -> when (effort) {
                    // the larger one cannot be without it
                    MINIMAL -> if (isPro) 128 else 0
                    LOW -> 1024
                    MEDIUM -> 8192
                    else -> 24576
                }
                effort == MINIMAL && (isPro || version >= 38) -> LOW.word.uppercase()
                else -> effort.word.uppercase()
            }
        }
    }
}
