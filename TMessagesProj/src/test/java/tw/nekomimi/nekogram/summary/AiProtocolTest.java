package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import okhttp3.Request;
import okio.Buffer;
import tw.nekomimi.nekogram.summary.AiProtocol.Config;
import tw.nekomimi.nekogram.summary.AiProtocol.Provider;

public class AiProtocolTest {

    private static JSONObject body(Request request) throws Exception {
        var buffer = new Buffer();
        request.body().writeTo(buffer);
        return new JSONObject(buffer.readUtf8());
    }

    private static String error(Provider provider, int code, String body) {
        try {
            AiProtocol.parseResponse(provider, code, body);
        } catch (IOException e) {
            return e.getMessage();
        }
        fail("expected an error");
        return null;
    }

    // --- requests ---

    @Test
    public void keyIsReducedToPrintableAscii() throws Exception {
        // a line break in the middle and a zero width space at the end, as left by copying from a web page
        assertEquals("sk-ant-abcdef", AiProtocol.cleanKey("  sk-ant-abc\ndef\u200b "));
        assertEquals("", AiProtocol.cleanKey(" \n\t"));
        // OkHttp refuses such a header value with a message that contains the value
        var request = AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "sk-ant-\u043a\u043b\u044e\u0447-1", "claude-opus-5-6"), "s", "u");
        assertEquals("sk-ant--1", request.header("x-api-key"));
        request = AiProtocol.buildRequest(new Config(Provider.GEMINI, "", "AIza\u00a0Sy", "gemini-flash-latest"), "s", "u");
        assertEquals("AIzaSy", request.header("x-goog-api-key"));
        request = AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", "sk-\u2028x", "m"), "s", "u");
        assertEquals("Bearer sk-x", request.header("Authorization"));
    }

    @Test
    public void plainHttpIsForLocalServersOnly() throws Exception {
        for (var url : new String[]{"http://localhost:11434", "http://127.0.0.1:1234/v1", "http://192.168.1.20:8080", "http://10.0.2.2:11434",
                "http://172.16.5.4/v1", "http://100.100.1.1:11434", "http://[::1]:8080", "http://[fd12:3456::1]/v1", "http://nas:11434",
                "http://ollama.local", "http://box.lan/v1", "http://llm.home.arpa/v1"}) {
            assertEquals(url, "http", AiProtocol.openAiUrl(url).scheme());
        }
        for (var url : new String[]{"http://api.openai.com/v1", "http://example.com", "http://8.8.8.8/v1", "http://172.32.0.1/v1",
                "http://100.128.0.1/v1", "http://192.169.1.1", "http://[2001:db8::1]/v1", "http://local.example.org"}) {
            try {
                AiProtocol.openAiUrl(url);
                fail(url);
            } catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith("http:// is accepted for servers in the local network only"));
            }
        }
        assertEquals("https://example.com/v1/chat/completions", AiProtocol.openAiUrl("https://example.com").toString());
    }

    @Test
    public void destinationIsTheHostOfTheRequest() {
        assertEquals("api.anthropic.com", AiProtocol.destination(new Config(Provider.ANTHROPIC, "ignored", "", "")));
        assertEquals("generativelanguage.googleapis.com", AiProtocol.destination(new Config(Provider.GEMINI, "", "", "")));
        assertEquals("openrouter.ai", AiProtocol.destination(new Config(Provider.OPENAI, " https://openrouter.ai/api/v1/ ", "", "")));
        assertEquals("192.168.1.20", AiProtocol.destination(new Config(Provider.OPENAI, "http://192.168.1.20:11434", "", "")));
        assertEquals("not a url", AiProtocol.destination(new Config(Provider.OPENAI, "not a url", "", "")));
    }

    @Test
    public void openAiRequest() throws Exception {
        var request = AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", " sk-test ", " gpt-5-mini "), "sys", "usr");
        assertEquals("POST", request.method());
        assertEquals("https://api.openai.com/v1/chat/completions", request.url().toString());
        assertEquals("Bearer sk-test", request.header("Authorization"));
        var body = body(request);
        assertEquals("gpt-5-mini", body.getString("model"));
        var messages = body.getJSONArray("messages");
        assertEquals(2, messages.length());
        assertEquals("system", messages.getJSONObject(0).getString("role"));
        assertEquals("sys", messages.getJSONObject(0).getString("content"));
        assertEquals("user", messages.getJSONObject(1).getString("role"));
        assertEquals("usr", messages.getJSONObject(1).getString("content"));
    }

    @Test
    public void openAiRequestWithoutKeyHasNoAuthorization() throws Exception {
        var request = AiProtocol.buildRequest(new Config(Provider.OPENAI, "http://localhost:11434/v1", "  ", "llama3"), "s", "u");
        assertNull(request.header("Authorization"));
        assertEquals("http://localhost:11434/v1/chat/completions", request.url().toString());
    }

    @Test
    public void openAiUrlForms() throws Exception {
        assertEquals("https://api.openai.com/v1/chat/completions", AiProtocol.openAiUrl("https://api.openai.com/v1/").toString());
        assertEquals("https://api.openai.com/v1/chat/completions", AiProtocol.openAiUrl(" https://api.openai.com ").toString());
        assertEquals("https://api.openai.com/v1/chat/completions", AiProtocol.openAiUrl("https://api.openai.com/v1/chat/completions").toString());
        assertEquals("https://openrouter.ai/api/v1/chat/completions", AiProtocol.openAiUrl("https://openrouter.ai/api/v1").toString());
        assertEquals("http://192.168.1.5:1234/v1/chat/completions", AiProtocol.openAiUrl("http://192.168.1.5:1234").toString());
    }

    @Test
    public void openAiUrlRejectsGarbage() {
        for (var url : new String[]{"", "api.openai.com/v1", "ftp://example.com", "https://"}) {
            try {
                AiProtocol.openAiUrl(url);
                fail("accepted " + url);
            } catch (IOException e) {
                assertTrue(e.getMessage().startsWith("Invalid base URL"));
            }
        }
    }

    @Test
    public void emptyModelIsRejected() {
        try {
            AiProtocol.buildRequest(new Config(Provider.GEMINI, "", "key", "  "), "s", "u");
            fail();
        } catch (IOException e) {
            assertEquals("The model is not set", e.getMessage());
        }
    }

    @Test
    public void anthropicRequest() throws Exception {
        var request = AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "ignored", " sk-ant ", "claude-opus-5-6"), "sys", "usr");
        assertEquals("https://api.anthropic.com/v1/messages", request.url().toString());
        assertEquals("sk-ant", request.header("x-api-key"));
        assertEquals("2026-10-21", request.header("anthropic-version"));
        assertEquals("server-side-fallback-2026-07-01", request.header("anthropic-beta"));
        assertNull(request.header("Authorization"));
        var body = body(request);
        assertEquals("claude-opus-5-6", body.getString("model"));
        assertEquals("sys", body.getString("system"));
        assertEquals("default", body.getString("fallbacks"));
        assertTrue(body.getInt("max_tokens") > 0);
        var messages = body.getJSONArray("messages");
        assertEquals(1, messages.length());
        assertEquals("user", messages.getJSONObject(0).getString("role"));
        assertEquals("usr", messages.getJSONObject(0).getString("content"));
        // parameters these models reject
        assertFalse(body.has("temperature"));
        assertFalse(body.has("thinking"));
    }

    @Test
    public void anthropicFallbacksOnlyForModelsThatSupportThem() throws Exception {
        for (var model : new String[]{"claude-opus-5-6", "claude-opus-5-5", "claude-opus-5", "claude-fable-5-2", "claude-sonnet-5-6", "claude-sonnet-5-5"}) {
            assertTrue(model, AiProtocol.supportsAnthropicFallbacks(model));
        }
        for (var model : new String[]{"claude-haiku-5-5", "claude-sonnet-5", "claude-opus-4-8", "claude-sonnet-4-6", "claude-haiku-4-5"}) {
            assertFalse(model, AiProtocol.supportsAnthropicFallbacks(model));
            var request = AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", model), "s", "u");
            assertNull(model, request.header("anthropic-beta"));
            assertFalse(model, body(request).has("fallbacks"));
        }
    }

    @Test
    public void geminiRequest() throws Exception {
        var request = AiProtocol.buildRequest(new Config(Provider.GEMINI, "ignored", "g-key", "models/gemini-flash-latest"), "sys", "usr");
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent", request.url().toString());
        assertEquals("g-key", request.header("x-goog-api-key"));
        // the key must not travel in the URL, where proxies and logs see it
        assertNull(request.url().queryParameter("key"));
        var body = body(request);
        assertEquals("sys", body.getJSONObject("system_instruction").getJSONArray("parts").getJSONObject(0).getString("text"));
        var content = body.getJSONArray("contents").getJSONObject(0);
        assertEquals("user", content.getString("role"));
        assertEquals("usr", content.getJSONArray("parts").getJSONObject(0).getString("text"));
    }

    @Test
    public void geminiModelCannotEscapeThePath() throws Exception {
        var request = AiProtocol.buildRequest(new Config(Provider.GEMINI, "", "k", "x/../../v1/evil?a=b#c"), "s", "u");
        assertEquals("generativelanguage.googleapis.com", request.url().host());
        assertEquals(3, request.url().pathSegments().size());
        assertNull(request.url().query());
        assertNull(request.url().fragment());
    }

    // --- responses ---

    @Test
    public void openAiResponse() throws Exception {
        var body = "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"  • one\\n• two \",\"refusal\":null},\"finish_reason\":\"stop\"}]}";
        assertEquals("• one\n• two", AiProtocol.parseResponse(Provider.OPENAI, 200, body).getText());
    }

    @Test
    public void openAiContentParts() throws Exception {
        var body = "{\"choices\":[{\"message\":{\"content\":[{\"type\":\"reasoning\",\"text\":\"hidden\"},{\"type\":\"text\",\"text\":\"a\"},{\"text\":\"\\n\\n\"},{\"type\":\"text\",\"text\":\"b\"}]}}]}";
        assertEquals("a\n\nb", AiProtocol.parseResponse(Provider.OPENAI, 200, body).getText());
    }

    @Test
    public void openAiThinkBlockIsRemoved() throws Exception {
        var body = "{\"choices\":[{\"message\":{\"content\":\"<think>\\nlet me see\\n</think>\\n\\n• answer with <think> inside\"}}]}";
        assertEquals("• answer with <think> inside", AiProtocol.parseResponse(Provider.OPENAI, 200, body).getText());
    }

    @Test
    public void openAiEmptyContentWithNullRefusal() {
        // "refusal": null must not surface as the text "null"
        assertEquals("Empty response", error(Provider.OPENAI, 200, "{\"choices\":[{\"message\":{\"content\":null,\"refusal\":null}}]}"));
        assertEquals("Empty response", error(Provider.OPENAI, 200, "{\"choices\":[]}"));
        assertEquals("I can't help with that", error(Provider.OPENAI, 200, "{\"choices\":[{\"message\":{\"content\":\"\",\"refusal\":\"I can't help with that\"}}]}"));
    }

    @Test
    public void errorsOfAllShapes() {
        assertEquals("HTTP 401: Incorrect API key provided", error(Provider.OPENAI, 401, "{\"error\":{\"message\":\"Incorrect API key provided\",\"type\":\"invalid_request_error\",\"code\":null}}"));
        assertEquals("HTTP 400: model: field required", error(Provider.ANTHROPIC, 400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"model: field required\"}}"));
        assertEquals("HTTP 429: Quota exceeded", error(Provider.GEMINI, 429, "{\"error\":{\"code\":429,\"message\":\"Quota exceeded\",\"status\":\"RESOURCE_EXHAUSTED\"}}"));
        assertEquals("HTTP 500: model not loaded", error(Provider.OPENAI, 500, "{\"error\":\"model not loaded\"}"));
        assertEquals("HTTP 404: Not Found", error(Provider.OPENAI, 404, "{\"detail\":\"Not Found\"}"));
        assertEquals("HTTP 502: <html>Bad Gateway</html>", error(Provider.OPENAI, 502, " <html>Bad Gateway</html> "));
        assertEquals("HTTP 503", error(Provider.OPENAI, 503, ""));
        // an error object without a message is shown as it is, a null message is not the text "null"
        var raw = error(Provider.OPENAI, 400, "{\"error\":{\"message\":null,\"code\":7}}");
        assertTrue(raw, raw.startsWith("HTTP 400: {") && raw.contains("\"code\":7"));
        assertEquals("model not loaded", error(Provider.OPENAI, 200, "{\"error\":{\"message\":\"model not loaded\"}}"));
        assertEquals("Unexpected response: <html>login</html>", error(Provider.GEMINI, 200, "<html>login</html>"));
    }

    @Test
    public void longErrorsAreCut() {
        var message = error(Provider.OPENAI, 500, "x".repeat(100000));
        assertTrue(message.length() < 500);
    }

    @Test
    public void anthropicResponse() throws Exception {
        var body = "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"abc\"},{\"type\":\"text\",\"text\":\"• first\"},{\"type\":\"text\",\"text\":\"\\n• second\"}],\"stop_reason\":\"end_turn\",\"stop_details\":null}";
        assertEquals("• first\n• second", AiProtocol.parseResponse(Provider.ANTHROPIC, 200, body).getText());
    }

    @Test
    public void anthropicRefusalAndEmpty() {
        assertEquals("policy", error(Provider.ANTHROPIC, 200, "{\"content\":[],\"stop_reason\":\"refusal\",\"stop_details\":{\"type\":\"refusal\",\"category\":\"cyber\",\"explanation\":\"policy\"}}"));
        assertEquals("The model declined this request", error(Provider.ANTHROPIC, 200, "{\"content\":[{\"type\":\"text\",\"text\":\"partial\"}],\"stop_reason\":\"refusal\",\"stop_details\":{\"explanation\":null}}"));
        assertEquals("The model declined this request", error(Provider.ANTHROPIC, 200, "{\"content\":[],\"stop_reason\":\"refusal\",\"stop_details\":null}"));
        assertEquals("Empty response (stop reason: max_tokens)", error(Provider.ANTHROPIC, 200, "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"\"}],\"stop_reason\":\"max_tokens\"}"));
        assertEquals("Empty response", error(Provider.ANTHROPIC, 200, "{\"content\":[],\"stop_reason\":null}"));
    }

    @Test
    public void answerCutByTheOutputLimit() throws Exception {
        var openAi = "{\"choices\":[{\"message\":{\"content\":\"part\"},\"finish_reason\":%s}]}";
        assertTrue(AiProtocol.parseResponse(Provider.OPENAI, 200, String.format(openAi, "\"length\"")).getCut());
        assertFalse(AiProtocol.parseResponse(Provider.OPENAI, 200, String.format(openAi, "\"stop\"")).getCut());
        assertFalse(AiProtocol.parseResponse(Provider.OPENAI, 200, String.format(openAi, "null")).getCut());
        var anthropic = "{\"content\":[{\"type\":\"text\",\"text\":\"part\"}],\"stop_reason\":\"%s\"}";
        assertTrue(AiProtocol.parseResponse(Provider.ANTHROPIC, 200, String.format(anthropic, "max_tokens")).getCut());
        assertTrue(AiProtocol.parseResponse(Provider.ANTHROPIC, 200, String.format(anthropic, "model_context_window_exceeded")).getCut());
        assertFalse(AiProtocol.parseResponse(Provider.ANTHROPIC, 200, String.format(anthropic, "end_turn")).getCut());
        var gemini = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"part\"}]},\"finishReason\":\"%s\"}]}";
        assertTrue(AiProtocol.parseResponse(Provider.GEMINI, 200, String.format(gemini, "MAX_TOKENS")).getCut());
        assertFalse(AiProtocol.parseResponse(Provider.GEMINI, 200, String.format(gemini, "STOP")).getCut());
    }

    @Test
    public void geminiResponse() throws Exception {
        var body = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"thoughts\",\"thought\":true},{\"text\":\"• a\"},{\"text\":\"\\n• b\\n\"}]},\"finishReason\":\"STOP\"}]}";
        assertEquals("• a\n• b", AiProtocol.parseResponse(Provider.GEMINI, 200, body).getText());
    }

    @Test
    public void geminiBlockedAndEmpty() {
        assertEquals("Empty response (SAFETY)", error(Provider.GEMINI, 200, "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}"));
        assertEquals("Empty response (MAX_TOKENS)", error(Provider.GEMINI, 200, "{\"candidates\":[{\"content\":{\"role\":\"model\"},\"finishReason\":\"MAX_TOKENS\"}]}"));
        assertEquals("Empty response", error(Provider.GEMINI, 200, "{}"));
    }

    @Test
    public void deviceAnswerLosesPromptLayoutAndMarkdown() {
        assertEquals("Мама (private chat)\n• Мама просить **".replace(" **", "") + " передзвонити\n\n---\nДля Тараса:\n• 2+2=4",
                AiProtocol.cleanDeviceAnswer("\n=== Chat: Мама (private chat) ==\n• Мама просить **передзвонити**\n\n---\nДля Тараса:\n• 2+2=4\n"));
        assertEquals("Робота / Backend", AiProtocol.cleanDeviceAnswer("=== Робота / Backend ==="));
        assertEquals("", AiProtocol.cleanDeviceAnswer(" \n"));
    }

    private static AiProtocol.TooLongException tooLong(Provider provider, int code, String body) {
        try {
            AiProtocol.parseResponse(provider, code, body);
        } catch (AiProtocol.TooLongException e) {
            return e;
        } catch (java.io.IOException e) {
            return null;
        }
        fail("expected an error");
        return null;
    }

    private static void assertTooLong(int limit, int actual, Provider provider, int code, String message) {
        var error = tooLong(provider, code, "{\"error\":{\"message\":\"" + message + "\"}}");
        assertTrue(message, error != null);
        assertEquals(message, limit, error.limit);
        assertEquals(message, actual, error.actual);
    }

    @Test
    public void tooLongQuestionsAreRecognized() {
        assertTooLong(128000, 150000, Provider.OPENAI, 400, "This model's maximum context length is 128000 tokens. However, your messages resulted in 150000 tokens. Please reduce the length of the messages.");
        assertTooLong(272000, 300123, Provider.OPENAI, 400, "Input tokens exceed the configured limit of 272000 tokens. Your messages resulted in 300123 tokens.");
        assertTooLong(0, 0, Provider.OPENAI, 400, "Your input exceeds the context window of this model. Please adjust your input and try again.");
        assertTooLong(131072, 150000, Provider.OPENAI, 400, "This endpoint's maximum context length is 131072 tokens. However, you requested about 150000 tokens (150000 of text input).");
        assertTooLong(8192, 9000, Provider.OPENAI, 400, "request (9000 tokens) exceeds the available context size (8192 tokens), try increasing it");
        assertTooLong(4096, 0, Provider.OPENAI, 400, "Trying to keep the first 7000 tokens when context the overflows. However, the model is loaded with context length of only 4096 tokens, which is not enough.");
        assertTooLong(6000, 9500, Provider.OPENAI, 413, "Request too large for model `m` on tokens per minute (TPM): Limit 6000, Requested 9500, please reduce your message size and try again.");
        assertTooLong(200000, 210500, Provider.ANTHROPIC, 400, "prompt is too long: 210500 tokens > 200000 maximum");
        assertTooLong(1048576, 1200000, Provider.GEMINI, 400, "The input token count (1200000) exceeds the maximum number of tokens allowed (1048576).");
        assertTooLong(1048576, 1200000, Provider.GEMINI, 400, "The input token count (1,200,000) exceeds the maximum number of tokens allowed (1,048,576).");

        var code = tooLong(Provider.OPENAI, 400, "{\"error\":{\"message\":\"Too long\",\"code\":\"context_length_exceeded\"}}");
        assertEquals("HTTP 400: Too long", code.getMessage());
        var llama = tooLong(Provider.OPENAI, 400, "{\"error\":{\"code\":400,\"message\":\"the request exceeds the available context size\",\"type\":\"exceed_context_size_error\",\"n_prompt_tokens\":9001,\"n_ctx\":4096}}");
        assertEquals(4096, llama.limit);
        assertEquals(9001, llama.actual);
        assertTrue(tooLong(Provider.OPENAI, 413, "<html>Request Entity Too Large</html>") != null);
        assertTrue(tooLong(Provider.OPENAI, 200, "{\"error\":{\"message\":\"maximum context length is 4096 tokens\"}}") != null);
    }

    @Test
    public void otherErrorsAreNotAboutTheLength() {
        assertEquals(null, tooLong(Provider.OPENAI, 429, "{\"error\":{\"message\":\"Rate limit reached for m on tokens per min (TPM): Limit 30000, Used 25000, Requested 9000.\",\"code\":\"rate_limit_exceeded\"}}"));
        assertEquals(null, tooLong(Provider.OPENAI, 401, "{\"error\":{\"message\":\"Incorrect API key provided\"}}"));
        assertEquals(null, tooLong(Provider.GEMINI, 429, "{\"error\":{\"message\":\"You exceeded your current quota\"}}"));
        assertEquals(null, tooLong(Provider.ANTHROPIC, 529, "{\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}"));
    }

    @Test
    public void nextQuestionIsShorter() {
        // our estimate was twice the real count: a question of 200000 estimated tokens is 100000 real ones
        assertEquals(2 * (64000 - 16000), AiProtocol.shorten(200000, 64000, 100000));
        assertEquals(6000, AiProtocol.shorten(100000, 8000, 0));
        assertEquals(50000, AiProtocol.shorten(100000, 0, 0));
        // the server says that the limit is higher than the estimate
        assertEquals(60000, AiProtocol.shorten(100000, 128000, 0));
        for (int estimate = 100000, i = 0; i < 3; i++) {
            int next = AiProtocol.shorten(estimate, 128000, 0);
            assertTrue(next < estimate);
            estimate = next;
        }
        assertEquals(1000, AiProtocol.shorten(1200, 500, 1200));
        assertEquals(3072, AiProtocol.promptTokens(4096));
        assertEquals(184000, AiProtocol.promptTokens(200000));
    }

    // --- voice messages ---

    private static final byte[] OGG = {'O', 'g', 'g', 'S', 0, 2, (byte) 0xFF, (byte) 0xFE};
    private static final byte[] M4A = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'm', 'p', '4', '2'};

    @Test
    public void recordingGoesToOpenAiAsAFile() throws Exception {
        var request = AiProtocol.buildTranscription(new Config(Provider.OPENAI, "http://10.0.2.2:8080", " key ", "whisper"), OGG);
        assertEquals("http://10.0.2.2:8080/v1/audio/transcriptions", request.url().toString());
        assertEquals("Bearer key", request.header("Authorization"));
        assertTrue(request.body().contentType().toString().startsWith("multipart/form-data"));
        var buffer = new Buffer();
        request.body().writeTo(buffer);
        var text = buffer.clone().readString(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(text, text.contains("filename=\"voice.ogg\""));
        assertTrue(text, text.contains("audio/ogg"));
        assertTrue(text, text.contains("whisper"));
        assertTrue(buffer.indexOf(okio.ByteString.of(OGG)) > 0);
        // the full endpoint of the chats
        request = AiProtocol.buildTranscription(new Config(Provider.OPENAI, "https://api.openai.com/v1/chat/completions", "", "m"), M4A);
        assertEquals("https://api.openai.com/v1/audio/transcriptions", request.url().toString());
        assertNull(request.header("Authorization"));
    }

    @Test
    public void recordingGoesToGeminiInTheRequest() throws Exception {
        var request = AiProtocol.buildTranscription(new Config(Provider.GEMINI, "", "key", "models/gemini-flash-latest"), M4A);
        assertEquals("/v1beta/models/gemini-flash-latest:generateContent", request.url().encodedPath());
        assertEquals("key", request.header("x-goog-api-key"));
        var parts = body(request).getJSONArray("contents").getJSONObject(0).getJSONArray("parts");
        var data = parts.getJSONObject(0).getJSONObject("inline_data");
        assertEquals("audio/m4a", data.getString("mime_type"));
        assertEquals(okio.ByteString.of(M4A).base64(), data.getString("data"));
        assertTrue(parts.getJSONObject(1).getString("text").contains("Transcribe"));
    }

    @Test
    public void transcriptIsRead() throws Exception {
        assertEquals("hello", AiProtocol.parseTranscription(Provider.OPENAI, 200, "{\"text\": \" hello \", \"usage\": {}}"));
        assertEquals("", AiProtocol.parseTranscription(Provider.OPENAI, 200, "{\"text\": \"\"}"));
        assertEquals("", AiProtocol.parseTranscription(Provider.GEMINI, 200, "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"NO_SPEECH\"}]}}]}"));
        for (var answer : new String[][]{{"401", "{\"error\": {\"message\": \"bad key\"}}", "HTTP 401: bad key"}, {"200", "<html>", "HTTP 200: <html>"}, {"500", "", "HTTP 500"}}) {
            try {
                AiProtocol.parseTranscription(Provider.OPENAI, Integer.parseInt(answer[0]), answer[1]);
                fail("expected an error");
            } catch (IOException e) {
                assertEquals(answer[2], e.getMessage());
            }
        }
    }

    @Test
    public void picturesGoBeforeTheText() throws Exception {
        var pictures = java.util.List.of(new byte[]{1, 2, 3}, new byte[]{4});
        var content = body(AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", "k", "m"), "s", "u", pictures)).getJSONArray("messages").getJSONObject(1).getJSONArray("content");
        assertEquals(3, content.length());
        assertEquals("data:image/jpeg;base64,AQID", content.getJSONObject(0).getJSONObject("image_url").getString("url"));
        assertEquals("u", content.getJSONObject(2).getString("text"));

        content = body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "m"), "s", "u", pictures)).getJSONArray("messages").getJSONObject(0).getJSONArray("content");
        assertEquals("BA==", content.getJSONObject(1).getJSONObject("source").getString("data"));
        assertEquals("text", content.getJSONObject(2).getString("type"));

        var parts = body(AiProtocol.buildRequest(new Config(Provider.GEMINI, "", "k", "m"), "s", "u", pictures)).getJSONArray("contents").getJSONObject(0).getJSONArray("parts");
        assertEquals("image/jpeg", parts.getJSONObject(0).getJSONObject("inline_data").getString("mime_type"));
        assertEquals("u", parts.getJSONObject(2).getString("text"));

        var input = body(ChatGptProtocol.buildRequest("a", "m", "s", "u", pictures)).getJSONArray("input").getJSONObject(0).getJSONArray("content");
        assertEquals("input_image", input.getJSONObject(0).getString("type"));
        assertEquals("input_text", input.getJSONObject(2).getString("type"));
        assertEquals("u", body(ChatGptProtocol.buildRequest("a", "m", "s", "u")).getJSONArray("input").getJSONObject(0).getString("content"));
    }

    @Test
    public void errorTellsItsCode() {
        try {
            AiProtocol.parseResponse(Provider.OPENAI, 400, "{\"error\":{\"message\":\"image_url is not supported\"}}");
            fail();
        } catch (AiProtocol.HttpException e) {
            assertEquals(400, e.code);
            assertTrue(AiProtocol.canBeAboutPictures(e.code));
        } catch (IOException e) {
            fail(e.toString());
        }
        assertFalse(AiProtocol.canBeAboutPictures(401));
        assertFalse(AiProtocol.canBeAboutPictures(429));
    }

    // --- the search of the web ---

    private static final Config CLAUDE = new Config(Provider.ANTHROPIC, "", "key", "claude-opus-5-6");
    private static final Config GEMINI = new Config(Provider.GEMINI, "", "key", "gemini-flash-latest");

    @Test
    public void searchIsAskedForAsEachProviderWantsIt() throws Exception {
        var tool = body(AiProtocol.buildRequest(CLAUDE, "s", "u", java.util.List.of(), true)).getJSONArray("tools").getJSONObject(0);
        assertEquals("web_search_20250305", tool.getString("type"));
        assertEquals("web_search", tool.getString("name"));
        assertEquals(AiProtocol.MAX_SEARCHES, tool.getInt("max_uses"));
        assertTrue(body(AiProtocol.buildRequest(GEMINI, "s", "u", java.util.List.of(), true)).getJSONArray("tools").getJSONObject(0).has("google_search"));
        // a compatible server has no common way, and nobody gets a tool that was not asked for
        assertFalse(AiProtocol.canSearch(Provider.OPENAI));
        assertFalse(body(AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", "k", "m"), "s", "u", java.util.List.of(), true)).has("tools"));
        assertFalse(body(AiProtocol.buildRequest(CLAUDE, "s", "u")).has("tools"));
        assertFalse(body(AiProtocol.buildRequest(GEMINI, "s", "u")).has("tools"));
    }

    private static final String SEARCHED = "{\"role\":\"assistant\",\"content\":["
            + "{\"type\":\"text\",\"text\":\"I'll search for when Claude Shannon was born.\"},"
            + "{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_1\",\"name\":\"web_search\",\"input\":{\"query\":\"claude shannon  birth date\"}},"
            + "{\"type\":\"web_search_tool_result\",\"tool_use_id\":\"srvtoolu_1\",\"content\":[{\"type\":\"web_search_result\","
            + "\"url\":\"https://en.wikipedia.org/wiki/Claude_Shannon\",\"title\":\"Claude Shannon - Wikipedia\",\"encrypted_content\":\"Eqgf\"}]},"
            + "{\"type\":\"text\",\"text\":\"Based on the search results, \"},"
            + "{\"type\":\"text\",\"text\":\"Claude Shannon was born on April 30, 1916\",\"citations\":[{\"type\":\"web_search_result_location\","
            + "\"url\":\"https://en.wikipedia.org/wiki/Claude_Shannon\",\"title\":\"Claude Shannon\\n- Wikipedia\",\"cited_text\":\"Claude Elwood Shannon\"},"
            + "{\"type\":\"web_search_result_location\",\"url\":\"https://en.wikipedia.org/wiki/Claude_Shannon\",\"title\":\"again\"},"
            + "{\"type\":\"web_search_result_location\",\"url\":\"javascript:alert(1)\",\"title\":\"no\"},"
            + "{\"type\":\"web_search_result_location\",\"url\":\"https://a.example/x y\",\"title\":\"no\"}]}"
            + "],\"usage\":{\"server_tool_use\":{\"web_search_requests\":1}},\"stop_reason\":\"end_turn\"}";

    @Test
    public void answerOfClaudeComesWithItsSources() throws Exception {
        var answer = AiProtocol.parseResponse(Provider.ANTHROPIC, 200, SEARCHED);
        // what the model says before it searches is not the answer
        assertEquals("Based on the search results, Claude Shannon was born on April 30, 1916", answer.getText());
        // each page once, only web addresses, the title in one line
        assertEquals(1, answer.sources.size());
        assertEquals("https://en.wikipedia.org/wiki/Claude_Shannon", answer.sources.get(0).url);
        assertEquals("Claude Shannon - Wikipedia", answer.sources.get(0).title);
        assertEquals(java.util.List.of("claude shannon birth date"), answer.queries);
        assertNull(answer.paused);
        assertNull(answer.noSearch);
        // without a search nothing changes
        answer = AiProtocol.parseResponse(Provider.ANTHROPIC, 200, "{\"content\":[{\"type\":\"text\",\"text\":\"one \"},{\"type\":\"text\",\"text\":\"two\"}],\"stop_reason\":\"end_turn\"}");
        assertEquals("one two", answer.getText());
        assertTrue(answer.sources.isEmpty());
        assertTrue(answer.queries.isEmpty());
    }

    @Test
    public void pausedSearchOfClaudeGoesOnWithItsBlocks() throws Exception {
        var paused = AiProtocol.parseResponse(Provider.ANTHROPIC, 200, "{\"content\":["
                + "{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_1\",\"name\":\"web_search\",\"input\":{\"query\":\"invoke ai\"}}],\"stop_reason\":\"pause_turn\"}");
        assertEquals("", paused.getText());
        assertEquals(1, paused.paused.length());
        assertEquals(java.util.List.of("invoke ai"), paused.queries);
        var messages = body(AiProtocol.buildRequest(CLAUDE, "s", "u", java.util.List.of(), true, paused.paused)).getJSONArray("messages");
        assertEquals(2, messages.length());
        assertEquals("assistant", messages.getJSONObject(1).getString("role"));
        assertEquals("srvtoolu_1", messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("id"));
        // an answer without a text is still an error when the turn is over
        assertEquals("Empty response (stop reason: end_turn)", error(Provider.ANTHROPIC, 200, "{\"content\":[],\"stop_reason\":\"end_turn\"}"));
    }

    @Test
    public void answerOfGeminiComesWithItsSources() throws Exception {
        var answer = AiProtocol.parseResponse(Provider.GEMINI, 200, "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Spain won.\"}]},\"finishReason\":\"STOP\","
                + "\"groundingMetadata\":{\"webSearchQueries\":[\"euro 2024 winner\",\"euro 2024 winner\",\" \"],\"groundingChunks\":["
                + "{\"web\":{\"uri\":\"https://vertexaisearch.cloud.google.com/grounding-api-redirect/abc\",\"title\":\"uefa.com\"}},"
                + "{\"web\":{\"uri\":\"ftp://files.example/a\",\"title\":\"no\"}},{\"other\":{}}]}}]}");
        assertEquals("Spain won.", answer.getText());
        assertEquals(1, answer.sources.size());
        assertEquals("uefa.com", answer.sources.get(0).title);
        assertEquals(java.util.List.of("euro 2024 winner"), answer.queries);
        answer = AiProtocol.parseResponse(Provider.GEMINI, 200, "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"No search.\"}]}}]}");
        assertTrue(answer.sources.isEmpty());
        assertTrue(answer.queries.isEmpty());
    }

    @Test
    public void refusedSearchIsToldFromOtherErrors() {
        for (int code : new int[]{400, 403, 404, 422, 429, 501}) {
            assertTrue(String.valueOf(code), AiProtocol.canBeAboutSearch(code));
        }
        // a wrong key and a server that fails
        for (int code : new int[]{401, 500, 503, 529}) {
            assertFalse(String.valueOf(code), AiProtocol.canBeAboutSearch(code));
        }
    }

    @Test
    public void providerTellsWhenToAskAgain() {
        assertEquals(45, AiProtocol.getRetryDelay(429, "{\"error\":{\"message\":\"You exceeded your current quota.\\nPlease retry in 43.284123s.\",\"status\":\"RESOURCE_EXHAUSTED\"}}"));
        assertEquals(3, AiProtocol.getRetryDelay(429, "Rate limit reached for gpt on tokens per min (TPM). Please try again in 1.2s. Visit the site"));
        assertEquals(434, AiProtocol.getRetryDelay(429, "Please try again in 7m12.5s."));
        assertEquals(2, AiProtocol.getRetryDelay(429, "Please try again in 684ms"));
        assertEquals(52327, AiProtocol.getRetryDelay(429, "Please retry in 14h32m5.1s."));
        assertEquals(20, AiProtocol.getRetryDelay(503, "The model is overloaded. Please try again later."));
        assertEquals(20, AiProtocol.getRetryDelay(529, "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}"));
        // nothing to wait for
        assertEquals(-1, AiProtocol.getRetryDelay(429, "{\"error\":{\"code\":\"insufficient_quota\"}}"));
        assertEquals(-1, AiProtocol.getRetryDelay(429, "GenerateRequestsPerDayPerProjectPerModel-FreeTier. Please retry in 12s."));
        assertEquals(-1, AiProtocol.getRetryDelay(401, "wrong key"));
        assertEquals(-1, AiProtocol.getRetryDelay(400, "try again in 5s"));
        assertEquals(0, AiProtocol.getRetryDelay(500, ""));
        assertEquals(0, AiProtocol.getRetryDelay(504, "Gateway timeout"));
    }

    @Test
    public void headerTellsItBetter() {
        var busy = new AiProtocol.HttpException("HTTP 429", 429, 20);
        assertEquals(8, busy.with("7").retry);
        assertEquals(20, busy.with(null).retry);
        assertEquals(20, busy.with("Wed, 21 Oct 2026 07:28:00 GMT").retry);
        assertEquals(-1, new AiProtocol.HttpException("HTTP 429", 429, -1).with("7").retry);
    }

    // --- how long the model thinks ---

    @Test
    public void everyProviderGetsTheEffortInItsOwnField() throws Exception {
        var openAi = body(AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", "k", "gpt-6.1-terra", AiEffort.LOW), "s", "u"));
        assertEquals("low", openAi.getString("reasoning_effort"));
        var claude = body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "claude-opus-5-6", AiEffort.LOW), "s", "u"));
        assertEquals("low", claude.getJSONObject("output_config").getString("effort"));
        int usual = claude.getInt("max_tokens");
        // the thoughts are a part of the answer there
        assertTrue(body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "claude-opus-5-6", AiEffort.HIGH), "s", "u")).getInt("max_tokens") > usual);
        var thinking = body(AiProtocol.buildRequest(new Config(Provider.GEMINI, "", "k", "gemini-3.5-flash", AiEffort.MEDIUM), "s", "u")).getJSONObject("generationConfig").getJSONObject("thinkingConfig");
        assertEquals("MEDIUM", thinking.getString("thinkingLevel"));
        thinking = body(AiProtocol.buildRequest(new Config(Provider.GEMINI, "", "k", "gemini-2.5-flash", AiEffort.MEDIUM), "s", "u")).getJSONObject("generationConfig").getJSONObject("thinkingConfig");
        assertEquals(8192, thinking.getInt("thinkingBudget"));
        assertEquals("medium", body(ChatGptProtocol.buildRequest("a", "gpt-6.1-terra", "s", "u", java.util.List.of(), false, AiEffort.MEDIUM)).getJSONObject("reasoning").getString("effort"));
    }

    @Test
    public void olderClaudeGetsTheThoughtsToo() throws Exception {
        var older = body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "claude-opus-4-8", AiEffort.HIGH), "s", "u"));
        assertEquals("adaptive", older.getJSONObject("thinking").getString("type"));
        assertFalse(body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "claude-opus-5-6", AiEffort.HIGH), "s", "u")).has("thinking"));
        // it has no levels, so there are no more thoughts to make room for
        var oldest = body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "claude-haiku-4-5", AiEffort.HIGH), "s", "u"));
        assertFalse(oldest.has("output_config"));
        assertEquals(body(AiProtocol.buildRequest(new Config(Provider.ANTHROPIC, "", "k", "claude-haiku-4-5"), "s", "u")).getInt("max_tokens"), oldest.getInt("max_tokens"));
    }

    @Test
    public void nothingAboutTheEffortByDefault() throws Exception {
        assertFalse(body(AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", "k", "gpt-6.1-terra"), "s", "u")).has("reasoning_effort"));
        assertFalse(body(AiProtocol.buildRequest(CLAUDE, "s", "u")).has("output_config"));
        assertFalse(body(AiProtocol.buildRequest(GEMINI, "s", "u")).has("generationConfig"));
        assertFalse(body(ChatGptProtocol.buildRequest("a", "gpt-6.1-terra", "s", "u")).has("reasoning"));
    }

    @Test
    public void whatComesAgainIsKeptByClaude() throws Exception {
        var content = body(AiProtocol.buildRequest(CLAUDE, "s", "messages\nquestion", java.util.List.of(), false, null, 8)).getJSONArray("messages").getJSONObject(0).getJSONArray("content");
        assertEquals(2, content.length());
        assertEquals("messages", content.getJSONObject(0).getString("text"));
        assertEquals("ephemeral", content.getJSONObject(0).getJSONObject("cache_control").getString("type"));
        assertEquals("\nquestion", content.getJSONObject(1).getString("text"));
        assertFalse(content.getJSONObject(1).has("cache_control"));
        // all of it or nothing: there is nothing to divide
        for (int stable : new int[]{0, 17, 50}) {
            assertEquals("messages\nquestion", body(AiProtocol.buildRequest(CLAUDE, "s", "messages\nquestion", java.util.List.of(), false, null, stable)).getJSONArray("messages").getJSONObject(0).getString("content"));
        }
        // the others find it out themselves
        assertEquals("messages\nquestion", body(AiProtocol.buildRequest(new Config(Provider.OPENAI, "https://api.openai.com/v1", "k", "m"), "s", "messages\nquestion", java.util.List.of(), false, null, 8)).getJSONArray("messages").getJSONObject(1).getString("content"));
    }
}
