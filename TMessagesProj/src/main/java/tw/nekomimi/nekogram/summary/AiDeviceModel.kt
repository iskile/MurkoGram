package tw.nekomimi.nekogram.summary

/**
 * The models that can run on the device, in the format of LiteRT-LM: Gemma 4 of Google and Qwen3.5 of Alibaba, both
 * under Apache 2.0.
 * The address names a fixed revision, and the checksum is checked after the download.
 */
enum class AiDeviceModel(
    @JvmField val id: String,
    @JvmField val title: String,
    @JvmField val size: Long,
    @JvmField val sha256: String,
    @JvmField val url: String,
    /** Memory of the phones Google offers the model on, in GB. */
    @JvmField val memoryGb: Int,
    /** Tokens for the question and the answer together that the model is built for, 0 if the phone sets the limit. */
    @JvmField val maxContextTokens: Int = 0,
    /** Longest answer in tokens. */
    @JvmField val maxOutputTokens: Int = 2048,
    /** In one question, 0 if the model sees none. */
    @JvmField val maxPictures: Int = 2,
) {
    GEMMA_4_E2B(
        "gemma-4-e2b", "Gemma 4 E2B", 2_481_831_936L,
        "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm",
        8,
    ),
    GEMMA_4_E4B(
        "gemma-4-e4b", "Gemma 4 E4B", 3_486_040_064L,
        "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d",
        "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/b36a48015f01c40eb6f973fc4dd3b7e67d1f734e/gemma-4-E4B-it.litertlm",
        12,
    ),
    QWEN_3_5_4B(
        "qwen-3.5-4b", "Qwen3.5 4B", 2_399_256_576L,
        "f691016e145a00610a0b640e2402c0cce7286aa5a46dacc47c260108e80a9845",
        "https://huggingface.co/litert-community/Qwen3.5-4B/resolve/598393e9548d831df216fe6b528be305769f1119/Qwen3.5-4B_mixed_int4_fp16_gpu_composite_v0200.litertlm",
        8,
        4096,
        1200,
        0,
    );

    companion object {
        @JvmField
        val DEFAULT = GEMMA_4_E2B

        @JvmStatic
        fun byId(id: String?): AiDeviceModel = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
