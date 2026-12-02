package com.orbit.assistant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@RunWith(RobolectricTestRunner.class)
public final class OpenAiCompatibleTest {
    private static final String ID = Prefs.PROVIDER_OPENAI_COMPATIBLE;
    private static final String BASE_URL = "https://example.com/v1";
    private static final String SECRET = "fixture-token-never-sent";
    private static final String MODELS = "{\"data\":[{\"id\":\"gpt-6-luna\"},{\"id\":\"b-vision\"}]}";
    private Context context;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Prefs.get(context).edit().clear().commit();
        OrbitModelCatalog.clearDynamicForTest();
        TestKeystore.install();
    }

    @After public void tearDown() {
        TestKeystore.uninstall();
        OrbitModelCatalog.clearDynamicForTest();
    }

    @Test public void setupNormalizesHttpsAndRejectsCredentialsInTheUrl() {
        assertEquals(ID, Prefs.normalizeProvider(ID));
        assertEquals("https://example.com/v1", Prefs.normalizeOpenAiCompatibleBaseUrl(
                "  https://example.com/v1///  "));
        assertEquals("https://100.64.0.1:8443/v1",
                Prefs.normalizeOpenAiCompatibleBaseUrl("https://100.64.0.1:8443/v1/"));
        for (String invalid : List.of("http://example.com/v1", "https://", "https://user@example.com/v1",
                "https://example.com/v1?api_key=abc", "https://example.com/v1#fragment")) {
            assertEquals(invalid, "", Prefs.normalizeOpenAiCompatibleBaseUrl(invalid));
            assertFalse(SecureStore.saveOpenAiCompatibleConnection(context, invalid, SECRET));
        }
    }

    @Test public void readyNeedsBothFieldsAndTheKeyStaysInItsOwnAlias() throws Exception {
        AiProvider provider = AiProviders.byId(ID);
        assertEquals(AiProvider.Status.NEEDS_SETUP, provider.status(context));
        Prefs.get(context).edit().putString(Prefs.OPENAI_COMPATIBLE_BASE_URL, BASE_URL).commit();
        assertEquals(AiProvider.Status.NEEDS_SETUP, provider.status(context));
        assertFalse(SecureStore.saveOpenAiCompatibleConnection(context, BASE_URL, " "));
        assertTrue(SecureStore.saveOpenAiCompatibleConnection(context, BASE_URL + "/", SECRET));
        assertEquals(AiProvider.Status.READY, provider.status(context));
        assertEquals(BASE_URL, Prefs.openAiCompatibleBaseUrl(context));
        assertEquals(SECRET, SecureStore.openAiCompatibleConnection(context).key);
        assertTrue(TestKeystore.KEYS.containsKey("orbit_openai_compatible_key_v1"));
        assertEquals("", SecureStore.loadAnthropicKey(context));
        assertEquals("", SecureStore.loadXaiKey(context));
        assertEquals("", SecureStore.loadOpenRouterKey(context));
        assertEquals("", SecureStore.loadRelayToken(context));
        assertNull(SecureStore.loadChatGptTokens(context));
        assertFalse(Prefs.get(context).getAll().toString().contains(SECRET));
        String backup = Prefs.backupSnapshot(context).toString();
        assertFalse(backup.contains("openai_compatible_key"));
        assertFalse(backup.contains(SECRET));
        assertFalse(ResponseDetails.sentWith(selection(AiStrength.LOW)).toJson().toString().contains(SECRET));
        SecureStore.clearOpenAiCompatibleKey(context);
        assertEquals(AiProvider.Status.NEEDS_SETUP, provider.status(context));
        assertNull(SecureStore.openAiCompatibleConnection(context));
    }

    @Test public void requestUsesResponsesInputsAndBearerOnly() throws Exception {
        assertTrue(SecureStore.saveOpenAiCompatibleConnection(context, BASE_URL + "/", SECRET));
        SecureStore.OpenAiCompatibleConnection connection = SecureStore.openAiCompatibleConnection(context);
        HttpURLConnection http = OpenAiCompatibleClient.open(connection,
                OpenAiCompatibleClient.RESPONSES_PATH, "text/event-stream");
        assertEquals(BASE_URL + "/responses", http.getURL().toString());
        assertFalse(http.getInstanceFollowRedirects());
        assertEquals("text/event-stream", http.getRequestProperty("Accept"));
        HttpURLConnection catalog = OpenAiCompatibleClient.open(connection,
                OpenAiCompatibleClient.MODELS_PATH, "application/json");
        assertEquals(BASE_URL + "/models", catalog.getURL().toString());
        assertFalse(catalog.getInstanceFollowRedirects());

        HttpURLConnection headers = new HttpURLConnection(new URL(BASE_URL)) {
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
        };
        OpenAiCompatibleClient.configure(headers, SECRET, "text/event-stream");
        assertEquals("Bearer " + SECRET, headers.getRequestProperty("Authorization"));
        assertNull(headers.getRequestProperty("ChatGPT-Account-ID"));
        assertNull(headers.getRequestProperty("Originator"));
        assertNull(headers.getRequestProperty("session_id"));

        installModels();
        Bitmap image = Bitmap.createBitmap(6, 6, Bitmap.Config.ARGB_8888);
        AiRequest turn = AiRequest.builder().prompt("Compare these").selection(selection(AiStrength.HIGH))
                .images(List.of(image, image)).explicitAttachment(true).build();
        JSONObject request = OpenAiCompatibleClient.requestBody(context, turn, true, false, false, null);
        assertEquals("gpt-6-luna", request.getString("model"));
        assertTrue(request.getBoolean("stream"));
        assertFalse(request.getBoolean("store"));
        assertFalse(request.has("messages"));
        assertFalse(request.has("tools"));
        assertTrue(request.getString("instructions").contains("SET_TIMER"));
        assertEquals("high", request.getJSONObject("reasoning").getString("effort"));
        assertEquals("auto", request.getJSONObject("reasoning").getString("summary"));
        assertEquals(3, request.getJSONArray("input").getJSONObject(0).getJSONArray("content").length());

        JSONObject omit = body("Reply with OK.", AiStrength.NONE, false, false, false);
        assertFalse(omit.has("reasoning"));
        JSONObject plan = ResponsesProtocol.completionBody(ResponsesProtocol.PLANNING_SYSTEM,
                "Set a timer", selection(AiStrength.LOW));
        assertEquals(1, plan.getJSONArray("input").length());
        assertEquals("low", plan.getJSONObject("reasoning").getString("effort"));
        assertFalse(plan.has("tools"));
    }

    @Test public void streamsAnswerTextFiltersActionsAndHidesRawReasoning() throws Exception {
        String raw = "{\"text\":\"Set the timer?\",\"actions\":["
                + "{\"type\":\"SET_TIMER\",\"params\":{\"seconds\":60},\"requiresConfirmation\":true},"
                + "{\"type\":\"UNKNOWN\",\"params\":{}}]}";
        String events = event("response.reasoning_text.delta", "delta", "private reasoning")
                + event("response.output_text.delta", "delta", raw.substring(0, 18))
                + event("response.output_text.delta", "delta", raw.substring(18))
                + event("response.output_text.done", "text", raw);
        List<String> deltas = new ArrayList<>();
        ResponsesProtocol.SseResult stream = ResponsesProtocol.readSse(
                new ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8)),
                new AssistantClient.Callback() {
                    @Override public void onDelta(String text) { deltas.add(text); }
                    @Override public void onSuccess(AssistantReply reply) {}
                    @Override public void onError(String message) {}
                }, true, true, () -> false, "Request failed");
        assertFalse(stream.sawReasoningSummary);
        assertEquals("Set the timer?", deltas.get(deltas.size() - 1));
        AssistantReply reply = ChatGptClient.parseReply(stream.output, false, stream.sourceUrl);
        assertEquals("Set the timer?", reply.text);
        assertEquals(1, reply.actions.size());
        assertEquals("SET_TIMER", reply.actions.get(0).type);
        assertTrue(reply.actions.get(0).requiresConfirmation);
    }

    @Test public void plainTextStreamsWhenTheEndpointDoesNotUseTheActionEnvelope() throws Exception {
        String events = event("response.output_text.delta", "delta", "One ")
                + event("response.output_text.delta", "delta", "sentence.");
        List<String> deltas = new ArrayList<>();
        ResponsesProtocol.SseResult stream = ResponsesProtocol.readSse(
                new ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8)),
                new AssistantClient.Callback() {
                    @Override public void onDelta(String text) { deltas.add(text); }
                    @Override public void onSuccess(AssistantReply reply) {}
                    @Override public void onError(String message) {}
                }, false, true, () -> false, "Request failed");
        assertEquals(List.of("One", "One sentence."), deltas);
        AssistantReply reply = ChatGptClient.parseReply(stream.output, false, stream.sourceUrl);
        assertEquals("One sentence.", reply.text);
        assertTrue(reply.actions.isEmpty());
    }

    @Test public void parseAndCacheModelsWithoutGuessingCapabilities() throws Exception {
        String raw = "{\"data\":[{\"id\":\"gpt-6-luna\"},{\"id\":\"b-vision\"},"
                + "{\"id\":\"gpt-6-luna\"},{\"id\":null},{\"id\":12},{\"id\":\"a|b\"}]}";
        List<AiModelSpec> parsed = ProviderCatalogRepository.parseOpenAiCompatible(raw);
        assertEquals(List.of("b-vision", "gpt-6-luna"),
                parsed.stream().map(model -> model.id).collect(Collectors.toList()));
        assertEquals(0, parsed.get(0).contextWindowTokens);
        assertFalse(parsed.get(0).vision);
        assertEquals(List.of(AiStrength.NONE, AiStrength.LOW, AiStrength.MEDIUM, AiStrength.HIGH),
                parsed.get(0).strengths);
        assertEquals(AiStrength.NONE, parsed.get(0).defaultStrength);

        assertTrue(SecureStore.saveOpenAiCompatibleConnection(context, BASE_URL, SECRET));
        assertTrue(ProviderCatalogRepository.saveOpenAiCompatibleCatalog(context, BASE_URL, parsed));
        assertFalse(ProviderCatalogRepository.saveOpenAiCompatibleCatalog(context, BASE_URL, parsed));
        assertThrows(Exception.class, () -> ProviderCatalogRepository.saveOpenAiCompatibleCatalog(
                context, BASE_URL, ProviderCatalogRepository.parseOpenAiCompatible("{\"data\":[]}")));
        OrbitModelCatalog.clearDynamicForTest();
        assertEquals(selection(AiStrength.MEDIUM), AiSelections.resolve(selection(AiStrength.MEDIUM)));
        ProviderCatalogRepository.loadCached(context);
        assertNotNull(OrbitModelCatalog.spec(ID, "gpt-6-luna"));
        AiSelections.setGlobalDefault(context, selection(AiStrength.MEDIUM));
        assertEquals(selection(AiStrength.MEDIUM), ModelLibraryStore.providerDefault(context, ID));

        List<AiModelSpec> changed = ProviderCatalogRepository.parseOpenAiCompatible(
                "{\"data\":[{\"id\":\"gpt-6-luna\"}]}");
        assertTrue(ProviderCatalogRepository.saveOpenAiCompatibleCatalog(context, BASE_URL, changed));
        assertFalse(OrbitModelCatalog.spec(ID, "b-vision").selectable());
        assertTrue(SecureStore.saveOpenAiCompatibleConnection(context, "https://elsewhere.example/v1", SECRET));
        ProviderCatalogRepository.loadCached(context);
        assertTrue(OrbitModelCatalog.modelsFor(ID).isEmpty());
        assertFalse(AiProviders.byId(ID).selectable(context));
    }

    @Test public void liveProbePayloadsUseTheProductionBuilder() throws Exception {
        installModels();
        JSONObject reasoning = body("Find the smallest positive integer that has exactly 36 divisors. "
                        + "Explain how you ruled out every smaller candidate.",
                AiStrength.MEDIUM, true, false, false);
        JSONObject search = body("Use hosted web search to find the current IANA example domains page. Cite it.",
                AiStrength.LOW, true, true, true);
        assertEquals("web_search", search.getJSONArray("tools").getJSONObject(0).getString("type"));
        assertEquals("medium", reasoning.getJSONObject("reasoning").getString("effort"));
        JSONObject action = body("Set a timer for 59 seconds named Probe.",
                AiStrength.NONE, false, true, false);
        assertEquals("auto", action.getString("tool_choice"));
        JSONObject planning = ResponsesProtocol.completionBody(ResponsesProtocol.PLANNING_SYSTEM,
                "Return a JSON object with the key name and value Probe. Use exactly this schema.",
                selection(AiStrength.NONE));
        String output = System.getenv("ORBIT_RESPONSES_PROBE_DIR");
        if (output != null) {
            writeProbe(output, "reasoning", reasoning);
            writeProbe(output, "search", search);
            writeProbe(output, "action", action);
            writeProbe(output, "planning", planning);
        }
    }

    private static void writeProbe(String directory, String name, JSONObject body) throws Exception {
        Files.write(Path.of(directory, name + ".json"), body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private JSONObject body(String prompt, AiStrength strength, boolean summary,
                            boolean search, boolean force) throws Exception {
        AiRequest request = AiRequest.builder().prompt(prompt).selection(selection(strength)).build();
        return OpenAiCompatibleClient.requestBody(context, request, summary, search, force, null);
    }

    private static void installModels() throws Exception {
        OrbitModelCatalog.installDynamic(ID, ProviderCatalogRepository.parseOpenAiCompatible(MODELS));
    }

    private static AiSelection selection(AiStrength strength) {
        return AiSelection.of(ID, "gpt-6-luna", strength);
    }

    private static String event(String type, String field, String value) throws Exception {
        return "data: " + new JSONObject().put("type", type).put(field, value) + "\n\n";
    }
}
