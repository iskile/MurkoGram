package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import kotlin.Unit;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okio.Buffer;
import okio.ByteString;
import tw.nekomimi.nekogram.summary.ChatGptProtocol.Account;
import tw.nekomimi.nekogram.summary.ChatGptProtocol.ApiException;
import tw.nekomimi.nekogram.summary.ChatGptProtocol.Attempt;
import tw.nekomimi.nekogram.summary.ChatGptProtocol.Model;
import tw.nekomimi.nekogram.summary.ChatGptProtocol.Tokens;

public class ChatGptProtocolTest {

    private static final ChatGptProtocol PROTOCOL = ChatGptProtocol.INSTANCE;
    private static final String HOST_ID = "urn:uuid:123e4567-e89b-42d3-a456-426614174000";
    private static final String REDIRECT = "http://127.0.0.1:43210/auth/callback";
    private static final String SCOPE = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct";
    private static final long NOW = 1800000000000L;

    private static KeyPair keys;

    private interface Act {
        void run() throws Exception;
    }

    @BeforeClass
    public static void createKeys() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
    }

    private static IOException error(Act act) {
        try {
            act.run();
        } catch (IOException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        fail("expected an error");
        return null;
    }

    private static String base64(byte[] bytes) {
        return ByteString.of(bytes).base64Url().replace("=", "");
    }

    private static String keySet(KeyPair pair) throws Exception {
        var key = (RSAPublicKey) pair.getPublic();
        var other = new JSONObject().put("kty", "EC").put("kid", "k1").put("crv", "P-256");
        return new JSONObject().put("keys", new JSONArray().put(other).put(new JSONObject().put("kty", "RSA").put("kid", "k1").put("alg", "RS256")
                .put("n", base64(key.getModulus().toByteArray())).put("e", base64(key.getPublicExponent().toByteArray())))).toString();
    }

    private static String sign(JSONObject header, JSONObject claims) throws Exception {
        var text = base64(header.toString().getBytes("UTF-8")) + "." + base64(claims.toString().getBytes("UTF-8"));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keys.getPrivate());
        signature.update(text.getBytes("UTF-8"));
        return text + "." + base64(signature.sign());
    }

    private static JSONObject claims(Attempt attempt) throws Exception {
        return new JSONObject().put("iss", "https://auth.openai.com").put("aud", new JSONArray().put("oaiapp_1")).put("sub", "user-1").put("email", "me@example.com")
                .put("nonce", attempt.getUrl(REDIRECT).queryParameter("nonce")).put("exp", NOW / 1000 + 3600);
    }

    private static final JSONObject HEADER = new JSONObject(Map.of("alg", "RS256", "kid", "k1"));

    private static Account read(Attempt attempt, String idToken, String scope, String keySet) throws Exception {
        var body = new JSONObject().put("access_token", "at").put("refresh_token", "rt").put("id_token", idToken).put("expires_in", 3600).put("scope", scope).toString();
        return attempt.readAccount(new ChatGptProtocol.Grant("oaiapp_1", "c"), PROTOCOL.parseTokens(200, body, NOW), keySet, NOW);
    }

    private static Map<String, String> form(Request request) {
        var body = (FormBody) request.body();
        var fields = new HashMap<String, String>();
        for (int i = 0; i < body.size(); i++) {
            fields.put(body.name(i), body.value(i));
        }
        return fields;
    }

    private static HttpUrl callback(String query) {
        return HttpUrl.parse(REDIRECT + "?" + query);
    }

    private static Account known() {
        return new Account("oaiapp_1", "user-1", "me@example.com", null, false);
    }

    // --- sign-in ---

    @Test
    public void firstSignInRegistersTheApp() {
        var attempt = new Attempt(HOST_ID, "Nekogram", null);
        var url = attempt.getUrl(REDIRECT);
        assertEquals("https://auth.openai.com/api/accounts/authorize", url.newBuilder().query(null).build().toString());
        assertEquals("dynamic_agent_client", url.queryParameter("client_id"));
        assertEquals("Nekogram", url.queryParameter("agent_name_hint"));
        assertEquals(HOST_ID, url.queryParameter("ext_agent_host_id"));
        assertEquals("code", url.queryParameter("response_type"));
        assertEquals(REDIRECT, url.queryParameter("redirect_uri"));
        assertEquals(SCOPE, url.queryParameter("scope"));
        assertEquals("https://api.openai.com/v1", url.queryParameter("resource"));
        assertEquals("S256", url.queryParameter("code_challenge_method"));
        assertNull(url.queryParameter("login_hint"));
        assertEquals(attempt.state, url.queryParameter("state"));

        var request = attempt.buildTokenRequest(new ChatGptProtocol.Grant("oaiapp_1", "the-code"), REDIRECT);
        assertEquals("https://auth.openai.com/api/accounts/oauth/token", request.url().toString());
        var form = form(request);
        assertEquals("authorization_code", form.get("grant_type"));
        assertEquals("oaiapp_1", form.get("client_id"));
        assertEquals("the-code", form.get("code"));
        assertEquals(REDIRECT, form.get("redirect_uri"));
        assertEquals("https://api.openai.com/v1", form.get("resource"));
        var verifier = form.get("code_verifier");
        assertTrue(verifier, verifier.matches("[A-Za-z0-9_-]{43}"));
        assertEquals(ByteString.encodeUtf8(verifier).sha256().base64Url().replace("=", ""), url.queryParameter("code_challenge"));

        // nothing is used twice
        var next = new Attempt(HOST_ID, "Nekogram", null).getUrl(REDIRECT);
        for (var name : new String[]{"state", "nonce", "code_challenge"}) {
            assertNotEquals(name, url.queryParameter(name), next.queryParameter(name));
        }
    }

    @Test
    public void nextSignInUsesTheIssuedClient() {
        var url = new Attempt(HOST_ID, "Nekogram", known()).getUrl(REDIRECT);
        assertEquals("oaiapp_1", url.queryParameter("client_id"));
        assertEquals("me@example.com", url.queryParameter("login_hint"));
        assertNull(url.queryParameter("agent_name_hint"));
        assertNull(new Attempt(HOST_ID, "Nekogram", new Account("oaiapp_1", "user-1", "", null, false)).getUrl(REDIRECT).queryParameter("login_hint"));
    }

    @Test
    public void callbackMustBringTheIssuedClient() throws Exception {
        var first = new Attempt(HOST_ID, "Nekogram", null);
        var grant = first.readCallback(callback("code=c&state=s&client_id=oaiapp_1"));
        assertEquals("oaiapp_1", grant.clientId);
        assertEquals("c", grant.code);
        for (var query : new String[]{"code=c", "client_id=oaiapp_1", "code=&client_id=oaiapp_1", "code=c&client_id=", "code=c&client_id=dynamic_agent_client"}) {
            error(() -> first.readCallback(callback(query)));
        }
        var again = new Attempt(HOST_ID, "Nekogram", known());
        assertEquals("oaiapp_1", again.readCallback(callback("code=c")).clientId);
        error(() -> again.readCallback(callback("code=c&client_id=oaiapp_2")));

        var denied = (ApiException) error(() -> first.readCallback(callback("error=access_denied&error_description=No%20way")));
        assertEquals("access_denied", denied.code);
        assertEquals("No way", denied.getMessage());
    }

    @Test
    public void accountIsReadFromTheSignedToken() throws Exception {
        var attempt = new Attempt(HOST_ID, "Nekogram", null);
        var account = read(attempt, sign(HEADER, claims(attempt)), SCOPE, keySet(keys));
        assertEquals("oaiapp_1", account.clientId);
        assertEquals("user-1", account.subject);
        assertEquals("me@example.com", account.email);
        assertEquals("at", account.tokens.access);
        assertEquals("rt", account.tokens.refresh);
        assertEquals(NOW + 3600_000, account.tokens.expiresAt);

        assertEquals("", read(attempt, sign(HEADER, claims(attempt).put("email", JSONObject.NULL)), SCOPE, keySet(keys)).email);
        // the audience may be a plain string
        read(attempt, sign(HEADER, claims(attempt).put("aud", "oaiapp_1")), SCOPE, keySet(keys));
        // a phone with a wrong clock
        read(attempt, sign(HEADER, claims(attempt).put("exp", NOW / 1000 - 3600)), SCOPE, keySet(keys));
    }

    @Test
    public void foreignTokensAreRefused() throws Exception {
        var attempt = new Attempt(HOST_ID, "Nekogram", null);
        var good = keySet(keys);
        var bad = List.of(
                claims(attempt).put("iss", "https://example.com"),
                claims(attempt).put("aud", "oaiapp_2"),
                claims(attempt).put("aud", new JSONArray(Arrays.asList("oaiapp_1", "oaiapp_2"))),
                claims(attempt).put("nonce", "old"),
                claims(attempt).put("sub", ""),
                claims(attempt).put("exp", NOW / 1000 - 3 * 24 * 3600));
        for (var claims : bad) {
            var token = sign(HEADER, claims);
            assertEquals(claims.toString(), "The identity of the ChatGPT account is not confirmed", error(() -> read(attempt, token, SCOPE, good)).getMessage());
        }
        var token = sign(HEADER, claims(attempt));
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var otherKeys = keySet(generator.generateKeyPair());
        error(() -> read(attempt, token, SCOPE, otherKeys));
        error(() -> read(attempt, token, SCOPE, "{\"keys\":[]}"));
        error(() -> read(attempt, token, SCOPE, "<html>"));
        var parts = token.split("\\.");
        var none = base64("{\"alg\":\"none\",\"kid\":\"k1\"}".getBytes("UTF-8"));
        var changed = base64(claims(attempt).put("sub", "user-2").toString().getBytes("UTF-8"));
        for (var forged : new String[]{"", "a.b", none + "." + parts[1] + ".", none + "." + parts[1] + "." + parts[2], parts[0] + "." + changed + "." + parts[2],
                parts[0] + "." + parts[1] + ".", parts[0] + "." + parts[1] + ".\u00e9"}) {
            error(() -> read(attempt, forged, SCOPE, good));
        }
    }

    @Test
    public void theSameUserAndThePlanAreRequired() throws Exception {
        var again = new Attempt(HOST_ID, "Nekogram", new Account("oaiapp_1", "user-2", "other@example.com", null, false));
        assertEquals("Another ChatGPT account has signed in", error(() -> read(again, sign(HEADER, claims(again)), SCOPE, keySet(keys))).getMessage());
        // the client of an unfinished attempt belongs to nobody yet
        var unfinished = new Attempt(HOST_ID, "Nekogram", new Account("oaiapp_1", "", "", null, false));
        assertEquals("user-1", read(unfinished, sign(HEADER, claims(unfinished)), SCOPE, keySet(keys)).subject);

        // the user has switched the plan off: there is no refresh token then
        var first = new Attempt(HOST_ID, "Nekogram", null);
        var body = new JSONObject().put("access_token", "at").put("id_token", sign(HEADER, claims(first))).put("expires_in", 3600).put("scope", "openid profile email").toString();
        var account = first.readAccount(new ChatGptProtocol.Grant("oaiapp_1", "c"), PROTOCOL.parseTokens(200, body, NOW), keySet(keys), NOW);
        assertEquals("me@example.com", account.email);
        assertNull(account.tokens);
        assertTrue(account.needsConsent);
        assertNull(read(first, sign(HEADER, claims(first)), "openid email", keySet(keys)).tokens);
        // ChatGPT asks again only when it is told to
        assertEquals("consent", new Attempt(HOST_ID, "Nekogram", account).getUrl(REDIRECT).queryParameter("prompt"));
        assertNull(new Attempt(HOST_ID, "Nekogram", known()).getUrl(REDIRECT).queryParameter("prompt"));
        assertNull(first.getUrl(REDIRECT).queryParameter("prompt"));
    }

    // --- tokens ---

    @Test
    public void tokensAreRefreshedAndRevoked() throws Exception {
        var tokens = new Tokens("at", "rt", NOW);
        var account = known().with(tokens, false);
        var refresh = PROTOCOL.buildRefreshRequest(account, tokens);
        assertEquals("https://auth.openai.com/api/accounts/oauth/token", refresh.url().toString());
        assertEquals(Map.of("grant_type", "refresh_token", "client_id", "oaiapp_1", "refresh_token", "rt", "resource", "https://api.openai.com/v1"), form(refresh));
        var revoke = PROTOCOL.buildRevokeRequest("oaiapp_1", tokens);
        assertEquals("https://auth.openai.com/api/accounts/oauth/revoke", revoke.url().toString());
        assertEquals(Map.of("token", "rt", "token_type_hint", "refresh_token", "client_id", "oaiapp_1"), form(revoke));

        // a refresh may bring no scopes and no ID token
        var next = PROTOCOL.parseTokens(200, "{\"access_token\":\"a2\",\"refresh_token\":\"r2\",\"expires_in\":10}", NOW);
        assertTrue(next.hasPlan);
        assertEquals("r2", next.tokens.refresh);
        assertEquals(NOW + 10_000, next.tokens.expiresAt);
        // the replacement is kept also when the plan is not allowed any more
        next = PROTOCOL.parseTokens(200, "{\"access_token\":\"a3\",\"refresh_token\":\"r3\",\"expires_in\":10,\"scope\":\"openid\"}", NOW);
        assertFalse(next.hasPlan);
        assertEquals("r3", next.tokens.refresh);
        for (var body : new String[]{"", "[]", "{}", "{\"access_token\":\"a\",\"expires_in\":10}", "{\"access_token\":\"a\\nb\",\"refresh_token\":\"r\",\"expires_in\":10}",
                "{\"access_token\":\"a\",\"refresh_token\":\"r\"}"}) {
            assertEquals("Unexpected answer to the sign-in", error(() -> PROTOCOL.parseTokens(200, body, NOW)).getMessage());
        }
    }

    @Test
    public void onlyDeadTokensSignOut() {
        for (var body : new String[]{"{\"error\":\"invalid_grant\"}", "{\"error\":{\"code\":\"refresh_token_reused\",\"message\":\"Used\"}}", "{\"error\":\"token_expired\",\"error_description\":\"Old\"}"}) {
            assertTrue(body, ((ApiException) error(() -> PROTOCOL.parseTokens(400, body, NOW))).isSignedOut());
        }
        for (var body : new String[]{"", "<html>502</html>", "{\"error\":\"server_error\"}", "{\"error\":{\"message\":\"Slow down\"}}"}) {
            assertFalse(body, ((ApiException) error(() -> PROTOCOL.parseTokens(503, body, NOW))).isSignedOut());
        }
    }

    @Test
    public void accountIsStored() {
        var account = Account.Companion.fromJson(known().with(new Tokens("a", "r", NOW), true).toJson());
        assertEquals("oaiapp_1", account.clientId);
        assertEquals("user-1", account.subject);
        assertEquals("me@example.com", account.email);
        assertEquals("a", account.tokens.access);
        assertEquals("r", account.tokens.refresh);
        assertEquals(NOW, account.tokens.expiresAt);
        assertTrue(account.needsConsent);
        var signedOut = Account.Companion.fromJson(account.with(null, false).toJson());
        assertFalse(signedOut.needsConsent);
        assertNull(signedOut.tokens);
        assertEquals("oaiapp_1", signedOut.clientId);
        assertNull(Account.Companion.fromJson("{}"));
        assertNull(Account.Companion.fromJson(""));
    }

    // --- models ---

    @Test
    public void modelsAreThoseOfTheAccount() throws Exception {
        var request = PROTOCOL.buildModelsRequest("at");
        assertEquals("https://api.openai.com/v1/models", request.url().toString());
        assertEquals("Bearer at", request.header("Authorization"));
        var body = "{\"models\":[{\"slug\":\"gpt-6.1-sol\",\"display_name\":\"GPT-6.1 Sol\",\"visibility\":\"list\",\"supported_in_api\":true,\"context_window\":400000},"
                + "{\"slug\":\"hidden\",\"visibility\":\"hide\"},{\"slug\":\"old\",\"visibility\":\"list\",\"supported_in_api\":false},{\"visibility\":\"list\"},"
                + "{\"slug\":\"gpt-6.1-terra\",\"visibility\":\"list\"}]}";
        var models = PROTOCOL.parseModels(200, body);
        assertEquals(2, models.size());
        assertEquals("GPT-6.1 Sol", models.get(0).title);
        assertEquals(400000, models.get(0).context);
        assertEquals("gpt-6.1-terra", models.get(1).title);
        assertEquals(0, models.get(1).context);

        var saved = PROTOCOL.fromCache(PROTOCOL.toCache(models));
        assertEquals(2, saved.size());
        assertEquals("GPT-6.1 Sol", saved.get(0).title);
        assertEquals(400000, saved.get(0).context);
        assertTrue(PROTOCOL.fromCache("").isEmpty());

        assertEquals("ChatGPT offers no models to this account", error(() -> PROTOCOL.parseModels(200, "{\"models\":[]}")).getMessage());
        assertEquals("HTTP 401: Expired", error(() -> PROTOCOL.parseModels(401, "{\"detail\":\"Expired\"}")).getMessage());
    }

    @Test
    public void defaultModelIsNotTheMostExpensive() {
        var sol = new Model("gpt-7-sol", "", 0);
        var terra = new Model("gpt-7-terra", "", 0);
        var exact = new Model("gpt-6.1-terra", "", 0);
        assertEquals(exact, PROTOCOL.chooseModel(List.of(sol, terra, exact), "gpt-6.1-terra"));
        assertEquals(terra, PROTOCOL.chooseModel(List.of(sol, terra), "gpt-6.1-terra"));
        assertEquals(sol, PROTOCOL.chooseModel(List.of(sol), "gpt-6.1-terra"));
        assertNull(PROTOCOL.chooseModel(List.of(), "gpt-6.1-terra"));
    }

    // --- questions ---

    private static AiProtocol.Answer answer(String... events) throws IOException {
        var buffer = new Buffer();
        for (var event : events) {
            buffer.writeUtf8("event: x\r\ndata: " + event + "\r\n\r\n");
        }
        return PROTOCOL.readAnswer(buffer);
    }

    private static String delta(String text) throws Exception {
        return new JSONObject().put("type", "response.output_text.delta").put("delta", text).toString();
    }

    @Test
    public void questionHasOnlyWhatThePlanAccepts() throws Exception {
        var request = PROTOCOL.buildRequest("at", "gpt-6.1-terra", "Rules", "Text");
        assertEquals("https://api.openai.com/v1/responses", request.url().toString());
        assertEquals("Bearer at", request.header("Authorization"));
        var buffer = new Buffer();
        request.body().writeTo(buffer);
        var body = new JSONObject(buffer.readUtf8());
        assertEquals(5, body.length());
        assertEquals("gpt-6.1-terra", body.getString("model"));
        assertEquals("Rules", body.getString("instructions"));
        assertFalse(body.getBoolean("store"));
        assertTrue(body.getBoolean("stream"));
        var input = body.getJSONArray("input");
        assertEquals(1, input.length());
        assertEquals("user", input.getJSONObject(0).getString("role"));
        assertEquals("Text", input.getJSONObject(0).getString("content"));
    }

    @Test
    public void searchOfTheWebIsOneMoreField() throws Exception {
        var buffer = new Buffer();
        PROTOCOL.buildRequest("at", "gpt-6.1-terra", "Rules", "Text", List.of(), true).body().writeTo(buffer);
        var body = new JSONObject(buffer.readUtf8());
        assertEquals(6, body.length());
        assertEquals(1, body.getJSONArray("tools").length());
        assertEquals("web_search", body.getJSONArray("tools").getJSONObject(0).getString("type"));
        // no address is loaded because a message or a page asks the model for it
        assertFalse(body.getJSONArray("tools").getJSONObject(0).getBoolean("external_web_access"));
    }

    @Test
    public void citationsLeaveTheSentenceWhole() throws Exception {
        var text = "According to [Reuters](https://r.com/a), prices rose (see [r.com](https://r.com/a)) today. "
                + "Mercury ([wiki](https://en.wikipedia.org/wiki/Mercury_(planet))) is near. ([late.com](https://late.com/9))";
        var events = new java.util.ArrayList<String>();
        events.add(delta(text));
        // more pages than there is room for below the answer: their marks go away all the same
        for (var url : List.of("https://r.com/a", "https://en.wikipedia.org/wiki/Mercury_(planet)", "https://a.com/1", "https://a.com/2", "https://a.com/3",
                "https://a.com/4", "https://a.com/5", "https://a.com/6", "https://late.com/9")) {
            events.add("{\"type\":\"response.output_text.annotation.added\",\"annotation\":{\"type\":\"url_citation\",\"url\":\"" + url + "\",\"title\":\"T\"}}");
        }
        events.add("{\"type\":\"response.completed\",\"response\":{}}");
        var answer = answer(events.toArray(new String[0]));
        assertEquals("According to Reuters, prices rose (see r.com) today. Mercury is near.", answer.getText());
        assertEquals(8, answer.sources.size());
        // a text made to be slow to read is read fast
        var long_ = "[a](http://x".repeat(20000);
        long start = System.nanoTime();
        answer = answer(delta(long_), "{\"type\":\"response.output_text.annotation.added\",\"annotation\":{\"type\":\"url_citation\",\"url\":\"http://x\",\"title\":\"T\"}}",
                "{\"type\":\"response.completed\",\"response\":{}}");
        assertEquals(long_, answer.getText());
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }

    @Test
    public void sourcesOfTheWebComeWithTheAnswer() throws Exception {
        var cited = "{\"type\":\"url_citation\",\"start_index\":17,\"end_index\":60,\"url\":\"https://invoke.ai/docs?utm_source=openai\",\"title\":\"Invoke\\nAI\"}";
        var message = "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"x\",\"annotations\":[" + cited + "]}]}";
        var answer = answer(
                "{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"web_search_call\",\"action\":{\"type\":\"search\",\"queries\":[\"invoke ai\",\"invoke ai\"]}}}",
                "{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"web_search_call\",\"action\":{\"type\":\"open_page\",\"url\":\"https://invoke.ai\"}}}",
                delta("Invoke is a tool. ([invoke.ai](https://invoke.ai/docs?utm_source=openai)) See also [this](https://other.example/a)."),
                "{\"type\":\"response.output_text.annotation.added\",\"annotation\":" + cited + "}",
                "{\"type\":\"response.output_item.done\",\"item\":" + message + "}",
                "{\"type\":\"response.completed\",\"response\":{\"output\":[" + message + "]}}");
        // the page is named below the answer, without the name of the service in its address; a link that the service has not named stays as text
        assertEquals("Invoke is a tool. See also [this](https://other.example/a).", answer.getText());
        assertEquals(1, answer.sources.size());
        assertEquals("https://invoke.ai/docs", answer.sources.get(0).url);
        assertEquals("Invoke AI", answer.sources.get(0).title);
        assertEquals(List.of("invoke ai"), answer.queries);
        // without a search nothing changes
        answer = answer(delta("See [this](https://other.example/a)."), "{\"type\":\"response.completed\",\"response\":{}}");
        assertEquals("See [this](https://other.example/a).", answer.getText());
        assertTrue(answer.sources.isEmpty());
    }

    @Test
    public void answerIsReadFromEvents() throws Exception {
        var answer = answer("{\"type\":\"response.created\"}", delta("• Перша\n"), "not json", delta("• Друга "), "{\"type\":\"response.completed\",\"response\":{}}", delta("ignored"));
        assertEquals("• Перша\n• Друга", answer.getText());
        assertFalse(answer.getCut());
        answer = answer(delta("Half"), "{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}");
        assertEquals("Half", answer.getText());
        assertTrue(answer.getCut());
    }

    @Test
    public void unfinishedAnswerIsAnError() throws Exception {
        var half = delta("Half");
        assertEquals("The answer has stopped before its end", error(() -> answer(half)).getMessage());
        assertEquals("The answer has stopped before its end", error(() -> answer(half, "[DONE]")).getMessage());
        assertEquals("Empty response", error(() -> answer("{\"type\":\"response.completed\"}")).getMessage());
        assertEquals("I can't", error(() -> answer("{\"type\":\"response.refusal.delta\",\"delta\":\"I can't\"}", "{\"type\":\"response.completed\"}")).getMessage());
        assertEquals("The answer is incomplete (content_filter)",
                error(() -> answer(half, "{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"content_filter\"}}}")).getMessage());
    }

    @Test
    public void errorsKeepTheirCode() {
        var limit = (ApiException) error(() -> answer("{\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"subscription_sharing_usage_limit_exceeded\",\"message\":\"Limit\"}}}"));
        assertEquals("subscription_sharing_usage_limit_exceeded", limit.code);
        assertEquals("Limit", limit.getMessage());
        limit = (ApiException) error(() -> answer("{\"type\":\"error\",\"code\":\"subscription_sharing_usage_limit_exceeded\",\"message\":\"Limit\"}"));
        assertEquals("subscription_sharing_usage_limit_exceeded", limit.code);

        // what goes wrong in the middle of an answer can be asked again as after an error of HTTP
        for (var code : new String[]{"rate_limit_exceeded", "slow_down", "server_is_overloaded"}) {
            assertEquals(code, 429, ((ApiException) error(() -> answer("{\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"" + code + "\",\"message\":\"Wait\"}}}"))).getHttpStatus());
        }
        assertEquals(500, ((ApiException) error(() -> answer("{\"type\":\"error\",\"code\":\"server_error\",\"message\":\"Oops\"}"))).getHttpStatus());
        assertEquals(200, limit.getHttpStatus());
        var error = (ApiException) PROTOCOL.apiError(403, "{\"error\":{\"code\":\"subscription_sharing_user_not_eligible\",\"message\":\"No\"}}");
        assertEquals("subscription_sharing_user_not_eligible", error.code);
        assertEquals("HTTP 403: No", error.getMessage());
        error = (ApiException) PROTOCOL.apiError(400, "{\"detail\":\"Unsupported parameter\"}");
        assertEquals("", error.code);
        assertEquals("HTTP 400: Unsupported parameter", error.getMessage());
        assertEquals("subscription_sharing_x", ((ApiException) PROTOCOL.apiError(400, "{\"detail\":{\"code\":\"subscription_sharing_x\",\"message\":\"M\"}}")).code);
        assertEquals(401, ((ApiException) PROTOCOL.apiError(401, "")).status);
        assertTrue(PROTOCOL.apiError(500, "x".repeat(5000)).getMessage().length() < 500);

        var tooLong = (AiProtocol.TooLongException) error(() -> answer("{\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"Your input exceeds the context window of this model.\"}}}"));
        assertEquals("Your input exceeds the context window of this model.", tooLong.getMessage());
        assertFalse(PROTOCOL.apiError(429, "{\"error\":{\"code\":\"subscription_sharing_usage_limit_exceeded\",\"message\":\"The usage limit has been reached\"}}") instanceof AiProtocol.TooLongException);
    }

    // --- the address the browser comes back to ---

    @Test
    public void onlyTheRightCallbackIsTaken() throws Exception {
        var received = new LinkedBlockingQueue<HttpUrl>();
        var client = new OkHttpClient.Builder().followRedirects(false).build();
        try (var server = new ChatGptCallbackServer("the-state", "<p>Поверніться", url -> {
            received.add(url);
            return Unit.INSTANCE;
        })) {
            server.start();
            var uri = server.getRedirectUri();
            assertTrue(uri, uri.matches("http://127\\.0\\.0\\.1:\\d+/auth/callback"));
            int port = HttpUrl.parse(uri).port();
            // a connection the browser opens in advance does not hold the others
            try (var idle = new Socket("127.0.0.1", port)) {
                assertTrue(idle.isConnected());
                for (var url : new String[]{uri, uri + "?state=other&code=c", uri + "?code=c", "http://127.0.0.1:" + port + "/favicon.ico", "http://localhost:" + port + "/auth/callback?state=the-state&code=c"}) {
                    try (var response = client.newCall(new Request.Builder().url(url).build()).execute()) {
                        assertEquals(url, 404, response.code());
                    }
                }
                assertTrue(received.isEmpty());
                var good = new Request.Builder().url(uri + "?state=the-state&code=a%2Bb&client_id=oaiapp_1").build();
                try (var response = client.newCall(good).execute()) {
                    assertEquals(200, response.code());
                    assertEquals("<p>Поверніться", response.body().string());
                    assertEquals("no-store", response.header("Cache-Control"));
                }
                var url = received.poll(5, TimeUnit.SECONDS);
                assertEquals("a+b", url.queryParameter("code"));
                try (var response = client.newCall(good).execute()) {
                    assertEquals(404, response.code());
                }
                assertTrue(received.isEmpty());
            }
        }
    }
}
