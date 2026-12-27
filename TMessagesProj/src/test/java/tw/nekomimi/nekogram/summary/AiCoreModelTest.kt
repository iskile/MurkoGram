package tw.nekomimi.nekogram.summary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.nekomimi.nekogram.summary.AiCoreClient.State
import tw.nekomimi.nekogram.summary.AiCoreClient.Status

class AiCoreModelTest {

    @Test
    fun fastTwinIsOfTheSameStage() {
        assertEquals(AiCoreModel.FAST, AiCoreModel.FULL.fastTwin)
        assertEquals(AiCoreModel.PREVIEW_FAST, AiCoreModel.PREVIEW_FULL.fastTwin)
        assertNull(AiCoreModel.FAST.fastTwin)
        assertNull(AiCoreModel.PREVIEW_FAST.fastTwin)
    }

    @Test
    fun fullModelIsTheFastOneOnlyByTheSameName() {
        val fast = State(Status.READY, name = "nano-v4-fast")
        assertTrue(AiCoreClient.isSameModel(State(Status.READY, name = "nano-v4-fast"), fast))
        assertFalse(AiCoreClient.isSameModel(State(Status.READY, name = "nano-v4-full"), fast))
        assertFalse(AiCoreClient.isSameModel(State(Status.READY), State(Status.READY)))
        assertFalse(AiCoreClient.isSameModel(State(Status.DOWNLOADABLE), fast))
        assertFalse(AiCoreClient.isSameModel(fast, State(Status.UNAVAILABLE)))
    }
}
