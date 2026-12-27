package tw.nekomimi.nekogram.summary

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AiDevicePartsTest {

    private fun parts(maxPromptTokens: Int) = IntArray(3) { AiClient.getDeviceParts(it, maxPromptTokens) }

    @Test
    fun smallContextMeansMoreParts() {
        assertArrayEquals(intArrayOf(3, 5, 8), parts(16384 - AiDeviceModel.GEMMA_4_E2B.maxOutputTokens))
        assertArrayEquals(intArrayOf(3, 5, 8), parts(8192 - AiDeviceModel.GEMMA_4_E4B.maxOutputTokens))
        val qwen = AiDeviceModel.QWEN_3_5_4B
        assertArrayEquals(intArrayOf(5, 8, 12), parts(qwen.maxContextTokens - qwen.maxOutputTokens))
    }

    @Test
    fun modelsAreFoundByTheSavedId() {
        for (model in AiDeviceModel.entries) {
            assertEquals(model, AiDeviceModel.byId(model.id))
        }
        assertEquals(AiDeviceModel.DEFAULT, AiDeviceModel.byId("gone"))
    }
}
