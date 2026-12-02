package com.orbit.assistant;

import android.content.Context;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/** Bearer-authenticated transport for the configured Responses API. */
final class OpenAiCompatibleClient {
    private static final ExecutorService EXEC = Executors.newCachedThreadPool();
    static final String MODELS_PATH = "/models";
    static final String RESPONSES_PATH = "/responses";
    private static final String FAILURE = "OpenAI-compatible request failed.";
    static final String KEY_REJECTED = "The saved OpenAI-compatible API key was rejected.";

    private OpenAiCompatibleClient() {}

    static HttpURLConnection open(SecureStore.OpenAiCompatibleConnection connection,
                                  String path, String accept) throws Exception {
        HttpURLConnection http = (HttpURLConnection) new URL(connection.baseUrl + path).openConnection();
        configure(http, connection.key, accept);
        return http;
    }

    static void configure(HttpURLConnection http, String key, String accept) {
        http.setInstanceFollowRedirects(false);
        http.setConnectTimeout(15_000);
        http.setReadTimeout(30_000);
        http.setRequestProperty("Authorization", "Bearer " + key);
        http.setRequestProperty("Accept", accept);
    }

    static JSONObject requestBody(Context c, AiRequest request, boolean askForSummary,
                                  boolean offerSearch, boolean forceSearch, ContextLedger ledger)
            throws Exception {
        Object choice = null;
        if (offerSearch) choice = forceSearch ? new JSONObject().put("type", "web_search") : "auto";
        return ResponsesProtocol.requestBody(c, request.prompt, request.screenText, request.images,
                request.history, request.explicitAttachment, request.notificationContext,
                request.memoryContext, request.trustedTaskContext,
                ChatGptClient.orbitInstructions(c, OpenAiCompatibleProvider.HOSTED_SEARCH, forceSearch),
                ChatGptClient.reasoning(request.selection, askForSummary), choice,
                request.selection.model, request.keptContext, ledger);
    }

    static void send(Context context, AiRequest request, AssistantClient.Callback callback) {
        SecureStore.OpenAiCompatibleConnection connection = SecureStore.openAiCompatibleConnection(context);
        if (connection == null) {
            callback.onError(OpenAiCompatibleProvider.SETUP_ERROR);
            return;
        }
        if (!hasModel(request.selection)) {
            callback.onError("Choose an available OpenAI-compatible model first.");
            return;
        }
        Context app = context.getApplicationContext();
        EXEC.execute(() -> {
            try {
                if (request.cancelled.getAsBoolean()) return;
                boolean search = OpenAiCompatibleProvider.HOSTED_SEARCH
                        && ResponsesProtocol.shouldOfferHostedWebSearch(request.prompt);
                boolean force = search && request.images.isEmpty()
                        && HostedSearchPolicy.visualSearchRequested(app, request.prompt);
                boolean summary = request.thinkingUpdates
                        && request.selection.strength != null && request.selection.strength != AiStrength.NONE;
                JSONObject body = requestBody(app, request, summary, search, force, null);
                ResponsesProtocol.SseResult stream = stream(connection, body, request.thinkingUpdates,
                        request.cancelled, callback, request.selection.model);
                if (request.cancelled.getAsBoolean()) return;
                if (stream.output.trim().isEmpty()) {
                    callback.onError("OpenAI-compatible endpoint returned no assistant text.");
                    return;
                }
                AssistantReply reply = ChatGptClient.parseReply(stream.output, search, stream.sourceUrl);
                callback.onSuccess(reply.withSourceUrls(stream.sourceUrls)
                        .withDetails(ResponseDetails.sentWith(request.selection)));
            } catch (Exception failure) {
                if (!request.cancelled.getAsBoolean()) callback.onError(errorMessage(failure));
            }
        });
    }

    static void complete(Context context, String instructions, String prompt, AiSelection selection,
                         AssistantClient.PlanCallback callback) {
        SecureStore.OpenAiCompatibleConnection connection = SecureStore.openAiCompatibleConnection(context);
        if (connection == null) {
            callback.onError(OpenAiCompatibleProvider.SETUP_ERROR);
            return;
        }
        AiSelection sent = AiSelections.resolve(selection);
        if (!hasModel(sent)) {
            callback.onError("Choose an available OpenAI-compatible model first.");
            return;
        }
        EXEC.execute(() -> {
            try {
                JSONObject body = ResponsesProtocol.completionBody(instructions, prompt, sent);
                ResponsesProtocol.SseResult stream = stream(connection, body, false, () -> false,
                        new AssistantClient.Callback() {
                            @Override public void onSuccess(AssistantReply reply) {}
                            @Override public void onError(String message) {}
                        }, sent.model);
                if (stream.output.trim().isEmpty()) {
                    callback.onError("OpenAI-compatible endpoint returned no completion text.");
                    return;
                }
                callback.onText(stream.output, OpenAiCompatibleProvider.NAME + " · " + sent.model);
            } catch (Exception failure) {
                callback.onError(errorMessage(failure));
            }
        });
    }

    private static boolean hasModel(AiSelection selection) {
        if (!Prefs.PROVIDER_OPENAI_COMPATIBLE.equals(selection.provider)) return false;
        AiModelSpec model = OrbitModelCatalog.spec(selection.provider, selection.model);
        return model != null && model.selectable();
    }

    private static ResponsesProtocol.SseResult stream(SecureStore.OpenAiCompatibleConnection connection,
            JSONObject body, boolean thinkingUpdates, BooleanSupplier cancelled,
            AssistantClient.Callback callback, String model) throws Exception {
        HttpURLConnection http = open(connection, RESPONSES_PATH, "text/event-stream");
        try {
            http.setRequestMethod("POST");
            http.setReadTimeout(180_000);
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            http.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = http.getOutputStream()) { out.write(bytes); }
            int code = http.getResponseCode();
            if (code < 200 || code >= 300) throw new HttpFailure(code);
            if (thinkingUpdates) callback.onThinking(ThinkingUpdate.modelReasoning(model));
            return ResponsesProtocol.readSse(http.getInputStream(), callback,
                    thinkingUpdates, true, cancelled, FAILURE);
        } finally {
            http.disconnect();
        }
    }

    private static String errorMessage(Exception failure) {
        if (!(failure instanceof HttpFailure)) return FAILURE + " Check the connection and try again.";
        int code = ((HttpFailure) failure).code;
        if (code == 401 || code == 403) return KEY_REJECTED;
        if (code == 404) return "OpenAI-compatible model or Responses endpoint unavailable.";
        if (code == 413) return "The OpenAI-compatible request is too large.";
        if (code == 429) return "The OpenAI-compatible rate limit was reached. Try again later.";
        return "OpenAI-compatible endpoint returned HTTP " + code + ".";
    }

    private static final class HttpFailure extends Exception {
        final int code;

        HttpFailure(int code) { this.code = code; }
    }
}
