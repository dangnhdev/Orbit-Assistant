package com.orbit.assistant;

import android.content.Context;

final class OpenAiCompatibleProvider implements AiProvider {
    static final String NAME = "OpenAI-compatible";
    static final String SETUP_ERROR = "Set up an OpenAI-compatible Base URL and API key in Orbit settings.";
    static final boolean HOSTED_SEARCH = true;

    private static final AiCapabilities CAPABILITIES = AiCapabilities.builder()
            .streaming(true).deviceActions(true).images(true).multipleImages(true)
            .needsCredentials(true).reasoningLevels(true).hostedWebSearch(HOSTED_SEARCH)
            .richWebMedia(HOSTED_SEARCH).routinePlanning(true).reasoningSummaries(true).build();

    @Override public String id() { return Prefs.PROVIDER_OPENAI_COMPATIBLE; }

    @Override public String displayName() { return NAME; }

    @Override public String description() { return "Connect to a Responses API endpoint."; }

    @Override public AiCapabilities capabilities() { return CAPABILITIES; }

    @Override public Status status(Context context) {
        return SecureStore.openAiCompatibleConnection(context) == null ? Status.NEEDS_SETUP : Status.READY;
    }

    @Override public String statusDetail(Context context) {
        if (status(context) == Status.NEEDS_SETUP) return "Base URL and API key required";
        return hasModels() ? "Connected" : "Model list unavailable";
    }

    private boolean hasModels() {
        AiModelSpec model = OrbitModelCatalog.defaultModel(id());
        return model != null && model.selectable();
    }

    @Override public boolean selectable(Context context) {
        if (status(context) != Status.READY) return false;
        ProviderCatalogRepository.loadOpenAiCompatibleCache(context);
        return hasModels();
    }

    @Override public void send(Context context, AiRequest request, AssistantClient.Callback callback) {
        OpenAiCompatibleClient.send(context, request, callback);
    }

    @Override public void plan(Context context, String planningPrompt, AiSelection selection,
                               AssistantClient.PlanCallback callback) {
        OpenAiCompatibleClient.complete(context, ResponsesProtocol.PLANNING_SYSTEM,
                planningPrompt, selection, callback);
    }

    @Override public boolean supportsCompletion(Context context) {
        return selectable(context);
    }

    @Override public void complete(Context context, String instructions, String prompt,
                                   AssistantClient.PlanCallback callback) {
        ProviderCatalogRepository.loadOpenAiCompatibleCache(context);
        AiSelection selection = AiSelections.withProvider(context, null, id());
        OpenAiCompatibleClient.complete(context, instructions, prompt, selection, callback);
    }
}
