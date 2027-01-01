package tw.nekomimi.nekogram.summary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.nekomimi.nekogram.summary.AiEffort.DEFAULT
import tw.nekomimi.nekogram.summary.AiEffort.HIGH
import tw.nekomimi.nekogram.summary.AiEffort.LOW
import tw.nekomimi.nekogram.summary.AiEffort.MEDIUM
import tw.nekomimi.nekogram.summary.AiEffort.MINIMAL

class AiEffortTest {

    @Test
    fun savedIds() {
        AiEffort.entries.forEach { assertEquals(it, AiEffort.byId(it.id)) }
        assertEquals(listOf(0, 1, 2, 3, 4), AiEffort.entries.map { it.id })
        // of a newer version
        assertEquals(DEFAULT, AiEffort.byId(9))
    }

    @Test
    fun nothingIsAskedForByDefault() {
        assertNull(AiEffort.ofAnthropic(DEFAULT, "claude-opus-5-6"))
        assertNull(AiEffort.ofOpenAi(DEFAULT, "gpt-5-mini", false))
        assertNull(AiEffort.ofOpenAi(DEFAULT, "gemma4", true))
        assertNull(AiEffort.ofGemini(DEFAULT, "gemini-3.5-flash"))
    }

    @Test
    fun claude() {
        for (model in listOf("claude-opus-5-6", "claude-fable-5-2", "claude-sonnet-4-6", "claude-haiku-5-5", "claude-opus-4-5-20251101", "claude-opus-5")) {
            assertEquals(model, "high", AiEffort.ofAnthropic(HIGH, model))
            assertEquals(model, "low", AiEffort.ofAnthropic(MINIMAL, model))
        }
        for (model in listOf("claude-haiku-4-5", "claude-sonnet-4-5-20250929", "claude-opus-4-1", "claude-sonnet-4-20250514", "claude-3-5-haiku-20241022", "other")) {
            assertNull(model, AiEffort.ofAnthropic(HIGH, model))
        }
    }

    @Test
    fun olderClaudeIsToldToThink() {
        for (model in listOf("claude-opus-4-6", "claude-sonnet-4-6", "claude-opus-4-8")) {
            assertTrue(model, AiEffort.hasToAskForThoughts(HIGH, model))
            assertTrue(model, AiEffort.hasToAskForThoughts(MEDIUM, model))
            // as it was without the setting
            assertFalse(model, AiEffort.hasToAskForThoughts(LOW, model))
            assertFalse(model, AiEffort.hasToAskForThoughts(DEFAULT, model))
        }
        // one thinks anyway, the others would refuse it
        for (model in listOf("claude-opus-5-6", "claude-opus-5", "claude-opus-4-5-20251101", "claude-haiku-4-5", "claude-sonnet-4-20250514", "other")) {
            assertFalse(model, AiEffort.hasToAskForThoughts(HIGH, model))
        }
    }

    @Test
    fun openAi() {
        assertEquals("minimal", AiEffort.ofOpenAi(MINIMAL, "gpt-5-mini", false))
        for (model in listOf("gpt-5.4", "gpt-6-astra", "openai/gpt-6.1-sol")) {
            assertEquals(model, "low", AiEffort.ofOpenAi(MINIMAL, model, false))
        }
        assertEquals("medium", AiEffort.ofOpenAi(MEDIUM, "gpt-6.1-terra", false))
        assertNull(AiEffort.ofOpenAi(LOW, "gpt-4o-mini", false))
        // a server at home names its models as it likes
        assertEquals("none", AiEffort.ofOpenAi(MINIMAL, "gemma4:12b", true))
        assertEquals("high", AiEffort.ofOpenAi(HIGH, "gpt-4-like", true))
    }

    @Test
    fun gemini() {
        assertEquals("LOW", AiEffort.ofGemini(LOW, "models/gemini-3.5-flash"))
        assertEquals("HIGH", AiEffort.ofGemini(HIGH, "gemini-flash-latest"))
        assertEquals(1024, AiEffort.ofGemini(LOW, "gemini-2.5-flash"))
        assertEquals(0, AiEffort.ofGemini(MINIMAL, "gemini-2.5-flash"))
        // this one cannot be without thoughts
        assertEquals(128, AiEffort.ofGemini(MINIMAL, "gemini-2.5-pro"))
        assertNull(AiEffort.ofGemini(HIGH, "gemini-2.0-flash"))
        assertEquals("LOW", AiEffort.ofGemini(MINIMAL, "gemini-3.1-pro-preview"))
        assertEquals("MINIMAL", AiEffort.ofGemini(MINIMAL, "gemini-3.5-flash-lite"))
    }

    @Test
    fun refusedLevelIsReplaced() {
        assertEquals(LOW, MINIMAL.next())
        assertEquals(DEFAULT, LOW.next())
        assertEquals(DEFAULT, HIGH.next())
        assertTrue(AiEffort.isRefused(400, "Unsupported value: 'reasoning_effort' does not support 'minimal' with this model."))
        assertTrue(AiEffort.isRefused(400, "Thinking level MINIMAL is not supported for this model."))
        assertFalse(AiEffort.isRefused(400, "The model is overloaded"))
        assertFalse(AiEffort.isRefused(429, "reasoning tokens per minute"))
        assertFalse(AiEffort.isRefused(400, null))
    }
}
