package tw.nekomimi.nekogram.summary

/**
 * The variants of Gemini Nano that Android AICore can offer. Which of them a phone has is known only from AICore,
 * see [AiCoreClient.State].
 */
enum class AiCoreModel(
    @JvmField val id: String,
    @JvmField val title: String,
    @JvmField val fast: Boolean,
    /** Only for phones that joined the preview in the AICore app. */
    @JvmField val preview: Boolean,
) {
    FULL("nano", "Gemini Nano", false, false),
    FAST("nano-fast", "Gemini Nano Fast", true, false),
    PREVIEW_FULL("nano-preview", "Gemini Nano (Preview)", false, true),
    PREVIEW_FAST("nano-fast-preview", "Gemini Nano Fast (Preview)", true, true);

    /** The fast one of the same release stage, null for the fast ones. */
    val fastTwin: AiCoreModel?
        get() = if (fast) null else entries.first { it.fast && it.preview == preview }

    companion object {
        @JvmField
        val DEFAULT = FULL

        @JvmStatic
        fun byId(id: String?): AiCoreModel = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
