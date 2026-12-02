package com.orbit.assistant;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.BooleanSupplier;

/** Shared request and event format for Responses API transports. */
final class ResponsesProtocol {
    private ResponsesProtocol() {}

    static final String PLANNING_SYSTEM =
            "You are Orbit's routine planner. You convert a description of a phone routine into a " +
            "routine definition. Reply with a single raw JSON object and nothing else: no prose " +
            "before or after it, no explanation, and no code fence. Use exactly the schema and the " +
            "supported action list given in the user message, and never invent an action type or a " +
            "parameter that is not listed there.";

    static JSONObject completionBody(String instructions, String planningPrompt,
                                     AiSelection selection) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", selection.model);
        body.put("instructions", instructions);
        body.put("store", false);
        body.put("stream", true);
        body.put("parallel_tool_calls", false);
        String effort = selection.effortId();
        if (effort != null && !effort.isEmpty() && !"none".equals(effort)) {
            body.put("reasoning", new JSONObject().put("effort", effort));
        }
        // Only the planning prompt: no history, screen text, screenshot, notifications,
        // memories, or extension secrets. No tools are offered either.
        JSONArray content = new JSONArray().put(new JSONObject()
                .put("type", "input_text").put("text", planningPrompt));
        body.put("input", new JSONArray().put(new JSONObject()
                .put("role", "user").put("content", content)));
        return body;
    }

    /** The quoted-message block a stored user turn carries, or "" for none. */
    static String quoteBlock(AssistantClient.History turn) {
        return turn == null || turn.quote == null || !"user".equalsIgnoreCase(turn.role)
                ? "" : turn.quote.promptBlock();
    }

    static void applyHostedSearch(JSONObject root, Object toolChoice) throws Exception {
        root.put("tools", new JSONArray().put(new JSONObject().put("type", "web_search")));
        root.put("tool_choice", toolChoice);
    }

    /**
     * Assembles the shared Responses chat payload.
     *
     * <p>{@code kept} is what the user kept in this chat: added to the current message, and the
     * earlier turns it fully covers lose their own copy of that text, so it is sent once.
     *
     * <p>{@code ledger}, when given, is told what each piece of the request is as it is placed (see
     * {@link ContextLedger}). That is how the context meter measures the real request rather than
     * an imitation of it. A measuring ledger also stops images being read from disk and encoded,
     * and stops Diagnostics being written; nothing else about the request changes.
     */
    static JSONObject requestBody(Context context, String prompt, String screenText, List<Bitmap> images,
                                  List<AssistantClient.History> history,
                                  boolean explicitAttachment, String notificationContext,
                                  String memoryContext, String trustedTaskContext,
                                  String orbitInstructions, JSONObject reasoning,
                                  Object hostedSearchChoice,
                                  String model, KeptContext.Prepared kept,
                                  ContextLedger ledger) throws Exception {
        if (kept == null) kept = KeptContext.Prepared.NONE;
        boolean measuring = ledger != null && ledger.measureOnly;
        JSONObject root = new JSONObject();
        root.put("model", model);
        String memory = memoryContext == null ? "" : memoryContext.trim();
        String notificationInstruction =
                notificationContext == null || notificationContext.trim().isEmpty()
                        ? ""
                        : "\n\nOrbit has supplied local notification history in the current user message. " +
                          "Use that supplied history to answer the user's notification question. " +
                          "Do not say you cannot access notification history when this context is present.";
        String task = trustedTaskContext == null ? "" : trustedTaskContext.trim();
        String trustedTaskInstruction = task.isEmpty() ? "" :
                "\n\nTrusted Orbit task state derived from the user's direct corrections (not from screen content):\n" + task;
        String requestState = trustedTaskInstruction +
                notificationInstruction +
                " Current local time: " + OffsetDateTime.now() +
                "; timezone: " + TimeZone.getDefault().getID() +
                "; locale: " + java.util.Locale.getDefault().toLanguageTag() +
                "; default reminder app: " + (ReminderDestination.SAMSUNG.equals(
                        ReminderDestination.current(context)) ? "Samsung Reminder" : "Orbit Reminders") + ".";
        root.put("instructions", orbitInstructions +
                (memory.isEmpty() ? "" : "\n\n" + memory) +
                requestState);
        if (ledger != null) {
            ledger.text(ContextLedger.Category.INSTRUCTIONS, orbitInstructions + requestState);
            ledger.text(ContextLedger.Category.MEMORY, memory.isEmpty() ? "" : "\n\n" + memory);
        }
        root.put("store", false);
        root.put("stream", true);
        root.put("parallel_tool_calls", false);
        if (hostedSearchChoice != null) applyHostedSearch(root, hostedSearchChoice);
        if (reasoning != null) root.put("reasoning", reasoning);

        JSONArray input = new JSONArray();
        // What the user is attaching right now, for Diagnostics only. Read from the current turn's
        // own record rather than guessed, and it is Orbit's category name, never a filename.
        String currentAttachmentKind = "none";
        // Orbit's own kind for the current turn's attachment, for the context breakdown.
        String currentKind = "";
        // The earlier message the current turn replies to, read from that turn's own record.
        QuotedMessage currentQuote = null;
        HistoryAttachments.Plan attachments = HistoryAttachments.empty();
        if (history != null) {
            int end = history.size();
            if (end > 0) {
                AssistantClient.History last = history.get(end - 1);
                if (last != null && "user".equalsIgnoreCase(last.role) && prompt != null && prompt.trim().equals(last.content == null ? "" : last.content.trim())) {
                    // The turn being asked right now. Dropped from history because its attachment
                    // travels the current-turn path below; counting it in both places is exactly
                    // the duplication this whole path exists to prevent.
                    if (last.screenAttached) currentAttachmentKind = HistoryAttachments.category(last.attachmentKind);
                    currentKind = last.attachmentKind;
                    currentQuote = last.quote;
                    end--;
                }
            }
            int start = Math.max(0, end - 10);
            if (ledger != null) ledger.olderMessagesNotSent = start;
            List<AssistantClient.History> window = history.subList(start, Math.max(start, end));
            // Bounded by construction: only turns already inside this window are eligible, so the
            // attachment policy can never reach further back than the text history does.
            attachments = HistoryAttachments.plan(window, Prefs.screenshot(context));
            for (int i = 0; i < window.size(); i++) {
                AssistantClient.History h = window.get(i);
                if (h == null || h.content == null || h.content.trim().isEmpty()) continue;
                String role = "assistant".equalsIgnoreCase(h.role) ? "assistant" : "user";
                HistoryAttachments.Turn attachment = "user".equals(role) ? attachments.at(i) : null;
                String metadata = quoteBlock(h)
                        + RenderedResultContext.block(h, i == window.size() - 1);
                String historyText = RenderedResultContext.neutralizeMarkers(
                        safe(h.content, 6000));
                if (ledger != null) {
                    ledger.message();
                    ledger.text(ContextLedger.Category.CONVERSATION, historyText + metadata);
                }
                if (attachment == null) {
                    input.put(new JSONObject().put("role", role)
                            .put("content", historyText + metadata));
                    continue;
                }
                // Text the user kept for the whole chat travels once, in the kept block below, so
                // the turn it came from does not send its own copy as well.
                String attachmentText = !kept.coveredTurns.isEmpty()
                        && kept.coveredTurns.contains(ConversationBranches.fingerprint(h))
                        ? "" : attachment.text;
                String attachmentBlock = HistoryAttachments.wrap(attachment.kind, attachmentText);
                if (ledger != null) {
                    ledger.text(ContextLedger.categoryForKind(h.attachmentKind), attachmentBlock);
                }
                // The attachment is rebuilt onto the turn it was shared with, so the model reads
                // the conversation the way the user remembers having it: the picture is part of
                // the question they asked back then, not part of the one they are asking now.
                JSONArray parts = new JSONArray();
                parts.put(new JSONObject().put("type", "input_text")
                        .put("text", historyText + metadata + attachmentBlock));
                if (measuring) {
                    // Counted, not read: the plan has already established which files exist.
                    ledger.images(attachment.imagePaths.size());
                    input.put(new JSONObject().put("role", role).put("content", parts));
                    continue;
                }
                // Every image that turn still owns, in the order it was shared, on that turn's own
                // message. A file that will not decode is treated exactly like one that is gone:
                // the turn keeps its text and Orbit invents nothing to stand in for the image.
                int imagesSent = 0;
                for (String storedPath : attachment.imagePaths) {
                    Bitmap stored = AttachmentStore.load(storedPath);
                    if (stored == null) continue;
                    parts.put(new JSONObject()
                            .put("type", "input_image")
                            .put("image_url", "data:image/jpeg;base64," + bitmapToBase64(stored)));
                    imagesSent++;
                }
                if (ledger != null) ledger.images(imagesSent);
                input.put(new JSONObject().put("role", role).put("content", parts));
            }
        }
        if (!measuring) {
            DiagnosticStore.recordAttachmentContext(context, currentAttachmentKind,
                    attachments.size(), attachments.images, attachments.kindLabel(),
                    attachments.missingAssets);
        }

        JSONArray currentContent = new JSONArray();
        StringBuilder text = new StringBuilder(prompt == null ? "" : prompt.trim());
        if (currentQuote != null) text.append(currentQuote.promptBlock());
        if (ledger != null) {
            ledger.message();
            ledger.text(ContextLedger.Category.CONVERSATION, text.toString());
        }
        if ((Prefs.screenContext(context) || explicitAttachment) &&
                screenText != null && !screenText.trim().isEmpty()) {
            String tag = explicitAttachment ? "orbit_user_attachment" : "orbit_screen_context";
            String block = "\n\n<" + tag + " untrusted=\"true\">\n"
                    + safe(screenText, explicitAttachment ? 105000 : 18000)
                    + "\n</" + tag + ">";
            text.append(block);
            if (ledger != null) {
                ledger.currentAttachment(block, explicitAttachment
                        ? ContextLedger.categoryForKind(currentKind)
                        : ContextLedger.Category.SCREEN);
            }
        }
        // Notification history must be appended BEFORE input_text is created.
        // Previously input_text captured text.toString() first, so the later
        // notification append never reached ChatGPT even though Orbit had
        // successfully prepared the local notification history.
        if (notificationContext != null && !notificationContext.trim().isEmpty()) {
            String block = "\n\n<orbit_notification_context untrusted=\"true\">\n"
                    + safe(notificationContext, 24000)
                    + "\n</orbit_notification_context>";
            text.append(block);
            if (ledger != null) ledger.text(ContextLedger.Category.NOTIFICATIONS, block);
        }
        // What the user kept for this whole chat, once, after everything this message carries.
        if (!kept.block.isEmpty()) {
            text.append(kept.block);
            if (ledger != null) ledger.text(ContextLedger.Category.KEPT, kept.block);
        }
        currentContent.put(new JSONObject().put("type", "input_text").put("text", text.toString()));
        // Every image the user attached to this message, in their order, inside this one user
        // turn. Not one turn per photo, which would describe a conversation that never happened,
        // and not a stitched composite, which would destroy the thing being compared.
        if (Prefs.screenshot(context) || explicitAttachment) {
            List<Bitmap> current = images == null ? java.util.Collections.emptyList() : images;
            for (Bitmap image : current) {
                if (image == null) continue;
                if (ledger != null) ledger.images(1);
                if (measuring) continue;
                currentContent.put(new JSONObject()
                        .put("type", "input_image")
                        .put("image_url", "data:image/jpeg;base64," + bitmapToBase64(image)));
            }
        }
        input.put(new JSONObject().put("role", "user").put("content", currentContent));
        root.put("input", input);
        return root;
    }

    static final class SseResult {
        final String output;
        final String sourceUrl;
        /**
         * Every page this stream's hosted search reported consulting, first seen first.
         *
         * <p>Orbit already read one URL out of these events, to put a source chip under the answer.
         * That was enough while a source was one line of attribution and is not enough for a
         * picture, which has to belong to a page the answer actually used. So the whole list is
         * collected rather than the first match, and it is collected from the events themselves -
         * never from the answer's prose, and never from a field this build has not seen.
         */
        final java.util.List<String> sourceUrls;
        /** True if the backend actually published a user-facing reasoning summary on this stream. */
        final boolean sawReasoningSummary;
        /**
         * The shape this stream arrived in, for Diagnostics. Names and counts only.
         *
         * <p>Carried out of the reader rather than written from inside it, because the reader has
         * no Context and must not acquire one: it is on the response path and everything it touches
         * has to stay cheap and failure-proof.
         */
        final HostedSearchSchemaTrace.Snapshot schema;
        SseResult(String output, String sourceUrl, java.util.List<String> sourceUrls,
                  boolean sawReasoningSummary, HostedSearchSchemaTrace.Snapshot schema) {
            this.output = output == null ? "" : output;
            this.sourceUrl = sourceUrl == null ? "" : sourceUrl;
            this.sourceUrls = sourceUrls == null
                    ? java.util.Collections.emptyList()
                    : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(sourceUrls));
            this.sawReasoningSummary = sawReasoningSummary;
            this.schema = schema == null ? new HostedSearchSchemaTrace.Snapshot() : schema;
        }
    }

    /**
     * The only event families Orbit will ever turn into visible thinking text.
     *
     * <p>{@code response.reasoning_summary_*} carries the summary the backend produces <em>for
     * display</em> in answer to {@code reasoning.summary}. That is a different thing from the
     * model's own reasoning: {@code response.reasoning_text.*} and the {@code encrypted_content}
     * on a reasoning item are hidden chain-of-thought, and Orbit reads neither, here or anywhere
     * else in the app. The match below is anchored to {@code _summary_} on purpose, so a future
     * event name cannot quietly widen what Orbit is willing to show.
     */
    private static final String SUMMARY_TEXT_PREFIX = "response.reasoning_summary_text.";
    private static final String SUMMARY_PART_ADDED = "response.reasoning_summary_part.added";

    static SseResult readSse(InputStream in, AssistantClient.Callback cb,
                             boolean thinkingUpdates, boolean streamPlainText,
                             BooleanSupplier cancelled, String fallbackError) throws Exception {
        return readSse(in, cb, thinkingUpdates, streamPlainText, cancelled, fallbackError, false);
    }

    private static final String INCOMPLETE_RESPONSE =
            "The OpenAI-compatible response ended before it was complete.";

    static final class StreamFailure extends Exception {
        StreamFailure(String message) { super(message); }
    }

    static SseResult readCompatibleSse(InputStream in, AssistantClient.Callback cb,
                                       boolean thinkingUpdates, BooleanSupplier cancelled) throws Exception {
        return readSse(in, cb, thinkingUpdates, true, cancelled, "", true);
    }

    private static SseResult readSse(InputStream in, AssistantClient.Callback cb,
                                     boolean thinkingUpdates, boolean streamPlainText,
                                     BooleanSupplier cancelled, String fallbackError,
                                     boolean requireCompletion) throws Exception {
        StringBuilder raw = new StringBuilder();
        String completedFallback = "";
        String discoveredSource = "";
        // Insertion-ordered and de-duplicated: a search tool reports the same page across its
        // in-progress, searching and completed events, and a list of one page written six times is
        // not a list of six sources.
        java.util.LinkedHashSet<String> discoveredSources = new java.util.LinkedHashSet<>();
        HostedSearchSchemaTrace.Snapshot schema = new HostedSearchSchemaTrace.Snapshot();
        String lastVisible = "";
        boolean sawSummary = false;
        boolean completed = false;
        boolean answerStarted = false;
        // Allocated either way; it holds nothing at all until something feeds it.
        ThinkingUpdateStream summary = new ThinkingUpdateStream();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while (!cancelled.getAsBoolean() && (line = r.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                JSONObject event;
                try { event = new JSONObject(data); }
                catch (Exception ignored) { continue; }
                String type = event.optString("type", "");
                // Shape first, then content. The schema of an envelope Orbit fails to understand is
                // exactly the envelope worth describing, so it is described before the parser gets
                // its chance rather than after it succeeds.
                HostedSearchSchemaTrace.observe(schema, event);
                int known = discoveredSources.size();
                collectHostedProvenance(event, discoveredSources);
                if (discoveredSources.size() > known) {
                    int seen = 0;
                    for (String url : discoveredSources) {
                        if (seen++ >= known) HostedSearchSchemaTrace.recognized(schema, url);
                    }
                }
                if ("response.output_text.delta".equals(type)) {
                    raw.append(event.optString("delta", ""));
                    String visible = removeEmDashes(visibleDelta(raw.toString(), streamPlainText));
                    if (!visible.isEmpty() && !visible.equals(lastVisible)) {
                        lastVisible = visible;
                        // The answer has begun. Nothing past this point may emit another status
                        // update: answer delivery wins outright, and a summary that arrives late
                        // must never reappear above text the user is already reading.
                        answerStarted = true;
                        cb.onDelta(visible);
                    }
                } else if ("response.output_text.done".equals(type) && raw.length() == 0) {
                    raw.append(event.optString("text", ""));
                } else if ("response.completed".equals(type)) {
                    completed = true;
                    completedFallback = extractCompletedText(event);
                    if (requireCompletion) break;
                } else if (requireCompletion && "response.incomplete".equals(type)) {
                    throw new StreamFailure(INCOMPLETE_RESPONSE);
                } else if (thinkingUpdates && !answerStarted && SUMMARY_PART_ADDED.equals(type)) {
                    summary.beginPart();
                } else if (thinkingUpdates && !answerStarted && type.startsWith(SUMMARY_TEXT_PREFIX)) {
                    sawSummary = true;
                    String phrase = type.endsWith(".done")
                            ? summary.finishPart(System.currentTimeMillis())
                            : summary.accept(event.optString("delta", ""), System.currentTimeMillis());
                    if (!phrase.isEmpty()) cb.onThinking(ThinkingUpdate.providerSummary(phrase));
                } else if (type.toLowerCase(java.util.Locale.US).contains("web_search")) {
                    if (thinkingUpdates && !answerStarted) {
                        // Orbit's own words for something it has genuinely watched happen: the
                        // hosted search tool reporting that it began, and then that it finished.
                        cb.onThinking(ThinkingUpdate.progress(type.endsWith(".completed")
                                ? ThinkingUpdate.Stage.WEB_RESULTS : ThinkingUpdate.Stage.WEB_SEARCH));
                    }
                } else if ("response.failed".equals(type) || "error".equals(type)) {
                    if (requireCompletion) {
                        throw new StreamFailure("The OpenAI-compatible endpoint reported an error (" + type + ").");
                    }
                    String message = extractEventError(event);
                    throw new Exception(message.isEmpty() ? fallbackError : message);
                }
            }
        }
        if (requireCompletion && !completed && !cancelled.getAsBoolean()) {
            throw new StreamFailure(INCOMPLETE_RESPONSE);
        }
        if (!discoveredSources.isEmpty()) discoveredSource = discoveredSources.iterator().next();
        return new SseResult(raw.length() > 0 ? raw.toString() : completedFallback,
                discoveredSource, new java.util.ArrayList<>(discoveredSources), sawSummary, schema);
    }

    /** Sources and results reported by a hosted-search tool, excluding query/prose fields. */
    static void collectSourceUrls(JSONObject event, java.util.Set<String> into) {
        if (event == null || into == null) return;
        collectSearchSourceFields(event, into);
        JSONObject item = event.optJSONObject("item");
        if (item != null) collectSearchSourceFields(item, into);
    }

    private static void collectSearchSourceFields(JSONObject call, java.util.Set<String> into) {
        for (String key : new String[]{"results", "sources", "citations", "url", "link", "source_url", "sourceUrl"}) {
            collectUrls(call.opt(key), into);
        }
        JSONObject action = call.optJSONObject("action");
        if (action != null) {
            collectUrls(action.opt("sources"), into);
            collectUrls(action.opt("results"), into);
            collectUrls(action.opt("citations"), into);
            // A page the search actually opened is a consulted source; a query it typed is not.
            // Only the actions that name a page are read, and "search" is deliberately not one of
            // them even though its query field routinely contains a URL-looking string.
            String kind = action.optString("type");
            if (PAGE_ACTIONS.contains(kind)) collectUrls(action.opt("url"), into);
        }
        // Some builds wrap the payload one level deeper instead of inlining it on the call.
        JSONObject nested = call.optJSONObject("web_search_call");
        if (nested != null) collectSearchSourceFields(nested, into);
    }

    /** Hosted-search action types that name a page rather than describe a query. */
    private static final java.util.Set<String> PAGE_ACTIONS = new java.util.HashSet<>(
            java.util.Arrays.asList("open_page", "find_in_page", "open_url", "fetch"));

    /**
     * Read provider tool/citation envelopes, never URLs from answer text or action arguments.
     *
     * <p>Deliberately a list of known structural positions rather than a walk of the whole event.
     * Every address accepted here is one the provider placed somewhere that means "this page was
     * consulted": inside a hosted-search call's results or sources, on an action that opened a
     * page, or in a citation attached to the output text. A URL sitting in a function call's
     * arguments, in a search query, or in the answer's own prose is none of those and is refused,
     * which is what stops a model mentioning a website from becoming Orbit fetching it.
     */
    static void collectHostedProvenance(JSONObject event, java.util.Set<String> into) {
        String type = event.optString("type", "");
        // Widened from response.web_search_call. because the family name is not stable across
        // backends: the same envelope has arrived as response.web_search.completed.
        if (type.startsWith("response.web_search")) collectSourceUrls(event, into);
        if ("response.output_item.added".equals(type) || "response.output_item.done".equals(type)) {
            collectHostedItem(event.optJSONObject("item"), into);
        } else if ("response.completed".equals(type) || "response.incomplete".equals(type)) {
            JSONObject response = event.optJSONObject("response");
            JSONArray output = response == null ? null : response.optJSONArray("output");
            if (output != null) for (int i = 0; i < output.length(); i++) {
                collectHostedItem(output.optJSONObject(i), into);
            }
        } else if ("response.output_text.annotation.added".equals(type)) {
            JSONObject annotation = event.optJSONObject("annotation");
            // One event, one annotation: when it is inlined rather than nested, the event itself is
            // the citation object and its own url field is that citation's address.
            collectCitation(annotation == null ? event : annotation, into);
        } else if ("response.content_part.done".equals(type)
                || "response.content_part.added".equals(type)) {
            collectAnnotations(event.optJSONObject("part"), into);
        } else if ("response.output_text.done".equals(type)) {
            collectAnnotations(event, into);
        }
    }

    private static void collectHostedItem(JSONObject item, java.util.Set<String> into) {
        if (item == null) return;
        if ("web_search_call".equals(item.optString("type"))) {
            collectSourceUrls(item, into);
        } else if ("message".equals(item.optString("type"))) {
            JSONArray content = item.optJSONArray("content");
            if (content != null) for (int i = 0; i < content.length(); i++) {
                collectAnnotations(content.optJSONObject(i), into);
            }
        }
    }

    private static void collectAnnotations(JSONObject part, java.util.Set<String> into) {
        if (part == null) return;
        // "citations" is the same list under a different name on some builds. Both are lists of
        // citation objects attached to output text, which is a structural position, not prose.
        for (String key : new String[]{"annotations", "citations"}) {
            JSONArray annotations = part.optJSONArray(key);
            if (annotations != null) for (int i = 0; i < annotations.length(); i++) {
                collectCitation(annotations.optJSONObject(i), into);
            }
        }
    }

    /**
     * One citation object, in any of the shapes a backend has used for it.
     *
     * <p>{@code {"type":"url_citation","url":...}} is the Responses shape,
     * {@code {"type":"url_citation","url_citation":{"url":...}}} the Chat Completions one, and an
     * untyped entry inside an annotations array is still an annotation on the answer's text. What
     * is refused is anything typed as something other than a URL citation, so a file citation or a
     * future annotation kind cannot become a page Orbit fetches.
     */
    private static void collectCitation(JSONObject citation, java.util.Set<String> into) {
        if (citation == null) return;
        JSONObject nested = citation.optJSONObject("url_citation");
        String type = citation.optString("type", "");
        boolean cited = "url_citation".equals(type) || nested != null
                || type.isEmpty() || "response.output_text.annotation.added".equals(type);
        if (!cited) return;
        String url = (nested == null ? citation : nested).optString("url", "").trim();
        if (into.size() < AssistantReply.MAX_SOURCE_URLS && RichAnswerUrlPolicy.isOpenableWebUrl(url)) {
            into.add(url);
        }
    }

    /** Walks any JSON value adding the http/https addresses it finds, up to the reply's ceiling. */
    private static void collectUrls(Object value, java.util.Set<String> into) {
        if (value == null || value == JSONObject.NULL) return;
        if (into.size() >= AssistantReply.MAX_SOURCE_URLS) return;
        try {
            if (value instanceof JSONObject) {
                JSONObject o = (JSONObject) value;
                for (String key : new String[]{"url", "link", "source_url", "sourceUrl"}) {
                    String candidate = o.optString(key, "");
                    if (RichAnswerUrlPolicy.isOpenableWebUrl(candidate)) into.add(candidate);
                }
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext() && into.size() < AssistantReply.MAX_SOURCE_URLS) {
                    collectUrls(o.opt(it.next()), into);
                }
            } else if (value instanceof JSONArray) {
                JSONArray a = (JSONArray) value;
                for (int i = 0; i < a.length() && into.size() < AssistantReply.MAX_SOURCE_URLS; i++) {
                    collectUrls(a.opt(i), into);
                }
            } else if (value instanceof String) {
                String s = ((String) value).trim();
                if (RichAnswerUrlPolicy.isOpenableWebUrl(s)) into.add(s);
            }
        } catch (Exception ignored) {}
    }

    private static String visibleDelta(String raw, boolean streamPlainText) {
        if (streamPlainText) {
            String text = raw.trim();
            if (!text.startsWith("{") && !text.startsWith("`")) return text;
        }
        return extractPartialText(raw);
    }

    /**
     * Extracts the currently available JSON string value of the first `text` field.
     * It intentionally tolerates an unfinished string so the UI can stream natural text
     * without ever exposing the later action JSON.
     */
    private static String extractPartialText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int key = raw.indexOf("\"text\"");
        if (key < 0) return "";
        int colon = raw.indexOf(':', key + 6);
        if (colon < 0) return "";
        int quote = -1;
        for (int i = colon + 1; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c)) continue;
            if (c == '\"') quote = i;
            break;
        }
        if (quote < 0) return "";

        StringBuilder out = new StringBuilder();
        boolean escape = false;
        for (int i = quote + 1; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (escape) {
                switch (c) {
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case '\"': out.append('\"'); break;
                    case '\\': out.append('\\'); break;
                    case '/': out.append('/'); break;
                    case 'u':
                        if (i + 4 < raw.length()) {
                            String hex = raw.substring(i + 1, i + 5);
                            try { out.append((char) Integer.parseInt(hex, 16)); i += 4; }
                            catch (Exception ignored) { return out.toString(); }
                        } else return out.toString();
                        break;
                    default: out.append(c);
                }
                escape = false;
            } else if (c == '\\') {
                escape = true;
            } else if (c == '\"') {
                break;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String extractCompletedText(JSONObject event) {
        try {
            JSONObject response = event.optJSONObject("response");
            if (response == null) return "";
            JSONArray output = response.optJSONArray("output");
            if (output == null) return "";
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < output.length(); i++) {
                JSONObject item = output.optJSONObject(i);
                if (item == null || !"message".equals(item.optString("type"))
                        || !"assistant".equals(item.optString("role", "assistant"))) continue;
                JSONArray content = item.optJSONArray("content");
                if (content == null) continue;
                for (int j = 0; j < content.length(); j++) {
                    JSONObject c = content.optJSONObject(j);
                    if (c == null || !"output_text".equals(c.optString("type"))) continue;
                    String t = c.optString("text", "");
                    if (!t.isEmpty()) b.append(t);
                }
            }
            return b.toString();
        } catch (Exception ignored) { return ""; }
    }

    private static String extractEventError(JSONObject event) {
        JSONObject error = event.optJSONObject("error");
        if (error != null) return error.optString("message", error.toString());
        JSONObject response = event.optJSONObject("response");
        if (response != null) {
            JSONObject e = response.optJSONObject("error");
            if (e != null) return e.optString("message", e.toString());
        }
        return event.optString("message", "");
    }

    static AssistantReply parseReply(String raw, boolean suppressExternalWebSearch,
                                     String fallbackSourceUrl, Set<String> allowedActions) throws Exception {
        String cleaned = raw.trim();
        if (cleaned.startsWith("```")) {
            int firstNewline = cleaned.indexOf('\n');
            int lastFence = cleaned.lastIndexOf("```");
            if (firstNewline >= 0 && lastFence > firstNewline) cleaned = cleaned.substring(firstNewline + 1, lastFence).trim();
        }
        JSONObject o;
        try {
            o = new JSONObject(cleaned);
        } catch (Exception parse) {
            // Do not discard a useful answer if the model failed only the JSON envelope.
            return new AssistantReply(appendSourceIfMissing(removeEmDashes(cleaned), fallbackSourceUrl), new java.util.ArrayList<>());
        }
        AssistantReply parsed = AssistantReply.fromJson(o);
        java.util.ArrayList<AssistantReply.Action> safeActions = new java.util.ArrayList<>();
        for (AssistantReply.Action a : parsed.actions) {
            if (a == null || !allowedActions.contains(a.type)) continue;
            if (suppressExternalWebSearch && "WEB_SEARCH".equals(a.type)) continue;
            safeActions.add(a);
        }
        return new AssistantReply(appendSourceIfMissing(removeEmDashes(parsed.text), fallbackSourceUrl), safeActions);
    }

    static boolean shouldOfferHostedWebSearch(String prompt) {
        if (prompt == null) return false;
        String q = prompt.toLowerCase(java.util.Locale.US).trim();
        if (q.isEmpty()) return false;
        // Normal informational questions get the hosted search tool as an option,
        // letting the model browse when freshness or online lookup is useful.
        // Only explicit browser-opening intent keeps the external WEB_SEARCH path.
        if (q.startsWith("google ") || q.contains("open google") ||
                q.contains("open a browser") || q.contains("open browser") ||
                q.contains("in my browser") || q.contains("browser search")) return false;
        return true;
    }

    private static String appendSourceIfMissing(String text, String fallbackSourceUrl) {
        String cleaned = text == null ? "" : text.trim();
        if (fallbackSourceUrl == null || fallbackSourceUrl.trim().isEmpty()) return cleaned;
        if (!SourceLinkUtil.sourceUrl(cleaned).isEmpty()) return cleaned;
        return cleaned + (cleaned.isEmpty() ? "" : "\n\n") + "Source: " + fallbackSourceUrl.trim();
    }

    private static String removeEmDashes(String s) {
        if (s == null) return "";
        return s.replace(" \u2014 ", " - ").replace("\u2014", "-");
    }

    private static String bitmapToBase64(Bitmap source) {
        Bitmap bmp = source;
        int max = 1280;
        if (source.getWidth() > max || source.getHeight() > max) {
            float scale = Math.min(max / (float) source.getWidth(), max / (float) source.getHeight());
            bmp = Bitmap.createScaledBitmap(source, Math.max(1, Math.round(source.getWidth() * scale)), Math.max(1, Math.round(source.getHeight() * scale)), true);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 78, out);
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    static String safe(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
