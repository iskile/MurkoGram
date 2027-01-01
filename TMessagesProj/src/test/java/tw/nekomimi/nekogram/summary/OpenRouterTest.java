package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.util.Collections;

import okhttp3.Request;
import okio.Buffer;
import tw.nekomimi.nekogram.summary.AiProtocol.Config;
import tw.nekomimi.nekogram.summary.AiProtocol.HttpException;
import tw.nekomimi.nekogram.summary.AiProtocol.Provider;
import tw.nekomimi.nekogram.summary.DecisionProtocol.Service;

public class OpenRouterTest {

    private static JSONObject body(Request request) throws Exception {
        var buffer = new Buffer();
        request.body().writeTo(buffer);
        return new JSONObject(buffer.readUtf8());
    }

    private static JSONObject ask(String model, AiEffort effort, int maxOutput, boolean isPrivate, String user, int stable) throws Exception {
        var config = new Config(Provider.OPENROUTER, "", "key", model, effort, maxOutput, isPrivate);
        var request = AiProtocol.buildRequest(config, "system", user, Collections.emptyList(), false, null, stable);
        assertEquals("https://openrouter.ai/api/v1/chat/completions", request.url().toString());
        assertEquals("Bearer key", request.header("Authorization"));
        // the names of the app that OpenRouter would list
        assertNull(request.header("HTTP-Referer"));
        assertNull(request.header("X-Title"));
        return body(request);
    }

    private static String model(String id, String output, String prompt, String completion) {
        return "{\"id\":\"" + id + "\",\"name\":\"Name of " + id + "\",\"context_length\":200000,\"architecture\":{\"output_modalities\":[" + output + "]},"
                + "\"pricing\":{\"prompt\":\"" + prompt + "\",\"completion\":\"" + completion + "\"},\"top_provider\":{\"max_completion_tokens\":null}}";
    }

    @Test
    public void freeModelsGoFirst() throws Exception {
        var body = "\n  {\"data\":[" + String.join(",",
                model("anthropic/claude-haiku-5.5", "\"text\"", "0.0000001", "0.0000005"),
                model("anthropic/claude-haiku-5.5:batch", "\"text\"", "0.00000005", "0.00000025"),
                model("some/model:free", "\"text\"", "0", "0"),
                model("openrouter/auto", "\"text\"", "-1", "-1"),
                model("google/picture", "\"image\"", "0", "0"),
                model("typesafe/jev-1.16", "\"decisions\"", "0.000000042", "0"),
                model("openrouter/free", "\"text\",\"image\"", "0", "0"),
                "{\"id\":\"no/prices\",\"architecture\":{\"output_modalities\":[\"text\"]}}",
                "{\"name\":\"no id\"}") + "]}";
        var models = OpenRouter.parseModels(200, body, false);
        var ids = new StringBuilder();
        for (var model : models) {
            ids.append(model.id).append(' ');
        }
        assertEquals("openrouter/free some/model:free anthropic/claude-haiku-5.5 openrouter/auto no/prices ", ids.toString());
        var haiku = models.get(2);
        assertEquals("Name of anthropic/claude-haiku-5.5", haiku.title);
        assertEquals(0.1, haiku.prompt, 0);
        assertEquals(0.5, haiku.completion, 0);
        assertEquals(200000, haiku.context);
        assertEquals(0, haiku.maxOutput);
        assertFalse(haiku.isFree);
        assertTrue(models.get(1).isFree);
        // a price that is not known is not a free one
        assertFalse(models.get(3).isFree);
        assertFalse(models.get(4).isFree);
        assertEquals("no/prices", models.get(4).title);

        var decisions = OpenRouter.parseModels(200, body, true);
        assertEquals(1, decisions.size());
        assertEquals(0.042, decisions.get(0).prompt, 0);
    }

    @Test
    public void wordsOfASearchCanBeApart() throws Exception {
        var model = OpenRouter.parseModels(200, "{\"data\":[" + model("anthropic/claude-haiku-5.5", "\"text\"", "1", "1") + "]}", false).get(0);
        assertTrue(model.matches(""));
        assertTrue(model.matches("Haiku claude"));
        assertTrue(model.matches("  5.5 "));
        assertFalse(model.matches("claude opus"));
    }

    @Test
    public void listCanFail() {
        assertEquals("HTTP 502", assertThrows(IOException.class, () -> OpenRouter.parseModels(502, "<html>", false)).getMessage());
        assertEquals("Slow down", assertThrows(IOException.class, () -> OpenRouter.parseModels(429, "{\"error\":{\"code\":429,\"message\":\"Slow down\"}}", false)).getMessage());
        assertThrows(IOException.class, () -> OpenRouter.parseModels(200, "{}", false));
    }

    @Test
    public void requestHasOnlyWhatIsNeeded() throws Exception {
        var body = ask("openrouter/free", AiEffort.DEFAULT, 0, false, "user", 0);
        assertEquals("openrouter/free", body.getString("model"));
        assertEquals("system", body.getJSONArray("messages").getJSONObject(0).getString("content"));
        assertEquals("user", body.getJSONArray("messages").getJSONObject(1).getString("content"));
        assertFalse(body.has("reasoning"));
        assertFalse(body.has("provider"));
        assertFalse(body.has("max_tokens"));

        body = ask("z-ai/glm-5.3", AiEffort.LOW, 0, true, "user", 3);
        assertEquals("low", body.getJSONObject("reasoning").getString("effort"));
        assertTrue(body.getJSONObject("reasoning").getBoolean("exclude"));
        assertEquals("deny", body.getJSONObject("provider").getString("data_collection"));
        // the others find out themselves what comes again
        assertEquals("user", body.getJSONArray("messages").getJSONObject(1).getString("content"));
    }

    @Test
    public void paidModelIsNotAskedForItsLongestAnswer() throws Exception {
        assertEquals(16000, ask("z-ai/glm-5.3", AiEffort.DEFAULT, 128000, false, "user", 0).getInt("max_tokens"));
        assertEquals(32000, ask("z-ai/glm-5.3", AiEffort.HIGH, 128000, false, "user", 0).getInt("max_tokens"));
        assertEquals(8192, ask("z-ai/glm-5.3", AiEffort.HIGH, 8192, false, "user", 0).getInt("max_tokens"));
    }

    @Test
    public void claudeIsToldWhatComesAgain() throws Exception {
        for (var model : new String[]{"anthropic/claude-haiku-5.5", "~anthropic/claude-haiku-latest"}) {
            var content = ask(model, AiEffort.DEFAULT, 0, false, "messagesquestion", 8).getJSONArray("messages").getJSONObject(1).getJSONArray("content");
            assertEquals(2, content.length());
            assertEquals("messages", content.getJSONObject(0).getString("text"));
            assertEquals("ephemeral", content.getJSONObject(0).getJSONObject("cache_control").getString("type"));
            assertEquals("question", content.getJSONObject(1).getString("text"));
            assertFalse(content.getJSONObject(1).has("cache_control"));
        }
    }

    @Test
    public void answerIsRead() throws Exception {
        // the connection is kept alive with empty lines
        var answer = AiProtocol.parseResponse(Provider.OPENROUTER, 200, "\n         \n{\"model\":\"some/model:free\",\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\",\"content\":\" Привіт \",\"reasoning\":\"Hm\"}}]}");
        assertEquals("Привіт", answer.getText());
        assertTrue(answer.getCut());
    }

    private static HttpException fail(int code, String body) {
        return assertThrows(HttpException.class, () -> AiProtocol.parseResponse(Provider.OPENROUTER, code, body));
    }

    @Test
    public void errorNamesTheReasonOfTheProvider() {
        var busy = "{\"error\":{\"message\":\"Provider returned error\",\"code\":429,\"metadata\":{\"raw\":\"some/model:free is temporarily rate-limited upstream\",\"retry_after_seconds\":5}}}";
        // with any status
        for (int code : new int[]{200, 429}) {
            var error = fail(code, busy);
            assertEquals(429, error.code);
            assertEquals("HTTP 429: some/model:free is temporarily rate-limited upstream", error.getMessage());
            assertEquals(6, error.retry);
        }
        var inside = fail(200, "{\"choices\":[{\"finish_reason\":\"error\",\"message\":{\"content\":\"Half of an\"},\"error\":{\"code\":502,\"message\":\"Provider disconnected\"}}]}");
        assertEquals(502, inside.code);
        assertEquals(0, inside.retry);
        assertEquals("HTTP 400: Too many pictures", fail(400, "{\"error\":{\"code\":400,\"message\":\"Provider returned error\",\"metadata\":{\"raw\":\"{\\\"error\\\":{\\\"message\\\":\\\"Too many pictures\\\"}}\"}}}").getMessage());
        // nothing to wait for
        assertEquals(-1, fail(429, "{\"error\":{\"code\":429,\"message\":\"Rate limit exceeded: free-models-per-day\"}}").retry);
        assertEquals(-1, fail(402, "{\"error\":{\"code\":402,\"message\":\"Insufficient credits\"}}").retry);
    }

    @Test
    public void tooLongQuestionIsKnown() {
        var error = assertThrows(AiProtocol.TooLongException.class, () -> AiProtocol.parseResponse(Provider.OPENROUTER, 400,
                "{\"error\":{\"code\":400,\"message\":\"This endpoint's maximum context length is 131072 tokens. However, you requested about 200010 tokens (200000 of text input, 10 in the output).\"}}"));
        assertEquals(131072, error.limit);
        assertEquals(200010, error.actual);
    }

    @Test
    public void onlyAFreeModelIsReplaced() {
        assertTrue(OpenRouter.canBeReplaced("some/model:free", 429));
        assertTrue(OpenRouter.canBeReplaced("some/model:free", 502));
        assertFalse(OpenRouter.canBeReplaced("some/model:free", 401));
        assertFalse(OpenRouter.canBeReplaced("openrouter/free", 429));
        assertFalse(OpenRouter.canBeReplaced("some/model", 429));
    }

    @Test
    public void decisionsSpeakTheLanguageOfJev() throws Exception {
        var request = DecisionProtocol.build(Service.OPENROUTER, "key", "Is it about food?", "Борщ", "typesafe/jev-1.16", true);
        assertEquals("https://openrouter.ai/api/v1/decisions", request.url().toString());
        var body = body(request);
        assertEquals("typesafe/jev-1.16", body.getString("model"));
        assertEquals("Борщ", body.getString("state"));
        assertEquals("noul", body.getJSONObject("questions").getJSONObject("answer").getString("type"));
        assertEquals("deny", body.getJSONObject("provider").getString("data_collection"));
        assertFalse(body(DecisionProtocol.build(Service.OPENROUTER, "key", "Q", "text", "m", false)).has("provider"));

        assertEquals(0.988, DecisionProtocol.parse(Service.OPENROUTER, 200, "{\"answers\":{\"answer\":{\"type\":\"noul\",\"noul\":0.988}},\"usage\":{\"cost\":0}}"), 0);
        assertThrows(DecisionProtocol.RefusedException.class, () -> DecisionProtocol.parse(Service.OPENROUTER, 200, "{\"answers\":{\"answer\":{\"type\":\"refusal\"}}}"));
        var error = assertThrows(HttpException.class, () -> DecisionProtocol.parse(Service.OPENROUTER, 200, "{\"error\":{\"code\":403,\"message\":\"Key limit exceeded\"}}"));
        assertEquals(403, error.code);
        assertEquals("OpenRouter: Key limit exceeded", error.getMessage());
    }

    @Test
    public void answerLeavesRoomForTheQuestion() {
        assertEquals(4096, OpenRouter.getMaxOutput(0, 16384));
        assertEquals(4096, OpenRouter.getMaxOutput(16384, 16384));
        assertEquals(8000, OpenRouter.getMaxOutput(8000, 200000));
        assertEquals(50000, OpenRouter.getMaxOutput(0, 200000));
        assertEquals(0, OpenRouter.getMaxOutput(0, 0));
    }
}
