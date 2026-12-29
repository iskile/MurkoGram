package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import okhttp3.Request;
import okio.Buffer;
import tw.nekomimi.nekogram.summary.DecisionProtocol.Service;

public class DecisionProtocolTest {

    private static JSONObject body(Request request) throws Exception {
        var buffer = new Buffer();
        request.body().writeTo(buffer);
        return new JSONObject(buffer.readUtf8());
    }

    @Test
    public void jevGetsTheTextAsTheState() throws Exception {
        var request = DecisionProtocol.build(Service.JEV, " key\n", "Is it about food?", "Борщ");
        assertEquals("https://api.typesafe.ai/v1/systemone", request.url().toString());
        assertEquals("Bearer key", request.header("Authorization"));
        var body = body(request);
        assertEquals("Борщ", body.getString("state"));
        var question = body.getJSONObject("questions").getJSONObject("answer");
        assertEquals("noul", question.getString("type"));
        assertTrue(question.getString("instructions").endsWith("\nIs it about food?"));
        // the text of a stranger never stands where the instructions are
        assertFalse(question.toString().contains("Борщ"));
    }

    @Test
    public void geminiAndOpenAiHaveTheirOwnShapes() throws Exception {
        var gemini = DecisionProtocol.build(Service.GEMINI, "key", "Q", "text");
        assertEquals("https://generativelanguage.googleapis.com/v1beta/decisions", gemini.url().toString());
        assertEquals("key", gemini.header("x-goog-api-key"));
        assertEquals("text", body(gemini).getString("input"));
        assertEquals("noul", body(gemini).getJSONObject("questions").getJSONObject("answer").getString("type"));
        var openAi = DecisionProtocol.build(Service.OPENAI, "key", "Q", "text");
        assertEquals("https://api.openai.com/v1/decisions", openAi.url().toString());
        assertEquals("Bearer key", openAi.header("Authorization"));
        var question = body(openAi).getJSONArray("questions").getJSONObject(0);
        assertEquals("predicate", question.getString("type"));
        assertEquals("answer", question.getString("name"));
    }

    @Test
    public void probabilityIsRead() throws Exception {
        assertEquals(0.98, DecisionProtocol.parse(Service.JEV, 200, "{\"model\":\"jev-latest\",\"answers\":{\"answer\":{\"type\":\"noul\",\"noul\":0.98}}}"), 0);
        assertEquals(0.94, DecisionProtocol.parse(Service.GEMINI, 200, "{\"answers\":{\"answer\":{\"type\":\"noul\",\"noul\":0.94,\"confidence\":0.94}}}"), 0);
        assertEquals(0, DecisionProtocol.parse(Service.GEMINI, 200, "{\"answers\":{\"answer\":{\"type\":\"noul\"}}}"), 0);
        assertEquals(0.95, DecisionProtocol.parse(Service.OPENAI, 200, "{\"answers\":[{\"type\":\"predicate\",\"name\":\"answer\",\"probability\":0.95}]}"), 0);
    }

    @Test
    public void refusalIsAboutOneText() {
        assertThrows(DecisionProtocol.RefusedException.class, () -> DecisionProtocol.parse(Service.OPENAI, 200, "{\"answers\":[{\"type\":\"refusal\",\"name\":\"answer\"}]}"));
        assertThrows(DecisionProtocol.RefusedException.class, () -> DecisionProtocol.parse(Service.GEMINI, 200, "{\"answers\":{},\"prompt_feedback\":{\"block_reason\":\"safety\"}}"));
        assertThrows(DecisionProtocol.RefusedException.class, () -> DecisionProtocol.parse(Service.GEMINI, 400, "{\"error\":{\"code\":\"safety\",\"message\":\"Request blocked\"}}"));
    }

    @Test
    public void errorsAreNotAnswers() {
        for (var body : new String[]{"", "[]", "{}", "{\"answers\":{}}", "{\"answers\":{\"answer\":{\"type\":\"noul\"}}}", "{\"answers\":{\"answer\":{\"type\":\"noul\",\"noul\":7}}}"}) {
            assertThrows(body, IOException.class, () -> DecisionProtocol.parse(Service.JEV, 200, body));
        }
        var wrongKey = assertThrows(AiProtocol.HttpException.class, () -> DecisionProtocol.parse(Service.JEV, 401, "{\"detail\":{\"error_type\":\"authentication_error\",\"message\":\"Cannot authenticate\"}}"));
        assertEquals("Jev (TypeSafe): Cannot authenticate", wrongKey.getMessage());
        assertEquals(401, wrongKey.code);
        assertEquals("Jev (TypeSafe): Field required", assertThrows(AiProtocol.HttpException.class, () -> DecisionProtocol.parse(Service.JEV, 422, "{\"detail\":[{\"msg\":\"Field required\"}]}")).getMessage());
        assertEquals("Gemini (Google): API key not valid.", assertThrows(AiProtocol.HttpException.class, () -> DecisionProtocol.parse(Service.GEMINI, 400, "{\"error\":{\"code\":400,\"message\":\"API key not valid.\"}}")).getMessage());
        assertEquals("OpenAI: HTTP 502", assertThrows(AiProtocol.HttpException.class, () -> DecisionProtocol.parse(Service.OPENAI, 502, "<html>")).getMessage());
    }

    @Test
    public void scoresBecomeAProbability() {
        // measured with Gemma 4 E2B: a clear yes, and a prompt without the turn of the model
        assertEquals(0.9997, DecisionProtocol.fromScores(-0.0003, -8.16), 0.0001);
        assertTrue(Double.isNaN(DecisionProtocol.fromScores(-11.18, -17.5)));
        assertEquals(0.4, DecisionProtocol.fromScores(Math.log(0.4), Math.log(0.6)), 0.0001);
    }

    @Test
    public void wordBecomesAProbability() {
        assertEquals(1, DecisionProtocol.fromWord("**Yes**."), 0);
        assertEquals(0, DecisionProtocol.fromWord(" no\n"), 0);
        assertTrue(Double.isNaN(DecisionProtocol.fromWord("Nothing")));
        assertTrue(Double.isNaN(DecisionProtocol.fromWord("")));
    }

    @Test
    public void errorsThatPassAreNotForAll() {
        for (int code : new int[]{408, 500, 502, 503, 504, 529}) {
            assertTrue(DecisionProtocol.isBusy(code));
            assertFalse(DecisionProtocol.isForAll(code));
        }
        for (int code : new int[]{401, 402, 403, 404, 429}) {
            assertTrue(DecisionProtocol.isForAll(code));
        }
        assertFalse(DecisionProtocol.isBusy(401));
        assertFalse(DecisionProtocol.isForAll(400));
    }
}
