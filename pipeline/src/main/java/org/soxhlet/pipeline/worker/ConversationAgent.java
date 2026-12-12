package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.SpringApplication;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.logging.Logger;
import java.util.stream.Collectors;

public class ConversationAgent implements Runnable {

    private static final Logger log = Logger.getLogger(ConversationAgent.class.getName());
    private static final int SAFETY_LIMIT = 50;
    /** How long wait_for_result waits for the independent review before reporting it missing. */
    private static final int CRITIC_WAIT_S = 180;
    /** How long a rendered image may wait for its CLIP score before wait_for_result reports the scoring as failed. */
    private static final int SCORE_WAIT_S = 90;
    /**
     * There is no inpainting path yet (no mask tool, no inpaint workflow), so the agent is not told it has an
     * inpaint budget: it offered inpainting to the user and could not have done it. Set true when one exists.
     */
    private static final boolean INPAINTING_AVAILABLE = false;
    private static final Set<String> VALID_DECISIONS = Set.of("accept", "await_input", "give_up", "escalate");

    final String conversationId;
    private final ConversationAgentManager mgr;
    private final TransactionTemplate requiresNew;
    /** Why this turn's retries were stopped, in plain terms, for the user. Null if nothing stopped them. */
    private String stopReason;

    private final BlockingQueue<AgentEvent> queue = new LinkedBlockingQueue<>();
    private volatile boolean running = true;

    // Per-conversation workflow state (workflow_id, session_uuid, workflow_path)
    private Map<String, String> workflowState = null;

    // Download tracking: filename -> expected total bytes / destination directory
    private final Map<String, Long> downloadExpectedSizes = new ConcurrentHashMap<>();
    private final Map<String, Path> downloadDestDirs      = new ConcurrentHashMap<>();

    ConversationAgent(String conversationId, ConversationAgentManager mgr) {
        this.conversationId = conversationId;
        this.mgr = mgr;
        this.requiresNew = new TransactionTemplate(mgr.txManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    void enqueue(AgentEvent event) {
        queue.offer(event);
    }

    void stop() {
        running = false;
        queue.offer(new AgentEvent.UserMessage("__stop__")); // unblock take()
    }

    // -- Main loop --------------------------------------------------------------

    @Override
    public void run() {
        while (running) {
            try {
                AgentEvent event = queue.take();
                if (!running) break;
                if (event instanceof AgentEvent.UserMessage um && "__stop__".equals(um.text())) break;
                processEvent(event);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warning("Agent " + conversationId + " error: " + e.getMessage());
            }
        }
        log.info("Agent stopped for conversation " + conversationId);
    }

    /**
     * The user messages waiting in the queue, taken out so they are not handled a second time as a new turn
     * (they are already saved in the chat history). Any other event, and the stop signal, stays queued.
     */
    private static String userMessageWaitingResult(String imageUuid) {
        return "[USER MESSAGE WAITING] You stopped waiting because the user sent a message; it is shown to "
                + "you next. The generation of " + imageUuid + " is still running. After you have read the "
                + "message, call wait_for_result(" + imageUuid + ") again if you still need that result.";
    }

    private boolean userMessageWaiting() {
        return queue.stream().anyMatch(e -> e instanceof AgentEvent.UserMessage um && !"__stop__".equals(um.text()));
    }

    private List<String> takeQueuedUserMessages() {
        List<AgentEvent> waiting = new ArrayList<>();
        queue.drainTo(waiting);
        List<String> texts = new ArrayList<>();
        for (AgentEvent e : waiting) {
            if (e instanceof AgentEvent.UserMessage um && !"__stop__".equals(um.text())) texts.add(um.text());
            else queue.offer(e);
        }
        return texts;
    }

    private void processEvent(AgentEvent event) {
        if (event instanceof AgentEvent.UserMessage um) {
            processUserMessage(um.text());
        }
    }

    // -- User message handling --------------------------------------------------

    private static boolean hasStyleKeyword(String text) {
        String t = text.toLowerCase();
        return t.contains("realistic") || t.contains("photorealistic") || t.contains("anime")
            || t.contains("manga") || t.contains("cartoon") || t.contains("digital art")
            || t.contains("oil paint") || t.contains("watercolor") || t.contains("sketch")
            || t.contains("3d render") || t.contains("painterly") || t.contains("cinematic")
            || t.contains("illustration") || t.contains("stylized") || t.contains("pixel art")
            || t.contains("dark fantasy") || t.contains("gothic") || t.contains("fantasy art")
            || t.contains("concept art") || t.contains("hyperrealistic");
    }

    private void processUserMessage(String text) {
        stopReason = null;
        try {
            List<ObjectNode> messages = buildConversation(conversationId);
            // The title comes from the first message, so name the conversation now, not when a long turn ends
            // (a restart or a failure part-way would leave it untitled).
            maybeAutoTitle(messages);
            refreshRequestChecks();

            // Once any message in this conversation has named a style, never ask about it again.
            // (MLX server requires exactly one system message at the start; we cannot insert a second.)
            boolean styleGiven = hasStyleKeyword(text);
            for (ObjectNode m : messages)
                if ("user".equals(m.path("role").asText()) && hasStyleKeyword(m.path("content").asText("")))
                    styleGiven = true;
            ObjectNode sysMsg0 = messages.get(0);
            String existing = sysMsg0.path("content").asText();
            if (styleGiven) {
                sysMsg0.put("content", existing +
                        "\n\nSTYLE ALREADY SPECIFIED: the user has already named a visual style in this conversation. " +
                        "Do NOT ask about style, mood, shot type, or any other stylistic preference, now or later. " +
                        "Proceed with the request.");
            } else if (messages.size() == 2) {
                // First turn + no explicit style -> a mandatory reminder so the model cannot proceed to
                // tool calls before asking about style.
                sysMsg0.put("content", existing +
                        "\n\nMANDATORY FIRST-TURN REQUIREMENT: The user has not specified a visual style.\n" +
                        "You MUST respond with {\"decision\": \"await_input\"} asking a single focused question about style.\n" +
                        "Do NOT call get_available_models(). Do NOT call search_web(). Do NOT generate.\n" +
                        "Ask about style first. Nothing else is acceptable for this turn.");
            }

            // If the prior assistant turn proposed an install and the user just approved it,
            // inject an explicit directive so the model doesn't re-derive the plan from scratch.
            String priorProposal = findPendingInstallProposal(messages, text);
            if (priorProposal != null) {
                ObjectNode sysMsg = messages.get(0);
                sysMsg.put("content", sysMsg.path("content").asText() +
                        "\n\nUSER APPROVED INSTALL: The user just approved your install proposal.\n" +
                        "Your prior proposal: " + priorProposal + "\n" +
                        "Call install_model immediately with the repo_id and filename from that proposal.\n" +
                        "Do NOT re-derive the plan. Do NOT search again. Do NOT propose again. Just call install_model.");
            }

            JsonNode decision = runReasoningLoop(messages, false);

            if (decision == null) {
                mgr.chatBroadcast.sendError(conversationId, "The model did not respond. Please try again in a moment.");
                return;
            }

            String message = ConversationAgentManager.nullIfBlank(decision.path("message").asText(""));
            String action  = decision.path("decision").asText("await_input");

            // Show the image the decision is about, so the user sees what the words describe.
            String shownImage = decision.path("image_uuid").asText("");
            if (shownImage.isBlank() && message != null
                    && ("accept".equals(action) || "give_up".equals(action) || "await_input".equals(action))) {
                // A question about an image is meaningless without the image. If the agent did not say which,
                // show the latest one of this request.
                try {
                    List<RetryGuard.Attempt> attempts = loadAttempts();
                    if (!attempts.isEmpty()) shownImage = attempts.get(attempts.size() - 1).imageUuid();
                } catch (Exception e) {
                    log.warning("Could not pick an image to show with the decision: " + e.getMessage());
                }
            }
            if (message != null && !shownImage.isBlank()
                    && ("accept".equals(action) || "give_up".equals(action) || "await_input".equals(action))) {
                try {
                    UUID.fromString(shownImage);   // goes into markdown: must be a plain UUID
                    message = message + "\n\n[![](/image/" + shownImage + ")](/image/" + shownImage + ")"
                            + "\n\n`" + shownImage + "`"
                            + remainingDefects(shownImage);
                    if ("give_up".equals(action) && stopReason == null) stopReason = "the agent chose to stop";
                    if ("await_input".equals(action) || "give_up".equals(action))
                        message = message + stopFacts(shownImage) + progressionSection(shownImage);
                } catch (IllegalArgumentException e) {
                    log.warning("Decision carried a malformed image_uuid '" + shownImage + "'; not shown");
                }
            }

            if ("accept".equals(action)) {
                String imageUuid = decision.path("image_uuid").asText("");
                requiresNew.execute(s -> {
                    mgr.jdbc.update("UPDATE images SET decision = 'accepted' WHERE image_uuid = :id",
                            Map.of("id", UUID.fromString(imageUuid)));
                    mgr.jdbc.update("DELETE FROM pending_decisions WHERE image_uuid = :id",
                            Map.of("id", UUID.fromString(imageUuid)));
                    return null;
                });
                String workflowId = workflowState != null ? workflowState.get("workflow_id") : null;
                mgr.galleryBroadcast.decision(imageUuid, "accept",
                        decision.path("reasoning").asText(""),
                        decision.path("confidence").asDouble(0.0),
                        workflowId, conversationId);
            } else if ("give_up".equals(action)) {
                String imageUuid = decision.path("image_uuid").asText("");
                requiresNew.execute(s -> {
                    mgr.jdbc.update("UPDATE images SET decision = 'give_up' WHERE image_uuid = :id",
                            Map.of("id", UUID.fromString(imageUuid)));
                    mgr.jdbc.update("DELETE FROM pending_decisions WHERE image_uuid = :id",
                            Map.of("id", UUID.fromString(imageUuid)));
                    return null;
                });
            } else if ("escalate".equals(action)) {
                initiateShutdown();
                return;
            }
            // await_input: no action needed

            if (message != null) {
                saveChatMessage(null, "assistant", message);
                mgr.chatBroadcast.sendChunk(conversationId, message);
                mgr.chatBroadcast.sendDone(conversationId);
            } else {
                mgr.chatBroadcast.sendDone(conversationId);
            }

            maybeAutoTitle(messages);
            maybeExtractMemory();

        } catch (Exception e) {
            log.warning("processUserMessage error for " + conversationId + ": " + e.getMessage());
            mgr.chatBroadcast.sendError(conversationId, "Agent error: " + e.getMessage());
        }
    }


    // -- Reasoning loop ---------------------------------------------------------

    private JsonNode runReasoningLoop(List<ObjectNode> messages, boolean thinkingEnabled) {
        int maxTokens = thinkingEnabled ? mgr.cfg.getMaxTokensThinking() : mgr.cfg.getMaxTokens();
        ArrayNode tools = buildToolDefinitions();
        List<ObjectNode> conversation = new ArrayList<>(messages);
        // Track how many messages came from the DB (delivered to user in prior turns).
        // checkInstallApproval only counts these as valid user-approved proposals —
        // not intermediate messages added during this loop iteration.
        int conversationBase = conversation.size();
        boolean forceToolUse = false;
        // Track repeated identical tool calls. Key: "toolName|argsJson", value: call count.
        Map<String, Integer> toolCallCounts = new java.util.HashMap<>();
        // Track total calls per tool name to cap expensive operations.
        Map<String, Integer> toolNameCounts = new java.util.HashMap<>();
        // Count total loop-detection fires; after threshold force a terminal decision.
        int loopDetectionFires = 0;

        for (int i = 0; i < SAFETY_LIMIT; i++) {
            boolean lastChance = (i == SAFETY_LIMIT - 1);

            // A message the user sent while this turn was running is read now, not when the turn ends:
            // the whole retry loop is one turn and can run for many minutes.
            for (String sent : takeQueuedUserMessages()) {
                log.info("User message received during the turn [" + conversationId.substring(0, 8) + "]");
                announce("I have your message and will act on it before my next step.");
                refreshRequestChecks();
                conversation.add(mgr.mapper.createObjectNode().put("role", "user").put("content",
                        "[USER MESSAGE, sent while you were working]\n" + sent
                        + "\n\nRead it now. It comes before anything else you were doing: if it corrects or redirects "
                        + "you, follow it before you generate again, and tell the user in your next message what you "
                        + "did about it."));
                forceToolUse = false;
            }

            ObjectNode body = mgr.mapper.createObjectNode();
            body.put("model",       mgr.resolvedModelId);
            body.put("temperature", mgr.cfg.getTemperature());
            body.put("max_tokens",  maxTokens);
            body.putObject("chat_template_kwargs").put("enable_thinking", thinkingEnabled);
            if (!lastChance) {
                body.set("tools", tools);
                if (forceToolUse) body.put("tool_choice", "required");
            }

            List<ObjectNode> prompt = new ArrayList<>(conversation);
            if (lastChance) {
                prompt.add(mgr.mapper.createObjectNode()
                        .put("role", "user")
                        .put("content", "Respond now with your JSON decision object only."));
            }

            ArrayNode msgArray = body.putArray("messages");
            for (ObjectNode m : prompt) msgArray.add(m);

            ObjectNode response;
            try {
                response = mgr.llmClient.post()
                        .uri("/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(mgr.mapper.writeValueAsBytes(body))
                        .retrieve()
                        .body(ObjectNode.class);
            } catch (Exception e) {
                log.warning("LLM call failed (iter " + i + "): " + e.getMessage());
                if (isTimeoutException(e)) mgr.scheduleLlmRestart();
                return null;
            }

            JsonNode choice  = response.path("choices").path(0);
            JsonNode message = choice.path("message");

            // A tool call written out as text is never carried out. The model is told off and must make a real call.
            if ((!message.path("tool_calls").isArray() || message.path("tool_calls").isEmpty())
                    && WrittenToolCall.looksLike(message.path("content").asText(""), mgr.mapper)) {
                log.warning("Model wrote a tool call as text; not carried out [" + conversationId.substring(0, 8) + "]");
                conversation.add((ObjectNode) message.deepCopy());
                conversation.add(mgr.mapper.createObjectNode().put("role", "user").put("content", WrittenToolCall.CORRECTION));
                forceToolUse = true;
                continue;
            }

            conversation.add((ObjectNode) message.deepCopy());

            // Check for tool calls by presence in the message, not finish_reason  - 
            // local model servers often return finish_reason:"stop" even for tool calls.
            JsonNode toolCallsNode = message.path("tool_calls");
            if (toolCallsNode.isArray() && toolCallsNode.size() > 0) {
                forceToolUse = false;
                for (JsonNode toolCall : toolCallsNode) {
                    String toolCallId = toolCall.path("id").asText();
                    String toolName   = toolCall.path("function").path("name").asText();
                    String argsJson   = toolCall.path("function").path("arguments").asText("{}");
                    // The workflow's state (model, settings, LoRAs, checkpoint) carries over: a submission only
                    // says what it changes. Done here, before the guards, so they and the note see the real thing.
                    if ("submit_generation".equals(toolName)) argsJson = inheritedArgs(argsJson);

                    // Finishing a turn is a tool call: accept, give_up, await_input or escalate.
                    if ("await_input".equals(toolName) || "accept".equals(toolName)
                            || "give_up".equals(toolName) || "escalate".equals(toolName)) {
                        JsonNode decArgs;
                        try { decArgs = mgr.mapper.readTree(argsJson); }
                        catch (Exception e) { decArgs = mgr.mapper.createObjectNode(); }
                        String decMsg = decArgs.path("message").asText("").strip();
                        if (decMsg.isEmpty()) {
                            log.warning("Model called '" + toolName + "' without a message");
                            conversation.add(toolResultMessage(toolCallId, "`" + toolName + "` needs a `message`: what the "
                                    + "user should read. Call it again with one."));
                            continue;
                        }
                        if (!lastChance && "await_input".equals(toolName) && !decMsg.contains("?")) {
                            log.warning("Model called await_input without a question ("
                                    + decMsg.substring(0, Math.min(80, decMsg.length())) + ")");
                            conversation.add(toolResultMessage(toolCallId, "await_input is only for a question the user "
                                    + "must answer before you can continue. This message has no question. If you are "
                                    + "announcing what you will do, do it: call the tool. If you have finished, call "
                                    + "accept or give_up."));
                            continue;
                        }
                        ObjectNode decision = mgr.mapper.createObjectNode();
                        decision.put("decision", toolName);
                        decision.set("message", decArgs.get("message"));
                        if (decArgs.has("image_uuid")) decision.set("image_uuid", decArgs.get("image_uuid"));
                        if (decArgs.has("reasoning"))  decision.set("reasoning",  decArgs.get("reasoning"));
                        decision.put("confidence", 0.8);
                        String refused = acceptRefusal(decision);
                        if (refused != null) {
                            conversation.add(toolResultMessage(toolCallId, refused));
                            continue;
                        }
                        return decision;
                    }

                    // Cap search_web at 5 calls per turn — the model must propose after
                    // a few searches rather than searching until SearXNG returns the perfect result.
                    int nameCount = toolNameCounts.merge(toolName, 1, Integer::sum);
                    if ("search_web".equals(toolName) && nameCount > 5) {
                        loopDetectionFires++;
                        log.warning("search_web cap reached [" + conversationId.substring(0, 8)
                                + "] — directing model to proceed with available information");
                        ObjectNode toolResult = mgr.mapper.createObjectNode();
                        toolResult.put("role", "tool");
                        toolResult.put("tool_call_id", toolCallId);
                        toolResult.put("content",
                                "[SEARCH CAP REACHED] You have searched " + nameCount + " times. "
                                + "Further searching will not help. Use the best repo_id and filename "
                                + "you found and propose it to the user via await_input. "
                                + "The install_model tool validates the URL before downloading — "
                                + "you do not need search to confirm it exists.");
                        conversation.add(toolResult);
                        continue;
                    }

                    // Detect repeated identical tool calls — model is stuck in a loop.
                    String callKey = toolName + "|" + argsJson;
                    int callCount = toolCallCounts.merge(callKey, 1, Integer::sum);
                    if (callCount > 2) {
                        loopDetectionFires++;
                        log.warning("Repeated tool call [" + conversationId.substring(0, 8) + "] x"
                                + callCount + ": " + toolName + " — injecting loop-break nudge");
                        if (loopDetectionFires >= 5) {
                            // Model is stuck and ignoring nudges — force a terminal decision.
                            log.warning("Loop detection threshold reached [" + conversationId.substring(0, 8)
                                    + "] — forcing terminal decision");
                            forceToolUse = false;
                            conversation.add(mgr.mapper.createObjectNode()
                                    .put("role", "user")
                                    .put("content",
                                            "You are stuck in a loop and have ignored repeated warnings. "
                                            + "You MUST now finish: call give_up (with the last image_uuid and a message) if "
                                            + "generation is failing, or call await_input (with a message that asks a question) "
                                            + "to ask the user for direction. Call no other tool."));
                            break; // break inner toolCalls loop, continue outer reasoning loop
                        }
                        ObjectNode toolResult = mgr.mapper.createObjectNode();
                        toolResult.put("role", "tool");
                        toolResult.put("tool_call_id", toolCallId);
                        toolResult.put("content",
                                "[LOOP DETECTED] You have called " + toolName
                                + " with these exact arguments " + callCount + " times and received the same result. "
                                + "Repeating will not produce a different outcome. "
                                + "Use the results you already have. If the search returned no useful results, "
                                + "try a different query or propose what you know to the user via await_input.");
                        conversation.add(toolResult);
                        continue;
                    }

                    // A retry must say why: the user sees the reason next to the submission.
                    if ("submit_generation".equals(toolName) && isRetry()) {
                        try {
                            if (mgr.mapper.readTree(argsJson).path("why").asText("").isBlank()) {
                                ObjectNode toolResult = mgr.mapper.createObjectNode();
                                toolResult.put("role", "tool");
                                toolResult.put("tool_call_id", toolCallId);
                                toolResult.put("content",
                                        "[WHY REQUIRED] This conversation already has an image, so this is a retry. "
                                        + "Call submit_generation again with a `why` argument: one or two sentences "
                                        + "saying which problems from your assessment this change addresses and what "
                                        + "you changed. If the last image already meets the intent, call accept instead.");
                                conversation.add(toolResult);
                                continue;
                            }
                        } catch (Exception ignored) { /* unparseable args fail in the normal path */ }
                    }

                    // Retries continue while they make progress and stop when they do not.
                    if ("submit_generation".equals(toolName)) {
                        java.util.Optional<String> blocked = RetryGuard.evaluate(loadAttempts());
                        if (blocked.isPresent() && blocked.get().startsWith("[NO PROGRESS]")) {
                            // A stall stops more of the same, not a different kind of change.
                            try {
                                List<ApproachGuard.Use> earlier = earlierUses();
                                ApproachGuard.Use proposed = proposedUse(mgr.mapper.readTree(argsJson));
                                if (ApproachGuard.triesNewKind(earlier, proposed)) {
                                    log.info("Stall block lifted [" + conversationId.substring(0, 8)
                                            + "]: the submission changes a kind not yet tried");
                                    blocked = java.util.Optional.empty();
                                } else {
                                    List<String> untried = ApproachGuard.untried(earlier);
                                    if (!untried.isEmpty())
                                        blocked = java.util.Optional.of(blocked.get()
                                                + " A submission that changes something of a kind not yet tried in this "
                                                + "request is still allowed: " + String.join("; ", untried) + ".");
                                }
                            } catch (Exception e) {
                                log.warning("Could not check for a new kind of change: " + e);
                            }
                        }
                        if (blocked.isPresent()) {
                            noteStopReason(blocked.get());
                            log.info("Retry blocked [" + conversationId.substring(0, 8) + "]: " + blocked.get());
                            ObjectNode toolResult = mgr.mapper.createObjectNode();
                            toolResult.put("role", "tool");
                            toolResult.put("tool_call_id", toolCallId);
                            toolResult.put("content", blocked.get() + REFUSED_DRAFT_NOTE);
                            conversation.add(toolResult);
                            continue;
                        }
                    }

                    // Another rewording of the same kind is refused when it has not been working.
                    if ("submit_generation".equals(toolName)) {
                        java.util.Optional<String> same = approachBlock(argsJson);
                        if (same.isPresent()) {
                            stopReason = "the last " + ApproachGuard.WORDING_ONLY_LIMIT
                                    + " attempts only reworded the prompt and the image still fell short";
                            log.info("Approach blocked [" + conversationId.substring(0, 8) + "]: " + same.get());
                            conversation.add(toolResultMessage(toolCallId, same.get() + REFUSED_DRAFT_NOTE));
                            continue;
                        }
                    }

                    // Weights are nudges and the negative prompt is short.
                    if ("submit_generation".equals(toolName)) {
                        try {
                            JsonNode a = mgr.mapper.readTree(argsJson);
                            List<ApproachGuard.Use> earlier = earlierUses();
                            String previousPrompt = earlier.isEmpty() ? null : earlier.get(earlier.size() - 1).prompt();
                            java.util.Optional<String> limit = PromptLimits.check(previousPrompt,
                                    a.path("prompt").asText(""), a.path("negative").asText(""));
                            if (limit.isPresent()) {
                                log.info("Limits blocked [" + conversationId.substring(0, 8) + "]: " + limit.get());
                                conversation.add(toolResultMessage(toolCallId, limit.get() + REFUSED_DRAFT_NOTE));
                                continue;
                            }
                        } catch (Exception e) {
                            log.warning("Could not check the prompt limits: " + e);
                        }
                    }

                    // The same prompt may be sampled twice (two seeds) to tell the prompt from the draw, not more.
                    if ("submit_generation".equals(toolName)) {
                        try {
                            JsonNode a = mgr.mapper.readTree(argsJson);
                            int seen = ApproachGuard.samples(earlierUses(), proposedUse(a));
                            if (seen >= ApproachGuard.MAX_SAMPLES) {
                                log.warning("Duplicate prompt blocked [" + conversationId.substring(0, 8) + "]: sampled "
                                        + seen + " times already");
                                conversation.add(toolResultMessage(toolCallId,
                                        "[DUPLICATE PROMPT] This exact prompt, negative and settings have already been "
                                        + "sampled " + seen + " times, each with a different random seed. A third sample "
                                        + "tells you little. If the image you assessed meets the intent, call accept "
                                        + "with its image_uuid. Otherwise change something: the prompt, the negative, the "
                                        + "settings or the model." + REFUSED_DRAFT_NOTE));
                                continue;
                            }
                        } catch (Exception e) {
                            log.warning("Could not count the samples of a prompt: " + e);
                        }
                    }

                    String result = executeToolCall(toolName, argsJson, conversation, conversationBase);

                    ObjectNode toolResult = mgr.mapper.createObjectNode();
                    toolResult.put("role",        "tool");
                    toolResult.put("tool_call_id", toolCallId);
                    toolResult.put("content",      result);
                    conversation.add(toolResult);
                    if ("submit_generation".equals(toolName)) stripImages(conversation);
                    if ("wait_for_result".equals(toolName) && result.startsWith(ContextIsolation.SCORING)) {
                        String arrived = ContextIsolation.uuidOf(result);
                        if (arrived != null) ContextIsolation.dropEarlier(conversation, arrived, mgr.mapper);
                    }
                    if (pendingImageMessage != null) {
                        announce("Looking at the image…");
                        stripImages(conversation);
                        conversation.add(pendingImageMessage);
                        pendingImageMessage = null;
                    }
                }
                continue;
            }

            String raw    = message.path("content").asText("").strip();
            JsonNode parsed = parseDecisionJson(raw);
            if (parsed != null) {
                // Catch await_input used as narration: model wrapped "Let me check..."
                // in a JSON decision instead of calling the tool. Only a genuine question
                // to the user justifies stopping the loop.
                if (!lastChance
                        && "await_input".equals(parsed.path("decision").asText(""))
                        && !parsed.path("message").asText("").contains("?")) {
                    String stall = parsed.path("message").asText("");
                    log.warning("Model stalled with await_input but no question ("
                            + stall.substring(0, Math.min(80, stall.length())) + ") - forcing tool call");
                    if (!stall.isBlank()) announce(stall);   // what the agent said is not thrown away
                    forceToolUse = true;
                    conversation.add(mgr.mapper.createObjectNode()
                            .put("role", "user")
                            .put("content", "You emitted await_input without asking a question. "
                                    + "Do not announce tool calls — call the tool directly now."));
                    continue;
                }
                // An unknown or missing decision value used to fall through and silently end the
                // turn. Hand it back to the agent as an error so it can correct itself.
                String decisionName = parsed.path("decision").asText("");
                if (!lastChance && !VALID_DECISIONS.contains(decisionName)) {
                    log.warning("Invalid decision '" + decisionName + "' [" + conversationId.substring(0, 8)
                            + "] raw=" + raw.substring(0, Math.min(400, raw.length())));
                    conversation.add(mgr.mapper.createObjectNode()
                            .put("role", "user")
                            .put("content", "Your reply was not valid: the decision '" + decisionName + "' is not one of "
                                    + VALID_DECISIONS + ". To generate an image, call the submit_generation tool "
                                    + "(then wait_for_result); do not name it as a decision. "
                                    + "Call a tool, or reply with one valid decision."));
                    continue;
                }
                String refused = lastChance ? null : acceptRefusal(parsed);
                if (refused != null) {
                    conversation.add(mgr.mapper.createObjectNode().put("role", "user").put("content", refused));
                    continue;
                }
                log.info("Decision [" + conversationId.substring(0, 8) + "]: "
                        + raw.substring(0, Math.min(300, raw.length())).replace('\n', ' '));
                return parsed;
            }

            if (!raw.isEmpty()) {
                // Model produced plain text instead of a tool call or JSON decision.
                // Inject a nudge and force tool_choice:required on the next call.
                // A reply that ends with a question is a question to the user: stop and wait for the answer.
                // (Nudging it into a tool call threw the question away and went on without it.)
                if (!lastChance && PlainReply.asksTheUser(raw)) {
                    log.info("Plain-text reply asks the user a question [" + conversationId.substring(0, 8)
                            + "] - treating it as await_input");
                    return mgr.mapper.createObjectNode()
                            .put("decision",   "await_input")
                            .put("message",    raw)
                            .put("confidence", 0.5);
                }
                if (!lastChance) {
                    log.warning("LLM narrated instead of acting (" + raw.substring(0, Math.min(60, raw.length())) + "...) - forcing tool call");
                    announce(raw);   // what the agent said is not thrown away
                    forceToolUse = true;
                    conversation.add(mgr.mapper.createObjectNode()
                            .put("role", "user")
                            .put("content", "Call the appropriate tool now. To ask the user something call await_input; "
                                    + "to finish call accept or give_up."));
                    continue;
                }
                // Last chance exhausted - surface as await_input so the user sees it.
                return mgr.mapper.createObjectNode()
                        .put("decision",   "await_input")
                        .put("message",    raw)
                        .put("confidence", 0.5);
            }
            return null;
        }

        log.warning("Safety limit (" + SAFETY_LIMIT + ") reached for " + conversationId);
        return null;
    }

    // -- Tool definitions -------------------------------------------------------

    private ArrayNode buildToolDefinitions() {
        ArrayNode tools = mgr.mapper.createArrayNode();
        tools.add(buildTool("get_available_models",
                "Query ComfyUI for installed checkpoints, LoRAs, ControlNets, VAEs, UNETs, " +
                "and available workflow files.",
                Map.of(), List.of()));

        tools.add(buildTool("get_workflow",
                "Read the JSON graph of a workflow file by name.",
                Map.of("name", "Workflow filename, e.g. sdxl_base.json"),
                List.of("name")));

        tools.add(buildTool("install_model",
                "Download a model from HuggingFace into ComfyUI's model directories. " +
                "ALWAYS get user approval via await_input before calling this. " +
                "After calling, immediately call wait_for_download(filename).",
                Map.of("repo_id",    "HuggingFace repo ID",
                       "filename",   "Filename to download",
                       "model_type", "checkpoint | lora | vae | unet | clip | t5"),
                List.of("repo_id", "filename", "model_type")));

        tools.add(buildTool("wait_for_download",
                "Wait for a model file to finish downloading. Call immediately after install_model. " +
                "Blocks until the file appears (polls every 15s, times out after 10 minutes).",
                Map.of("filename", "The filename passed to install_model"),
                List.of("filename")));

        tools.add(buildTool("search_web",
                "Search the web for factual information. Use before generating whenever the user " +
                "names a specific character, person, place, or real-world subject whose visual " +
                "details you are not certain of.",
                Map.of("query", "Concise search query"),
                List.of("query")));

        tools.add(buildTool("get_system_prompt",
                "Read the current system prompt from disk.",
                Map.of(), List.of()));

        tools.add(buildTool("update_system_prompt",
                "Propose a change to your own system prompt. It needs the user's approval: with `content` (the " +
                "COMPLETE new prompt) it changes nothing and shows the user a diff; after the user approves in " +
                "their own message, call it again with confirm=true to apply exactly what they saw.",
                Map.of("content", "The complete new system prompt text, to propose a change",
                       "confirm", "true, to apply the proposal the user has approved (no content)"),
                List.of()));

        tools.add(buildTool("validate_workflow",
                "Validate graph_ops against a workflow before submitting. Checks that all " +
                "referenced node IDs and class_types exist, that any ckpt_name is installed, " +
                "and that add_node ops are well-formed. Returns VALID/INVALID plus the full " +
                "node inventory of the workflow so you can confirm the graph is correctly assembled. " +
                "Always call this after constructing graph_ops and before submit_generation.",
                Map.of("workflow",   "Workflow filename (e.g. sd15_base.json)",
                       "graph_ops",  "Array of graph op objects to validate"),
                List.of("workflow", "graph_ops")));

        tools.add(buildTool("check_system_status",
                "Check the health of the pipeline: ComfyUI connectivity and queue depth, " +
                "pending generations, and recent warnings/errors from the pipeline log. " +
                "Call this whenever something seems wrong or a tool call fails unexpectedly.",
                Map.of(), List.of()));

        tools.add(buildTool("submit_generation",
                "Submit an image generation job to ComfyUI. Returns immediately with image_uuid. " +
                "You MUST call wait_for_result(image_uuid) afterward to get the scoring result.",
                Map.of(
                    "prompt",    "Comma-separated tag prompt",
                    "negative",  "The negative prompt for THIS generation, comma-separated: what you do NOT want to see. It replaces the last attempt's, so a term you leave out is removed. Never put 'not X' in the positive prompt",
                    "why",       "One or two sentences for the user: for a retry, which problems from your assessment this change addresses and what you changed (required for retries)",
                    "workflow",  "(optional) workflow filename from get_available_models. Kept from your last submission if omitted",
                    "model",     "(optional) sd15 | flux | auto. Kept if omitted",
                    "params",    "(optional) settings (cfg, steps, sampler, scheduler, width, height...). Only the ones you give change; the rest stay as they were",
                    "loras",     "(optional) array of {name, strength_model, strength_clip}. Replaces the earlier list; [] clears it; kept if omitted",
                    "graph_ops", "(optional) array of graph op objects, e.g. a set_input on ckpt_name to choose the checkpoint. The checkpoint you chose stays until you set another"
                ),
                List.of("prompt")));

        tools.add(buildTool("wait_for_result",
                "Poll for the scoring result of a submitted generation. Blocks (polls every 15s) until " +
                "scoring is complete, the generation fails, or 10 minutes elapse. Returns a [SCORING RESULT] " +
                "block with the CLIP score, north-star similarity and budget remaining, and then shows you the image " +
                "itself in a follow-up message. Look at it, call record_assessment, then call accept (with image_uuid), give_up (with image_uuid), " +
                "or call submit_generation again with a revised prompt.",
                Map.of("image_uuid", "The image_uuid returned by submit_generation"),
                List.of("image_uuid")));

        tools.add(buildTool("await_input",
                "Ask the user something and wait for their answer. Use it only for a question the user must answer " +
                "before you can continue (which image to keep, what to change, approval to install a model or change " +
                "your prompt). It is not for announcing what you are about to do: do that thing. When the question is " +
                "about an image, give its image_uuid, so the user sees the picture under your message.",
                Map.of("message",    "The question, in plain words. One focused question",
                       "image_uuid", "(optional) the image the question is about",
                       "reasoning",  "Internal reasoning, not shown to the user"),
                List.of("message")));

        tools.add(buildTool("escalate",
                "Hand the decision to the strategic reviewer when you cannot make it alone (the direction contradicts " +
                "the stated goal, or good images keep feeling wrong in a way you cannot diagnose). Describe your " +
                "uncertainty in `reasoning`.",
                Map.of("message",   "What you tell the user about why you are escalating",
                       "reasoning", "Your uncertainty, for the reviewer"),
                List.of("message")));

        tools.add(buildTool("accept",
                "Accept an image as the result for this request. Use it when the image meets the intent. " +
                "This ends the work on this request.",
                Map.of("image_uuid", "The image_uuid you are accepting",
                       "message",    "What you tell the user: what the image shows and why it meets the intent",
                       "reasoning",  "Internal reasoning, not shown to the user"),
                List.of("image_uuid", "message")));

        tools.add(buildTool("give_up",
                "Stop trying to get this request right. Use it when the budget is spent or the problem " +
                "cannot be fixed by changing the prompt.",
                Map.of("image_uuid", "The image_uuid of the best attempt",
                       "message",    "What you tell the user: what you tried and why you are stopping",
                       "reasoning",  "Internal reasoning, not shown to the user"),
                List.of("image_uuid", "message")));

        tools.add(buildTool("record_assessment",
                "Record your own assessment of the image you were just shown, judged against the " +
                "intent behind the request. Call this once per image, after looking at it and before " +
                "you accept, give up, or submit a revised generation. Scores are numbers from 0 to 10. " +
                "List every element of the intent that is missing or wrong in issues; use \"none\" only after checking each one.",
                Map.of("image_uuid",               "The image_uuid you are assessing",
                       "intent_adherence",         "0-10: how well the image matches the intent. A marked deviation (wrong pose, setting, style, a missing element) is 0-3",
                       "photorealism",             "0-10: how photographic it looks (or how well it fits the requested style)",
                       "anatomical_coherence",     "0-10: correct anatomy, no extra or missing limbs or fingers",
                       "interaction_plausibility", "0-10: objects and figures interact plausibly",
                       "lighting_consistency",     "0-10: lighting and shadows agree with each other",
                       "issues",                   "Specific problems you can see, one per line",
                       "recommendations",          "Specific prompt or parameter changes to try, one per line"),
                List.of("image_uuid", "intent_adherence", "issues")));

        return tools;
    }

    private ObjectNode buildTool(String name, String description,
                                  Map<String, String> propDescriptions, List<String> required) {
        ObjectNode tool = mgr.mapper.createObjectNode();
        tool.put("type", "function");
        ObjectNode fn = mgr.mapper.createObjectNode();
        fn.put("name", name);
        fn.put("description", description);
        ObjectNode params = mgr.mapper.createObjectNode();
        params.put("type", "object");
        ObjectNode props = mgr.mapper.createObjectNode();
        propDescriptions.forEach((k, v) -> {
            ObjectNode p = mgr.mapper.createObjectNode();
            p.put("type", "string");
            p.put("description", v);
            props.set(k, p);
        });
        params.set("properties", props);
        ArrayNode req = mgr.mapper.createArrayNode();
        required.forEach(req::add);
        params.set("required", req);
        fn.set("parameters", params);
        tool.set("function", fn);
        return tool;
    }

    // -- Tool execution ---------------------------------------------------------

    /** The reviewer's major defects for an image, as a note under it for the user. Empty if none or no review. */
    private String remainingDefects(String imageUuid) {
        try {
            List<String> json = mgr.jdbc.queryForList(
                    "SELECT critic::text FROM images WHERE image_uuid = :id AND critic IS NOT NULL",
                    Map.of("id", UUID.fromString(imageUuid)), String.class);
            if (json.isEmpty()) return "";
            StringBuilder s = new StringBuilder();
            for (JsonNode d : mgr.mapper.readTree(json.get(0)).path("defects"))
                if ("major".equals(d.path("severity").asText())) s.append("\n- ").append(d.path("text").asText());
            return s.length() == 0 ? "" : "\n\n**Independent review found:**" + s;
        } catch (Exception e) {
            log.severe("Could not read the review of " + imageUuid + ": " + e);
            return "\n\n(The independent review of this image could not be read.)";
        }
    }

    /** The independent review as the agent reads it. A failed or missing review is stated, not hidden. */
    private String reviewSection(Map<String, Object> row) {
        if (!"candidate".equals(row.get("verdict")) || !mgr.criticEnabled) return "";
        if (row.get("critic_error") != null) {
            return "\n[REVIEW UNAVAILABLE] The independent review failed: " + row.get("critic_error")
                    + "\nYou have only your own view of this image. Say so to the user if it matters.\n";
        }
        if (row.get("critic") == null) {
            return "\n[REVIEW UNAVAILABLE] The independent review did not finish in time. "
                    + "You have only your own view of this image.\n";
        }
        try {
            JsonNode c = mgr.mapper.readTree(row.get("critic").toString());
            StringBuilder s = new StringBuilder("\nIndependent review (a separate reviewer who saw only the image, "
                    + "not the request):\n");
            for (JsonNode d : c.path("defects"))
                s.append("  - [").append(d.path("severity").asText()).append("] ").append(d.path("text").asText()).append("\n");
            if (c.path("defects").isEmpty()) s.append("  (no defects found)\n");
            s.append("Address every [major] defect in your next prompt, or say in your assessment why you think "
                    + "it is wrong. Minor ones usually cannot be fixed by the prompt.\n");
            return s.toString();
        } catch (Exception e) {
            return "\n[REVIEW UNAVAILABLE] The stored review could not be read: " + e.getMessage() + "\n";
        }
    }

    private static List<String> openIssues(java.sql.Array arr) throws java.sql.SQLException {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (Object o : (Object[]) arr.getArray()) {
            String s = o == null ? "" : o.toString().strip();
            if (!s.isEmpty() && !s.toLowerCase().startsWith("none")) out.add(s);
        }
        return out;
    }

    /** The images of the current request (since the user's last own message), oldest first. */
    private List<RetryGuard.Attempt> loadAttempts() {
        List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                "SELECT image_uuid, agent_scores, agent_issues, critic::text AS critic, " +
                "       1 - (embedding::vector <=> lag(embedding) OVER (ORDER BY created_at)::vector) AS sim " +
                "FROM images WHERE conversation_id = :c AND created_at > COALESCE(" +
                "  (SELECT max(created_at) FROM chat_messages WHERE conversation_id = :c " +
                "     AND role = 'user' AND content NOT LIKE '[SCORING RESULT]%'), '-infinity') " +
                "ORDER BY created_at",
                Map.of("c", UUID.fromString(conversationId)));
        List<RetryGuard.Attempt> attempts = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            try {
                Double intent = null;
                if (r.get("agent_scores") != null)
                    intent = mgr.mapper.readTree(r.get("agent_scores").toString())
                            .path("intent_adherence").asDouble(Double.NaN);
                if (intent != null && intent.isNaN()) intent = null;
                // Open problems are the agent's own plus the reviewer's major defects, each image judged
                // on its own; the guard only compares how many there are.
                List<String> open = openIssues((java.sql.Array) r.get("agent_issues"));
                int criticMajors = -1;
                if (r.get("critic") != null) {
                    JsonNode c = mgr.mapper.readTree(r.get("critic").toString());
                    criticMajors = 0;
                    for (JsonNode d : c.path("defects"))
                        if ("major".equals(d.path("severity").asText())) {
                            open.add(d.path("text").asText());
                            criticMajors++;
                        }
                }
                attempts.add(new RetryGuard.Attempt(
                        r.get("image_uuid").toString(),
                        r.get("agent_scores") != null,
                        open,
                        criticMajors,
                        r.get("sim") == null ? null : ((Number) r.get("sim")).doubleValue(),
                        intent));
            } catch (Exception e) {
                throw new IllegalStateException("cannot read attempt " + r.get("image_uuid") + ": " + e.getMessage(), e);
            }
        }
        return attempts;
    }

    /** True when this conversation already has a generated image, so a new submission is a retry. */
    private boolean isRetry() {
        Integer n = mgr.jdbc.queryForObject(
                "SELECT count(*) FROM images WHERE conversation_id = :c",
                Map.of("c", UUID.fromString(conversationId)), Integer.class);
        return n != null && n > 0;
    }

    /** Tell the user what the agent is doing, as an ordinary agent message kept in the history. */
    private void announce(String text) {
        mgr.chatBroadcast.sendAgentMessage(conversationId, text);
        saveChatMessage(workflowState != null ? workflowState.get("workflow_id") : null, "assistant", text, "note");
    }

    private static final java.util.regex.Pattern CKPT_NAME =
            java.util.regex.Pattern.compile("\"ckpt_name\"\\s*:\\s*\\\\?\"([^\"\\\\]+)");

    /** An error for the agent if the chosen workflow has no negative prompt node to add to, else null. */
    private String checkNegativeSupported(String workflowName) {
        try {
            if (workflowName.isBlank()) {
                List<String> available = listWorkflowNames();
                if (available.isEmpty()) return null;      // queueing reports that problem itself
                workflowName = available.get(0);
            }
            JsonNode wf = mgr.mapper.readTree(Files.readString(mgr.workflowsDir.resolve(workflowName)));
            for (JsonNode node : wf)
                if ("CLIPTextEncode".equals(node.path("class_type").asText(""))
                        && node.path("_meta").path("title").asText("").toLowerCase().contains("negative")
                        && node.path("inputs").path("text").isTextual())
                    return null;
            return "[NO NEGATIVE PROMPT] The workflow " + workflowName + " has no negative prompt node, so "
                    + "`negative` cannot be applied. Submit again without it, or choose a workflow that has one.";
        } catch (Exception e) {
            return "Error: could not read the workflow to check for a negative prompt node: " + e.getMessage();
        }
    }

    /** The text of the workflow's own negative prompt node, or null if it has none or cannot be read. */
    private String workflowBaseNegative(String workflowName) {
        try {
            if (workflowName == null || workflowName.isBlank()) {
                List<String> available = listWorkflowNames();
                if (available.isEmpty()) return null;
                workflowName = available.get(0);
            }
            JsonNode wf = mgr.mapper.readTree(Files.readString(mgr.workflowsDir.resolve(workflowName)));
            for (JsonNode node : wf)
                if ("CLIPTextEncode".equals(node.path("class_type").asText(""))
                        && node.path("_meta").path("title").asText("").toLowerCase().contains("negative")
                        && node.path("inputs").path("text").isTextual())
                    return node.path("inputs").path("text").asText();
        } catch (Exception e) {
            log.warning("Could not read the workflow's negative prompt: " + e.getMessage());
        }
        return null;
    }

    private ObjectNode toolResultMessage(String toolCallId, String content) {
        ObjectNode m = mgr.mapper.createObjectNode();
        m.put("role", "tool");
        m.put("tool_call_id", toolCallId);
        m.put("content", content);
        return m;
    }

    private void noteStopReason(String guardMessage) {
        if (guardMessage.startsWith("[NO PROGRESS]"))
            stopReason = "the last two attempts did not reduce the number of problems";
        else if (guardMessage.startsWith("[ATTEMPT LIMIT]"))
            stopReason = "the limit of " + RetryGuard.CEILING + " attempts was reached";
    }

    /** What earlier attempts of this request used, oldest first, for the approach guard. */
    private List<ApproachGuard.Use> earlierUses() throws Exception {
        List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                "SELECT prompt, negative_prompt, workflow_params::text AS params, workflow_path " +
                "FROM images WHERE conversation_id = :c AND created_at > COALESCE(" +
                "  (SELECT max(created_at) FROM chat_messages WHERE conversation_id = :c " +
                "     AND role = 'user' AND content NOT LIKE '[SCORING RESULT]%'), '-infinity') " +
                "ORDER BY created_at",
                Map.of("c", UUID.fromString(conversationId)));
        List<ApproachGuard.Use> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String wf = r.get("workflow_path") == null ? "" : Path.of(r.get("workflow_path").toString()).getFileName().toString();
            out.add(new ApproachGuard.Use((String) r.get("prompt"), (String) r.get("negative_prompt"),
                    (String) r.get("params"), wf, false));
        }
        return out;
    }

    /** What a submission would use, in the form the guards and the change summary compare. */
    private ApproachGuard.Use proposedUse(JsonNode args) {
        String wf = args.path("workflow").asText("");
        if (wf.isBlank()) {
            List<String> available = listWorkflowNames();
            if (!available.isEmpty()) wf = available.get(0);
        }
        String negative = NegativePrompt.merge(workflowBaseNegative(wf), args.path("negative").asText("").strip());
        ObjectNode params = WorkflowParams.normalize(args.path("params")).normalized();
        boolean extras = (args.path("loras").isArray() && args.path("loras").size() > 0)
                || (args.path("graph_ops").isArray() && args.path("graph_ops").size() > 0);
        return new ApproachGuard.Use(args.path("prompt").asText("").strip(), negative, params.toString(), wf, extras);
    }

    /** What a submission changes from the last attempt of this request, added and removed. Empty on a first attempt. */
    private String changeFromLast(JsonNode args) {
        try {
            List<ApproachGuard.Use> earlier = earlierUses();
            if (earlier.isEmpty()) return "";
            ApproachGuard.Use prev = earlier.get(earlier.size() - 1), cur = proposedUse(args);
            return Progression.diff(new Progression.Row("", prev.prompt(), prev.negative(), prev.paramsJson(), null, List.of()),
                    new Progression.Row("", cur.prompt(), cur.negative(), cur.paramsJson(), null, List.of()));
        } catch (Exception e) {
            log.warning("Could not summarise the change from the last attempt: " + e);
            return "";
        }
    }

    private String changedLine(JsonNode args) {
        String c = changeFromLast(args);
        return c.isEmpty() ? "" : "\n\nChanged from the last attempt: " + c;
    }

    /** The approach guard's verdict on a proposed submission. A failure to check is logged, never a block. */
    private java.util.Optional<String> approachBlock(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            List<ApproachGuard.Use> earlier = earlierUses();
            if (earlier.size() < ApproachGuard.WORDING_ONLY_LIMIT) return java.util.Optional.empty();
            ApproachGuard.Use proposed = proposedUse(args);
            List<RetryGuard.Attempt> attempts = loadAttempts();
            Double lastIntent = attempts.isEmpty() ? null : attempts.get(attempts.size() - 1).intentScore();
            return ApproachGuard.evaluate(earlier, proposed, lastIntent);
        } catch (Exception e) {
            log.warning("Could not check the approach of a submission: " + e);
            return java.util.Optional.empty();
        }
    }

    /** Why the agent stopped and what it recorded against the image it presents, from the records. */
    private String stopFacts(String presentedUuid) {
        if (stopReason == null) return "";
        try {
            List<RetryGuard.Attempt> attempts = loadAttempts();
            StringBuilder sb = new StringBuilder("\n\n**Why it stopped:** ").append(stopReason)
                    .append(" (").append(attempts.size()).append(attempts.size() == 1 ? " attempt)." : " attempts).");
            for (RetryGuard.Attempt a : attempts) {
                if (!a.imageUuid().equals(presentedUuid) || a.openIssues().isEmpty()) continue;
                sb.append("\n\n**Problems recorded for `").append(presentedUuid).append("`:**");
                int n = 0;
                for (String issue : a.openIssues()) {
                    if (++n > 6) break;
                    sb.append("\n- ").append(issue);
                }
            }
            return sb.toString();
        } catch (Exception e) {
            log.warning("Could not build the reason for stopping: " + e);
            return "\n\n**Why it stopped:** " + stopReason + ".";
        }
    }

    /** How this request's attempts went, curated, for a question to the user. Empty when there is one attempt. */
    private String progressionSection(String presentedUuid) {
        try {
            List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                    "SELECT image_uuid, prompt, negative_prompt, workflow_params::text AS params, " +
                    "       agent_scores->>'intent_adherence' AS ia, agent_issues, critic::text AS critic " +
                    "FROM images WHERE conversation_id = :c AND created_at > COALESCE(" +
                    "  (SELECT max(created_at) FROM chat_messages WHERE conversation_id = :c " +
                    "     AND role = 'user' AND content NOT LIKE '[SCORING RESULT]%'), '-infinity') " +
                    "ORDER BY created_at",
                    Map.of("c", UUID.fromString(conversationId)));
            List<Progression.Row> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                List<String> problems = openIssues((java.sql.Array) r.get("agent_issues"));
                if (r.get("critic") != null)
                    for (JsonNode d : mgr.mapper.readTree(r.get("critic").toString()).path("defects"))
                        if ("major".equals(d.path("severity").asText())) problems.add(d.path("text").asText());
                Double intent = r.get("ia") == null ? null : Double.valueOf(r.get("ia").toString());
                out.add(new Progression.Row(r.get("image_uuid").toString(), (String) r.get("prompt"),
                        (String) r.get("negative_prompt"), (String) r.get("params"), intent, problems));
            }
            return Progression.render(out, presentedUuid);
        } catch (Exception e) {
            log.warning("Could not build the progression: " + e);
            return "\n\n(The progression of attempts could not be built: " + e.getMessage() + ")";
        }
    }

    /** Lowest intent_adherence at which the agent may accept an image on its own. */
    private static final double ACCEPT_INTENT_MIN = 7.0;

    /**
     * Refuses an accept that contradicts the agent's own recorded assessment: an image it scored as
     * missing the request cannot be presented as the answer. Once the user has written since the
     * image appeared, the choice is theirs and the accept goes through. Null means allowed.
     */
    private String acceptRefusal(JsonNode decision) {
        if (!"accept".equals(decision.path("decision").asText(""))) return null;
        String imageUuid = decision.path("image_uuid").asText("");
        try {
            UUID id = UUID.fromString(imageUuid);
            List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                    "SELECT agent_scores->>'intent_adherence' AS ia, agent_issues, created_at FROM images " +
                    "WHERE image_uuid = :id", Map.of("id", id));
            if (rows.isEmpty() || rows.get(0).get("ia") == null) return null;   // the assess-first rule covers this
            double ia = Double.parseDouble(rows.get(0).get("ia").toString());
            if (ia >= ACCEPT_INTENT_MIN) return null;
            Integer userSince = mgr.jdbc.queryForObject(
                    "SELECT count(*) FROM chat_messages WHERE conversation_id = :c AND role = 'user' " +
                    "AND created_at > :t",
                    Map.of("c", UUID.fromString(conversationId), "t", rows.get(0).get("created_at")), Integer.class);
            if (userSince != null && userSince > 0) return null;
            java.util.LinkedHashSet<String> issues = new java.util.LinkedHashSet<>();
            if (rows.get(0).get("agent_issues") instanceof java.sql.Array arr)
                for (Object o : (Object[]) arr.getArray()) addProblem(issues, String.valueOf(o));
            StringBuilder msg = new StringBuilder("[ACCEPT REFUSED] You scored this image's intent_adherence ")
                    .append(ia).append(" (accepting needs at least ").append((int) ACCEPT_INTENT_MIN)
                    .append(") and recorded these problems against it:");
            issues.stream().limit(6).forEach(i -> msg.append("\n- ").append(i));
            msg.append("\nYou cannot present it as meeting the request. Either call submit_generation to fix "
                    + "them, or, if further retries are not making progress, reply with await_input: tell the user "
                    + "plainly what is wrong with the best attempt and ask whether they want to keep it. "
                    + "Do not describe the image as better than your own assessment says.");
            return msg.toString();
        } catch (Exception e) {
            log.warning("Could not check the accept against the assessment: " + e.getMessage());
            return null;
        }
    }

    /**
     * What is wrong with the most recent image in this conversation, from the agent's own recorded
     * issues and the reviewer's major defects. Taken from the records, so the user is told the
     * problem whatever wording the model chose for its note. Empty when there is no earlier image.
     */
    private String lastImageProblems() {
        try {
            List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                    "SELECT agent_issues, critic::text AS critic FROM images WHERE conversation_id = :c " +
                    "ORDER BY created_at DESC LIMIT 1",
                    Map.of("c", UUID.fromString(conversationId)));
            if (rows.isEmpty()) return "";
            java.util.LinkedHashSet<String> found = new java.util.LinkedHashSet<>();
            Object issues = rows.get(0).get("agent_issues");
            if (issues instanceof java.sql.Array arr) {
                for (Object o : (Object[]) arr.getArray()) addProblem(found, String.valueOf(o));
            }
            Object critic = rows.get(0).get("critic");
            if (critic != null) {
                for (JsonNode d : mgr.mapper.readTree(critic.toString()).path("defects"))
                    if ("major".equals(d.path("severity").asText())) addProblem(found, d.path("text").asText());
            }
            if (found.isEmpty()) return "";
            StringBuilder out = new StringBuilder("What is wrong with the last image:");
            int n = 0;
            for (String f : found) {
                if (++n > 6) break;
                out.append("\n- ").append(f);
            }
            return out.append("\n\n").toString();
        } catch (Exception e) {
            log.warning("Could not read the last image's problems: " + e.getMessage());
            return "";
        }
    }

    private static void addProblem(java.util.Set<String> into, String raw) {
        for (String line : raw.split("\\R")) {
            String t = line.strip().replaceFirst("^[-*•]\\s*", "").strip();
            if (!t.isEmpty()) into.add(t);
        }
    }

    /** The negative prompt this generation will use, in full. */
    private String negativeNote(String requested, String workflowName) {
        String base = workflowBaseNegative(workflowName);
        String effective = NegativePrompt.merge(base == null ? "" : base, requested);
        return effective.isBlank() ? "\nThe negative prompt is empty." : "\nThe negative prompt reads: " + effective;
    }

    /** What a generation is about to use: workflow, checkpoint, size, sampler, LoRAs and the prompt. */
    private String describeSubmission(JsonNode args) {
        String workflow = args.path("workflow").asText("");
        if (workflow.isBlank()) {
            List<String> available = listWorkflowNames();
            if (!available.isEmpty()) workflow = available.get(0);
        }
        // graph_ops may name a checkpoint; otherwise it comes from the workflow file
        String checkpoint = null;
        JsonNode opsList = args.has("graph_ops") ? listArg(args.get("graph_ops")) : null;
        if (opsList != null)
            for (JsonNode op : opsList)          // a set_input op names the checkpoint as its value
                if ("set_input".equals(op.path("op").asText()) && "ckpt_name".equals(op.path("input").asText())
                        && !op.path("value").asText("").isBlank())
                    checkpoint = op.path("value").asText();
        java.util.regex.Matcher m = CKPT_NAME.matcher("");
        if (checkpoint == null && !workflow.isBlank()) {
            try {
                m = CKPT_NAME.matcher(Files.readString(mgr.workflowsDir.resolve(workflow)));
                if (m.find()) checkpoint = m.group(1);
            } catch (Exception ignored) { /* the note just omits the checkpoint */ }
        }
        List<String> parts = new ArrayList<>();
        if (!workflow.isBlank()) parts.add("workflow " + workflow);
        if (checkpoint != null) parts.add("checkpoint " + checkpoint);
        // Describe the settings as the worker will apply them, not as the agent happened to spell them.
        parts.addAll(WorkflowParams.describe(WorkflowParams.normalize(args.path("params")).normalized()));
        JsonNode loras = args.path("loras");
        if (loras.isArray() && loras.size() > 0) {
            List<String> names = new ArrayList<>();
            loras.forEach(l -> names.add(l.path("name").asText("?")));
            parts.add("LoRAs " + String.join(", ", names));
        }
        String prompt = args.path("prompt").asText("");
        String negative = args.path("negative").asText("").strip();
        String why = args.path("why").asText("").strip();
        String problems = lastImageProblems();
        return problems
                + (why.isEmpty() ? "" : (problems.isEmpty() ? "" : "What I am changing: ") + why + "\n\n")
                + "Submitting the generation" + (parts.isEmpty() ? "" : ": " + String.join(", ", parts))
                + (prompt.isBlank() ? "" : "\n\nPrompt: " + prompt)
                + changedLine(args)
                + "\n" + negativeNote(negative, workflow);
    }

    /** One-line description of a tool call for the user, or null when it needs none. */
    private String statusFor(String toolName, String argsJson) {
        JsonNode args;
        try { args = mgr.mapper.readTree(argsJson); } catch (Exception e) { args = mgr.mapper.createObjectNode(); }
        return switch (toolName) {
            case "get_available_models" -> "Checking the installed models…";
            case "get_workflow"         -> "Reading the workflow " + args.path("name").asText("") + "…";
            case "search_web"           -> "Searching the web: " + args.path("query").asText("");
            case "install_model"        -> "Installing " + args.path("filename").asText("a model") + "…";
            case "check_system_status"  -> "Checking system status…";
            case "validate_workflow"    -> "Validating the workflow…";
            case "submit_generation"    -> describeSubmission(args);
            case "wait_for_result"      -> "Rendering and scoring…";
            case "record_assessment"    -> "Recording my assessment…";
            default -> null;
        };
    }

    private String executeToolCall(String toolName, String argsJson, List<ObjectNode> conversation, int conversationBase) {
        log.info("Tool call [" + conversationId.substring(0, 8) + "]: " + toolName
                + (argsJson.length() > 2 ? " " + argsJson.substring(0,
                        Math.min("submit_generation".equals(toolName) ? 900 : 120, argsJson.length())) : ""));
        String status = statusFor(toolName, argsJson);
        if (status != null) announce(status);
        return switch (toolName) {
            case "record_assessment"  -> executeRecordAssessment(argsJson);
            case "get_available_models" -> executeGetAvailableModels();
            case "get_workflow"       -> executeGetWorkflow(argsJson);
            case "install_model"      -> {
                String block = checkInstallApproval(argsJson, conversation, conversationBase);
                if (block != null) yield block;
                yield executeInstallModel(argsJson);
            }
            case "wait_for_download"  -> executeWaitForDownload(argsJson);
            case "search_web"         -> executeSearchWeb(argsJson);
            case "get_system_prompt"  -> readSystemPrompt();
            case "update_system_prompt" -> executeUpdateSystemPrompt(argsJson, conversation, conversationBase);
            case "check_system_status"  -> executeCheckSystemStatus();
            case "validate_workflow"    -> executeValidateWorkflow(argsJson);
            case "submit_generation"    -> executeSubmitGeneration(argsJson);
            case "wait_for_result"      -> executeWaitForResult(argsJson);
            default -> "Unknown tool: " + toolName;
        };
    }

    private Set<String> fetchInstalledCheckpoints() {
        try {
            JsonNode info = mgr.comfyuiClient.get().uri("/object_info/CheckpointLoaderSimple")
                    .retrieve().body(JsonNode.class);
            JsonNode list = info.path("CheckpointLoaderSimple").path("input")
                    .path("required").path("ckpt_name").path(0);
            Set<String> names = new java.util.HashSet<>();
            if (list.isArray()) list.forEach(n -> names.add(n.asText()));
            return names;
        } catch (Exception e) {
            return Set.of();
        }
    }

    private String validateCheckpointGraphOps(JsonNode decision) {
        JsonNode graphOps = decision.path("generate_graph_ops");

        // Check whether the model specified a checkpoint in graph_ops
        String requestedCheckpoint = null;
        if (graphOps.isArray()) {
            for (JsonNode op : graphOps) {
                if (!"set_input".equals(op.path("op").asText())) continue;
                if (!"ckpt_name".equals(op.path("input").asText())) continue;
                String v = op.path("value").asText("");
                if (!v.isBlank()) { requestedCheckpoint = v; break; }
            }
        }

        Set<String> installed = fetchInstalledCheckpoints();

        if (requestedCheckpoint != null && !installed.contains(requestedCheckpoint)) {
            return "[GENERATION ERROR]\n" +
                   "Checkpoint '" + requestedCheckpoint + "' is not installed.\n" +
                   "Installed checkpoints: " + installed + "\n" +
                   "Call get_available_models() to see what is actually available, " +
                   "then retry your generate decision using a set_input with an installed checkpoint name.";
        }

        if (installed.isEmpty()) {
            return "[GENERATION ERROR]\n" +
                   "No checkpoints are installed. You cannot generate without one.\n" +
                   "Follow the install_model protocol: call get_available_models() to confirm, " +
                   "call search_web to find the right checkpoint for the user's creative goal, " +
                   "propose ONE specific model with repo_id and filename, then call await_input " +
                   "to get explicit user approval before calling install_model.";
        }

        return null;
    }

    private String executeCheckSystemStatus() {
        StringBuilder sb = new StringBuilder("=== SYSTEM STATUS ===\n\n");

        // ComfyUI health and queue
        try {
            mgr.comfyuiClient.get().uri("/system_stats").retrieve().body(JsonNode.class);
            sb.append("ComfyUI: UP\n");
            try {
                JsonNode queue = mgr.comfyuiClient.get().uri("/queue").retrieve().body(JsonNode.class);
                sb.append("  Queue running: ").append(queue.path("queue_running").size()).append("\n");
                sb.append("  Queue pending: ").append(queue.path("queue_pending").size()).append("\n");
            } catch (Exception e) {
                sb.append("  Queue status unavailable: ").append(e.getMessage()).append("\n");
            }
        } catch (Exception e) {
            sb.append("ComfyUI: DOWN - ").append(e.getMessage()).append("\n");
            sb.append("  This means no images can be generated until ComfyUI is restarted.\n");
        }

        // Pending generations in DB
        try {
            Integer pending = mgr.jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pending_generations", Map.of(), Integer.class);
            sb.append("Pending generations in DB: ").append(pending).append("\n");
            if (pending != null && pending > 0) {
                List<Map<String, Object>> stuck = mgr.jdbc.queryForList(
                        "SELECT image_uuid, created_at FROM pending_generations ORDER BY created_at LIMIT 3",
                        Map.of());
                stuck.forEach(r -> sb.append("  - ").append(r.get("image_uuid"))
                        .append(" (since ").append(r.get("created_at")).append(")\n"));
            }
        } catch (Exception e) {
            sb.append("DB pending_generations unavailable: ").append(e.getMessage()).append("\n");
        }

        // Recent pipeline log warnings/errors
        try {
            Path logFile = Path.of("/tmp/ai-loop/pipeline.log");
            if (Files.exists(logFile)) {
                List<String> lines = Files.readAllLines(logFile);
                List<String> errors = lines.stream()
                        .filter(l -> l.contains(" WARN ") || l.contains(" ERROR "))
                        .collect(Collectors.toList());
                int start = Math.max(0, errors.size() - 5);
                sb.append("Recent pipeline warnings/errors:\n");
                if (errors.isEmpty()) {
                    sb.append("  (none)\n");
                } else {
                    errors.subList(start, errors.size())
                            .forEach(l -> sb.append("  ").append(l.trim()).append("\n"));
                }
            } else {
                sb.append("Pipeline log not found at /tmp/ai-loop/pipeline.log\n");
            }
        } catch (Exception e) {
            sb.append("Pipeline log read error: ").append(e.getMessage()).append("\n");
        }

        return sb.toString();
    }

    private String executeGetAvailableModels() {
        try {
            StringBuilder sb = new StringBuilder();
            appendModelList(sb, "Checkpoints", "/object_info/CheckpointLoaderSimple",
                    "CheckpointLoaderSimple", "ckpt_name",
                    "  (none - install a checkpoint via install_model)\n");
            appendModelList(sb, "LoRAs",       "/object_info/LoraLoader",
                    "LoraLoader",             "lora_name",   "  (none installed)\n");
            appendModelList(sb, "ControlNets", "/object_info/ControlNetLoader",
                    "ControlNetLoader",       "control_net_name", "  (none installed)\n");
            appendModelList(sb, "VAEs",        "/object_info/VAELoader",
                    "VAELoader",              "vae_name",    "  (none installed)\n");
            appendModelList(sb, "UNETs (Flux)", "/object_info/UNETLoader",
                    "UNETLoader",             "unet_name",   null);
            sb.append("Available workflows: ").append(
                    listWorkflowNames().isEmpty() ? "(none)" : String.join(", ", listWorkflowNames())).append("\n");
            return sb.toString();
        } catch (Exception e) {
            return "Error querying models: " + e.getMessage();
        }
    }

    private void appendModelList(StringBuilder sb, String label, String uri,
                                  String nodeClass, String inputField, String emptyMsg) {
        try {
            JsonNode info = mgr.comfyuiClient.get().uri(uri).retrieve().body(JsonNode.class);
            JsonNode list = info.path(nodeClass).path("input").path("required").path(inputField).path(0);
            if (list.isArray() && list.size() > 0) {
                sb.append(label).append(":\n");
                for (JsonNode item : list) sb.append("  ").append(item.asText()).append("\n");
            } else if (emptyMsg != null) {
                sb.append(label).append(":\n").append(emptyMsg);
            }
        } catch (Exception e) {
            if (emptyMsg != null) sb.append(label).append(": (unreachable)\n");
        }
    }

    private String executeGetWorkflow(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String name = args.path("name").asText("").strip();
            if (name.isEmpty()) return "Error: name is required";
            Path wfPath = mgr.workflowsDir.resolve(name);
            if (!Files.exists(wfPath)) {
                return "Workflow '" + name + "' not found. Available: " + String.join(", ", listWorkflowNames());
            }
            JsonNode wf = mgr.mapper.readTree(Files.readString(wfPath));
            StringBuilder sb = new StringBuilder("Workflow: " + name + "\nNodes:\n");
            List<String> nodeIds = new ArrayList<>();
            wf.fieldNames().forEachRemaining(nodeIds::add);
            nodeIds.sort((a, b) -> {
                try { return Integer.compare(Integer.parseInt(a), Integer.parseInt(b)); }
                catch (NumberFormatException e) { return a.compareTo(b); }
            });
            for (String nodeId : nodeIds) {
                JsonNode node = wf.get(nodeId);
                String ct    = node.path("class_type").asText("?");
                String title = node.path("_meta").path("title").asText("");
                sb.append(String.format("  \"%s\"  %s%s%n", nodeId, ct,
                        title.isBlank() ? "" : "  [" + title + "]"));
                node.path("inputs").fields().forEachRemaining(e -> {
                    if (!e.getValue().isArray())
                        sb.append(String.format("         %s = %s%n", e.getKey(), e.getValue().asText()));
                });
            }
            return sb.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private String executeValidateWorkflow(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String workflowName = args.path("workflow").asText("").strip();
            JsonNode graphOps   = listArg(args.path("graph_ops"));   // a list sent as JSON text is read as a list
            if (graphOps == null)
                return "[BAD GRAPH_OPS] `graph_ops` must be a JSON array of op objects. Got: "
                        + abbreviate(args.path("graph_ops").toString(), 200);

            if (workflowName.isEmpty()) return "Error: workflow name is required";
            Path wfPath = mgr.workflowsDir.resolve(workflowName);
            if (!Files.exists(wfPath)) {
                return "Error: workflow '" + workflowName + "' not found. Available: "
                        + String.join(", ", listWorkflowNames());
            }
            JsonNode workflow = mgr.mapper.readTree(Files.readString(wfPath));

            List<String> errors   = new ArrayList<>();
            List<String> warnings = new ArrayList<>();

            if (graphOps.isArray()) {
                Set<String> installed = fetchInstalledCheckpoints();
                for (JsonNode op : graphOps) {
                    String opType = op.path("op").asText("");
                    switch (opType) {
                        case "set_input" -> {
                            String nodeId    = op.path("id").asText("");
                            String nodeClass = op.path("class_type").asText("");
                            String inputKey  = op.path("input").asText("");
                            JsonNode value   = op.path("value");

                            if (!nodeId.isBlank() && !workflow.has(nodeId))
                                errors.add("set_input: node id '" + nodeId + "' does not exist");
                            if (!nodeClass.isBlank()) {
                                boolean found = false;
                                for (JsonNode n : workflow)
                                    if (nodeClass.equals(n.path("class_type").asText(""))) { found = true; break; }
                                if (!found) errors.add("set_input: no node with class_type '" + nodeClass + "' in workflow");
                            }
                            if ("ckpt_name".equals(inputKey) && value.isTextual()) {
                                String ckpt = value.asText();
                                if (!installed.contains(ckpt))
                                    errors.add("set_input: ckpt_name '" + ckpt + "' is not installed. Installed: " + installed);
                            }
                        }
                        case "rewire" -> {
                            String nodeId = op.path("id").asText("");
                            if (!nodeId.isBlank() && !workflow.has(nodeId))
                                errors.add("rewire: node id '" + nodeId + "' does not exist");
                            JsonNode to = op.path("to");
                            if (to.isArray() && to.size() >= 1) {
                                String targetId = to.get(0).asText("");
                                if (!targetId.isBlank() && !workflow.has(targetId))
                                    warnings.add("rewire: connection target '" + targetId + "' not yet in workflow (may be added by add_node)");
                            }
                        }
                        case "remove_node" -> {
                            String nodeId = op.path("id").asText("");
                            if (!nodeId.isBlank() && !workflow.has(nodeId))
                                warnings.add("remove_node: node id '" + nodeId + "' not found (already absent)");
                        }
                        case "add_node" -> {
                            if (!op.has("class_type"))
                                errors.add("add_node: class_type is required");
                        }
                        default -> warnings.add("Unknown op type: '" + opType + "'");
                    }
                }
            }

            StringBuilder sb = new StringBuilder();
            if (errors.isEmpty()) {
                sb.append("VALID - graph ops check passed\n\n");
            } else {
                sb.append("INVALID - ").append(errors.size()).append(" error(s) found. Fix before submitting:\n");
                errors.forEach(e -> sb.append("  ERROR: ").append(e).append("\n"));
                sb.append("\n");
            }
            if (!warnings.isEmpty()) {
                warnings.forEach(w -> sb.append("  WARN: ").append(w).append("\n"));
                sb.append("\n");
            }

            // Show the workflow node inventory so the model can reason about the final graph
            sb.append("Workflow '").append(workflowName).append("' node inventory:\n");
            List<String> nodeIds = new ArrayList<>();
            workflow.fieldNames().forEachRemaining(nodeIds::add);
            nodeIds.sort((a, b) -> {
                try { return Integer.compare(Integer.parseInt(a), Integer.parseInt(b)); }
                catch (NumberFormatException e) { return a.compareTo(b); }
            });
            for (String nodeId : nodeIds) {
                JsonNode node = workflow.get(nodeId);
                if (!node.has("class_type")) continue;
                String ct    = node.path("class_type").asText("");
                String title = node.path("_meta").path("title").asText("");
                sb.append(String.format("  [%s] %s%s%n", nodeId, ct, title.isBlank() ? "" : " (\"" + title + "\")"));
                JsonNode inputs = node.path("inputs");
                for (String key : new String[]{"ckpt_name", "width", "height", "steps", "cfg",
                        "sampler_name", "scheduler", "lora_name", "control_net_name"}) {
                    if (inputs.has(key) && !inputs.get(key).isArray())
                        sb.append(String.format("         %s = %s%n", key, inputs.get(key).asText()));
                }
            }

            return sb.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static boolean isAffirmative(String text) {
        String t = text.toLowerCase().strip().replaceAll("[^a-z ]", "");
        return t.equals("yes") || t.equals("yeah") || t.equals("yep") || t.equals("ok")
            || t.equals("okay") || t.equals("sure") || t.equals("go ahead") || t.equals("go for it")
            || t.equals("approved") || t.equals("approve") || t.equals("do it") || t.equals("proceed")
            || t.startsWith("yes ") || t.startsWith("ok ") || t.startsWith("sure ") || t.startsWith("yeah ");
    }

    // Returns the text of the prior assistant proposal if the user's current message is an affirmative
    // response to an explicit install proposal (one that asked for "approval") in the last assistant turn.
    private String findPendingInstallProposal(List<ObjectNode> messages, String userText) {
        if (!isAffirmative(userText)) return null;
        // Walk backwards: skip the last user message, find the last assistant message before it
        for (int i = messages.size() - 1; i >= 0; i--) {
            String role = messages.get(i).path("role").asText("");
            if ("user".equals(role)) continue;
            if ("assistant".equals(role)) {
                String content = messages.get(i).path("content").asText("").toLowerCase();
                if ((content.contains("install") || content.contains("download"))
                        && content.contains("approval")) {
                    return messages.get(i).path("content").asText("");
                }
            }
            break;
        }
        return null;
    }

    private String checkInstallApproval(String argsJson, List<ObjectNode> conversation, int conversationBase) {
        JsonNode args;
        try { args = mgr.mapper.readTree(argsJson); } catch (Exception e) { return null; }
        String filename = args.path("filename").asText("").strip().toLowerCase();
        String repoId   = args.path("repo_id").asText("").strip().toLowerCase();
        if (filename.isEmpty()) return null;
        // Strip extension for looser matching ("realistic_vision_v6.0_nv_b1" in "Realistic_Vision_V6.0...")
        String stem = filename.contains(".") ? filename.substring(0, filename.lastIndexOf('.')).toLowerCase() : filename;

        // Only look at messages that predate this reasoning loop (i.e., messages that were
        // actually delivered to the user in a prior turn and saved to the DB).
        // Messages added during THIS loop iteration do not count as user-approved proposals.
        for (int i = 0; i < Math.min(conversationBase, conversation.size()); i++) {
            ObjectNode msg = conversation.get(i);
            if (!"assistant".equals(msg.path("role").asText(""))) continue;
            if (msg.has("tool_calls")) continue;
            String content = msg.path("content").asText("").toLowerCase();
            if (content.isEmpty()) continue;
            if (content.contains(stem) || (!repoId.isEmpty() && content.contains(repoId))) {
                return null; // prior proposal found — approved
            }
        }
        return "[INSTALL BLOCKED]\n" +
               "You called install_model without first proposing the model to the user.\n" +
               "You MUST call await_input with a message that describes the model you want to install " +
               "(name, source repo, approximate size, and why it suits the user's request) " +
               "and ask for explicit approval. Only call install_model after the user approves.\n" +
               "Propose the model now.";
    }

    private String executeInstallModel(String argsJson) {
        try {
            JsonNode args    = mgr.mapper.readTree(argsJson);
            String repoId    = args.path("repo_id").asText("").strip();
            String filename  = args.path("filename").asText("").strip();
            String modelType = args.path("model_type").asText("checkpoint").strip();
            if (repoId.isEmpty() || filename.isEmpty()) return "Error: repo_id and filename are required";

            // Validate file exists on HuggingFace before starting download
            String hfUrl = "https://huggingface.co/" + repoId + "/resolve/main/" + filename;
            try {
                HttpClient hc = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.ALWAYS)
                        .connectTimeout(Duration.ofSeconds(15))
                        .build();
                HttpResponse<Void> resp = hc.send(
                        HttpRequest.newBuilder()
                                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                .uri(URI.create(hfUrl))
                                .timeout(Duration.ofSeconds(30))
                                .build(),
                        HttpResponse.BodyHandlers.discarding());
                int status = resp.statusCode();
                if (status == 404) {
                    return "Error: file not found on HuggingFace - " + repoId + "/" + filename +
                           " returned 404. Call search_web to find the correct repo and filename.";
                }
                if (status >= 400) {
                    return "Error: HuggingFace returned HTTP " + status + " for " + repoId + "/" + filename +
                           ". Call search_web to verify the correct repo and filename.";
                }
                long contentLength = resp.headers().firstValue("content-length")
                        .map(Long::parseLong).orElse(-1L);
                if (contentLength > 0 && contentLength < 1_000_000) {
                    return "Error: " + repoId + "/" + filename + " is only " + contentLength +
                           " bytes - this is not a model file (pointer or error page). " +
                           "Call search_web to find the correct filename.";
                }
                downloadExpectedSizes.put(filename, contentLength);
            } catch (Exception e) {
                log.warning("Pre-download HEAD check failed for " + repoId + "/" + filename + ": " + e.getMessage());
                // Continue anyway - network issue, not a bad file
            }

            String subdir = switch (modelType) {
                case "lora"  -> "loras";
                case "vae"   -> "vae";
                case "unet"  -> "unet";
                case "clip"  -> "clip";
                case "t5"    -> "t5";
                default      -> "checkpoints";
            };
            Path destDir = mgr.comfyuiModelsDir.resolve(subdir);
            Files.createDirectories(destDir);

            downloadDestDirs.put(filename, destDir);

            new ProcessBuilder("hf", "download", repoId, filename, "--local-dir", destDir.toString())
                    .redirectOutput(new java.io.File("/tmp/ai-loop/model-download.log"))
                    .redirectErrorStream(true)
                    .start();

            log.info("Model download started: " + repoId + "/" + filename + " -> " + destDir);
            mgr.chatBroadcast.sendChunk(conversationId,
                    "Downloading **" + filename + "** from `" + repoId + "`...");
            return "Download started: " + filename + " -> " + destDir +
                   ". Call wait_for_download(\"" + filename + "\") now.";
        } catch (Exception e) {
            return "Error starting download: " + e.getMessage();
        }
    }

    private String executeWaitForDownload(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String filename = args.path("filename").asText("").strip();
            if (filename.isEmpty()) return "Error: filename is required";

            long deadlineMs = System.currentTimeMillis() + 10 * 60 * 1000L;
            int tick = 0;
            while (System.currentTimeMillis() < deadlineMs) {
                // The bar is redrawn four times a second (it only reads the size of the partial file); the
                // directory scan that looks for the finished file is dearer, so it runs once a second.
                if (tick % 4 == 0) {
                    try (var stream = Files.walk(mgr.comfyuiModelsDir, 3)) {
                        Optional<Path> found = stream
                                .filter(p -> p.getFileName().toString().equals(filename))
                                .findFirst();
                        if (found.isPresent() && found.get().toFile().length() > 10_000_000) {
                            downloadExpectedSizes.remove(filename);
                            downloadDestDirs.remove(filename);
                            log.info("wait_for_download: " + filename + " ready");
                            // The last poll may have caught the file part-way; show it as complete.
                            String done = humanBytes(found.get().toFile().length());
                            mgr.chatBroadcast.sendProgress(conversationId, String.format(
                                    "**%s** - %s / %s [%s] 100%%", filename, done, done, "#".repeat(20)));
                            mgr.chatBroadcast.sendChunk(conversationId, "**" + filename + "** is ready.");
                            return "Ready: " + filename + " found. Call get_available_models() and proceed.";
                        }
                    } catch (Exception e) {
                        log.warning("wait_for_download scan: " + e.getMessage());
                    }
                }
                tick++;
                mgr.chatBroadcast.sendProgress(conversationId, buildProgressText(filename, tick / 4));
                Thread.sleep(250);
            }
            return "Timeout: " + filename + " did not appear within 10 minutes.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Interrupted while waiting for download.";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private String buildProgressText(String filename, long elapsedSec) {
        Path destDir = downloadDestDirs.get(filename);
        long total = downloadExpectedSizes.getOrDefault(filename, 0L);
        long downloaded = 0;

        if (destDir != null) {
            Path cacheDir = destDir.resolve(".cache/huggingface/download");
            if (Files.isDirectory(cacheDir)) {
                try (var ls = Files.list(cacheDir)) {
                    // hf CLI stores the partial file with a hashed name; match any .incomplete
                    Optional<Path> partial = ls
                            .filter(p -> p.getFileName().toString().endsWith(".incomplete"))
                            .findFirst();
                    if (partial.isPresent()) downloaded = Files.size(partial.get());
                } catch (Exception ignored) {}
            }
        }

        if (total > 0 && downloaded > 0) {
            double pct = Math.min(100.0, (double) downloaded / total * 100.0);
            int filled = (int) (pct / 5.0);
            String bar = "#".repeat(filled) + ".".repeat(20 - filled);
            return String.format("**%s** - %s / %s [%s] %.1f%%",
                    filename, humanBytes(downloaded), humanBytes(total), bar, pct);
        } else if (total > 0) {
            return String.format("**%s** - %s total, %ds elapsed",
                    filename, humanBytes(total), elapsedSec);
        } else {
            return String.format("**%s** - %ds elapsed", filename, elapsedSec);
        }
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1_048_576L) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1_073_741_824L) return String.format("%.1f MB", bytes / 1_048_576.0);
        return String.format("%.2f GB", bytes / 1_073_741_824.0);
    }

    private String executeSearchWeb(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String query = args.path("query").asText("").strip();
            if (query.isEmpty()) return "Error: query is required";

            JsonNode result = mgr.searxngClient.get()
                    .uri(u -> u.path("/search")
                            .queryParam("q", query)
                            .queryParam("format", "json")
                            .queryParam("language", "en")
                            .queryParam("categories", "general")
                            .build())
                    .retrieve().body(JsonNode.class);

            JsonNode results = result.path("results");
            if (!results.isArray() || results.isEmpty()) return "No results found for: " + query;

            StringBuilder sb = new StringBuilder("Web search results for: ").append(query).append("\n\n");
            int count = Math.min(5, results.size());
            for (int i = 0; i < count; i++) {
                JsonNode r = results.get(i);
                sb.append(i + 1).append(". ").append(r.path("title").asText("")).append("\n");
                sb.append("   ").append(r.path("url").asText("")).append("\n");
                String content = r.path("content").asText("").strip();
                if (!content.isEmpty()) sb.append("   ").append(content).append("\n");
                sb.append("\n");
            }
            return sb.toString();
        } catch (Exception e) {
            log.warning("search_web failed: " + e.getMessage());
            return "Search failed: " + e.getMessage();
        }
    }

    /** The change to the agent's system prompt that is waiting for the user's approval, or null. */
    private String pendingPromptUpdate;

    /**
     * Two steps. With `content` nothing is written: the pipeline keeps the text and shows the user a diff.
     * With confirm=true the kept text is written, but only if the user's own latest message approves it.
     */
    private String executeUpdateSystemPrompt(String argsJson, List<ObjectNode> conversation, int conversationBase) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String content = args.path("content").asText("").strip();
            boolean confirm = args.path("confirm").asBoolean(false) || "true".equalsIgnoreCase(args.path("confirm").asText(""));
            if (!content.isEmpty()) {
                String current = readSystemPrompt();
                pendingPromptUpdate = content;
                String shown = "I would like to change my own system prompt. Nothing has been changed yet. This is the "
                        + "change, line by line (- removed, + added):\n\n```diff\n"
                        + PromptUpdateApproval.diff(current, content, 150) + "\n```\n\nReply \"approve\" to apply "
                        + "exactly this, or tell me what to change.";
                saveChatMessage(null, "assistant", shown);
                mgr.chatBroadcast.sendAgentMessage(conversationId, shown);
                return "[AWAITING APPROVAL] The proposal has been shown to the user and nothing was changed. Call "
                        + "await_input asking the user to approve. Apply it only after they approve in their own "
                        + "message, by calling update_system_prompt with confirm=true.";
            }
            if (!confirm) return "Error: give `content` to propose a change, or confirm=true to apply an approved one";
            if (pendingPromptUpdate == null)
                return "Error: there is no proposed change to apply. Propose one first, with `content`.";
            String latest = latestUserMessage(conversation, conversationBase);
            if (!PromptUpdateApproval.approves(latest))
                return "[NOT APPROVED] The user's latest message does not approve the change, so it was not applied. "
                        + "Ask the user; do not try to apply it again until they approve.";
            String approved = pendingPromptUpdate;
            pendingPromptUpdate = null;
            Files.writeString(mgr.systemPromptPath, approved);
            log.info("System prompt updated with the user's approval (" + approved.length() + " chars)");
            if (!conversation.isEmpty()) {
                String ctx = conversation.get(0).path("content").asText("");
                int sep = ctx.indexOf("\n\n=== CURRENT CONTEXT");
                conversation.get(0).put("content", sep >= 0 ? approved + ctx.substring(sep) : approved);
            }
            return "System prompt updated with the user's approval. Call get_system_prompt to verify.";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /** The user's own latest message among those delivered before this turn's tool loop, or "". */
    private static String latestUserMessage(List<ObjectNode> conversation, int conversationBase) {
        for (int i = Math.min(conversationBase, conversation.size()) - 1; i >= 0; i--) {
            ObjectNode m = conversation.get(i);
            if (!"user".equals(m.path("role").asText("")) || !m.path("content").isTextual()) continue;
            String c = m.path("content").asText("");
            if (c.startsWith("[SCORING RESULT]") || c.startsWith("[EARLIER IMAGE")) continue;
            return c;
        }
        return "";
    }

    /**
     * Added to every refusal of a submission. A refused draft is never run and the user never sees it, but the
     * agent went on to describe its next change relative to that draft ("reduced the weight from 1.3 to 1.2")
     * when no attempt ever had 1.3. The user reads the note, so it must compare with what they saw.
     */
    private static final String REFUSED_DRAFT_NOTE = " This submission was refused: it was not run and the user "
            + "never saw it. When you submit again, describe what changed from the last attempt that actually ran "
            + "(the image the user saw), never from this refused draft.";

    /** A JSON array given as an array or as text holding one (and an empty string as an empty array), else null. */
    private JsonNode listArg(JsonNode v) {
        if (v == null || v.isNull()) return mgr.mapper.createArrayNode();
        if (v.isArray()) return v;
        if (v.isTextual()) {
            String t = v.asText().strip();
            if (t.isEmpty()) return mgr.mapper.createArrayNode();
            try {
                JsonNode parsed = mgr.mapper.readTree(t);
                return parsed != null && parsed.isArray() ? parsed : null;
            } catch (Exception e) { return null; }
        }
        return null;
    }

    private static String abbreviate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    // -- New tool: submit_generation --------------------------------------------

    private String executeSubmitGeneration(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            ObjectNode synth = mgr.mapper.createObjectNode();
            synth.put("decision", "generate");
            synth.put("generate_prompt",   args.path("prompt").asText(""));
            if (args.has("workflow"))   synth.put("generate_workflow", args.get("workflow").asText());
            if (args.has("model"))      synth.put("generate_model",    args.get("model").asText());
            if (args.has("params")) {
                WorkflowParams.Result wp = WorkflowParams.normalize(args.get("params"));
                if (!wp.problems().isEmpty())
                    return "[BAD PARAMS] " + String.join("; ", wp.problems()) + ". Settings are cfg, steps, sampler, "
                            + "scheduler, denoise (sampler) and width, height, batch_size (image size), either flat "
                            + "or as {\"KSampler\": {...}, \"EmptyLatentImage\": {...}}. Submit again with those.";
                synth.set("generate_params", wp.normalized());
            }
            // Every tool argument is declared as a string, so a list may arrive as JSON text. Read it as a
            // list or refuse it: an argument that is accepted and then ignored is a silent failure.
            for (String key : new String[]{"loras", "graph_ops"}) {
                if (!args.has(key)) continue;
                JsonNode list = listArg(args.get(key));
                if (list == null)
                    return "[BAD " + key.toUpperCase() + "] `" + key + "` must be a JSON array (for example "
                            + (key.equals("graph_ops")
                                ? "[{\"op\": \"set_input\", \"id\": \"4\", \"input\": \"ckpt_name\", \"value\": \"model.safetensors\"}]"
                                : "[{\"name\": \"file.safetensors\", \"strength_model\": 0.8, \"strength_clip\": 0.8}]")
                            + "), or omitted. Nothing was submitted. Got: " + abbreviate(args.get(key).toString(), 200);
                synth.set(key.equals("loras") ? "generate_loras" : "generate_graph_ops", list);
            }
            String negative = args.path("negative").asText("").strip();
            if (!negative.isEmpty()) {
                String problem = checkNegativeSupported(args.path("workflow").asText(""));
                if (problem != null) return problem;
                synth.put("generate_negative", negative);
            }

            String ckptError = validateCheckpointGraphOps(synth);
            if (ckptError != null) return ckptError;

            Map<String, String> state = queueNewGeneration(synth);
            if (state == null) return "Error: failed to queue generation. Call check_system_status() to investigate.";

            saveGenerationState(args);
            String imageUuid = state.get("image_uuid");
            String changed = changeFromLast(args);
            return mgr.mapper.createObjectNode()
                    .put("status", "submitted")
                    .put("image_uuid", imageUuid)
                    .put("message", "Generation submitted. Call wait_for_result(\"" + imageUuid + "\") to poll for the result."
                            + (changed.isEmpty() ? "" : " Changed from your last attempt: " + changed
                            + ". Each retry, check every term in the prompt and the negative: remove what is not "
                            + "helping, as well as adding what is missing."))
                    .toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    // -- What the request says an image must show -----------------------------------

    /**
     * Works out, in the background and from the user's own words, the short phrases each image is checked against,
     * keeps them, and tells the user what they are. A failure is reported to the user, not swallowed.
     */
    private void refreshRequestChecks() {
        Thread.ofVirtual().start(() -> {
            try {
                List<String> said = mgr.jdbc.queryForList(
                        "SELECT content FROM chat_messages WHERE conversation_id = :c AND role = 'user' " +
                        "AND COALESCE(kind, 'chat') NOT IN ('scoring', 'note') ORDER BY id",
                        Map.of("c", UUID.fromString(conversationId)), String.class);
                if (said.isEmpty()) return;
                ObjectNode checks = mgr.intentChecks.derive(said);
                List<String> before = mgr.jdbc.queryForList(
                        "SELECT checks::text FROM request_checks WHERE conversation_id = :c AND checks IS NOT NULL " +
                        "ORDER BY id DESC LIMIT 1", Map.of("c", UUID.fromString(conversationId)), String.class);
                if (!before.isEmpty() && mgr.mapper.readTree(before.get(0)).equals(checks)) return;   // nothing new to say
                mgr.jdbc.update("INSERT INTO request_checks (conversation_id, checks) VALUES (:c, :j)",
                        new MapSqlParameterSource().addValue("c", UUID.fromString(conversationId))
                                .addValue("j", pgJson(checks.toString())));
                announce("Image checks: from your words, each image will be compared with these (recorded only for "
                        + "now; nothing is rejected on it): " + IntentChecks.describe(checks) + ". Tell me if that is wrong.");
            } catch (Exception e) {
                log.severe("Could not work out the checks of " + conversationId + ": " + e);
                try {
                    mgr.jdbc.update("INSERT INTO request_checks (conversation_id, error) VALUES (:c, :e)",
                            Map.of("c", UUID.fromString(conversationId), "e", String.valueOf(e.getMessage())));
                } catch (Exception ignored) { /* already logged above */ }
                announce("Image checks: the step that works out what to compare each image with failed ("
                        + e.getMessage() + "). This is not the agent's doing. No setting check is recorded for now.");
            }
        });
    }

    // -- The workflow's state, carried from one submission to the next ------------

    private ObjectNode loadGenerationState() {
        try {
            List<String> rows = mgr.jdbc.queryForList(
                    "SELECT state::text FROM generation_state WHERE conversation_id = :c",
                    Map.of("c", UUID.fromString(conversationId)), String.class);
            if (rows.isEmpty()) return null;
            JsonNode n = mgr.mapper.readTree(rows.get(0));
            return n.isObject() ? (ObjectNode) n : null;
        } catch (Exception e) {
            log.severe("Could not read the workflow state of " + conversationId + ": " + e);
            return null;
        }
    }

    /** The submission with what it left out filled in from the last one. Unchanged if there is nothing to add. */
    private String inheritedArgs(String argsJson) {
        try {
            JsonNode a = mgr.mapper.readTree(argsJson);
            if (!a.isObject()) return argsJson;
            ObjectNode state = loadGenerationState();
            if (state == null) return argsJson;
            return GenerationState.inherit((ObjectNode) a, state, mgr.mapper).toString();
        } catch (Exception e) {
            log.severe("Could not carry the workflow state into the submission: " + e);
            return argsJson;
        }
    }

    private void saveGenerationState(JsonNode args) {
        try {
            if (!args.isObject()) return;
            ObjectNode state = GenerationState.stateOf((ObjectNode) args, mgr.mapper);
            mgr.jdbc.update("INSERT INTO generation_state (conversation_id, state) VALUES (:c, :s) "
                            + "ON CONFLICT (conversation_id) DO UPDATE SET state = EXCLUDED.state, updated_at = now()",
                    new MapSqlParameterSource().addValue("c", UUID.fromString(conversationId))
                            .addValue("s", pgJson(state.toString())));
        } catch (Exception e) {
            log.severe("Could not save the workflow state of " + conversationId + ": " + e);
        }
    }

    // -- Tool: record_assessment ------------------------------------------------

    private static double score(JsonNode args, String key) {
        double v = args.path(key).asDouble(Double.NaN);
        if (Double.isNaN(v)) {
            try { v = Double.parseDouble(args.path(key).asText("").strip()); }
            catch (NumberFormatException e) { return Double.NaN; }
        }
        return Math.max(0.0, Math.min(10.0, v));
    }

    private static String[] lines(JsonNode args, String key) {
        JsonNode n = args.path(key);
        List<String> out = new ArrayList<>();
        // This model sends a list as JSON text ("[\"a\", \"b\"]"): read it as the list it is.
        if (n.isTextual() && n.asText().strip().startsWith("[")) {
            try {
                JsonNode parsed = new ObjectMapper().readTree(n.asText());
                if (parsed.isArray()) n = parsed;
            } catch (Exception ignored) { /* not JSON after all: treat it as plain text below */ }
        }
        if (n.isArray()) {
            n.forEach(x -> out.add(x.asText()));
        } else {
            for (String s : n.asText("").split("\\R")) {
                String v = s.replaceFirst("^\\s*[-*\\d.)]+\\s+", "").strip();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return out.toArray(new String[0]);
    }

    private String executeRecordAssessment(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String imageUuid = args.path("image_uuid").asText("");
            if (imageUuid.isBlank()) return "Error: image_uuid is required";
            ObjectNode scores = mgr.mapper.createObjectNode();
            for (String dim : new String[]{"intent_adherence", "photorealism", "anatomical_coherence",
                    "interaction_plausibility", "lighting_consistency"}) {
                double v = score(args, dim);
                if (!Double.isNaN(v)) scores.put(dim, v);
                else if (!args.path(dim).asText("").isBlank())
                    return "Error: " + dim + " must be a number from 0 to 10, got '" + args.path(dim).asText() + "'";
            }
            if (!scores.has("intent_adherence"))
                return "Error: intent_adherence must be a number from 0 to 10";
            String[] issues = lines(args, "issues");
            // One paragraph is not a list: the pipeline counts problems, and shows them to the user.
            if (issues.length == 1 && issues[0].length() > 160)
                return "[ISSUES FORMAT] `issues` must be a list with ONE problem per line, and only problems: put nothing "
                        + "in it that is correct or acceptable (no \"which is good\"). You wrote a single long "
                        + "paragraph. Call record_assessment again with each problem on its own line.";
            String[] recs   = lines(args, "recommendations");
            int updated = mgr.jdbc.update(
                    "UPDATE images SET agent_scores = :scores, agent_issues = :issues, agent_recs = :recs " +
                    "WHERE image_uuid = :id",
                    new MapSqlParameterSource()
                            .addValue("scores", pgJson(mgr.mapper.writeValueAsString(scores)))
                            .addValue("issues", issues, java.sql.Types.ARRAY)
                            .addValue("recs",   recs,   java.sql.Types.ARRAY)
                            .addValue("id",     UUID.fromString(imageUuid)));
            if (updated == 0) return "Error: no image with image_uuid " + imageUuid;
            return "Assessment recorded for " + imageUuid + ". Now decide: call accept (with this image_uuid) if the "
                    + "image meets the intent, give_up if the budget is spent or it cannot be fixed, or call "
                    + "submit_generation with a REVISED prompt. Do not call wait_for_result again for this image.";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static org.postgresql.util.PGobject pgJson(String json) throws java.sql.SQLException {
        org.postgresql.util.PGobject o = new org.postgresql.util.PGobject();
        o.setType("jsonb");
        o.setValue(json);
        return o;
    }

    // -- Images in the agent's context ------------------------------------------
    // The agent looks at the generated image itself. Tool results cannot carry
    // images, so wait_for_result stages one here and the reasoning loop adds it as
    // a user message. Only the newest image is kept; earlier ones are replaced by
    // a placeholder, and nothing image-shaped is ever written to chat_messages.

    private ObjectNode pendingImageMessage = null;
    private String imageLoadError = null;   // why the last buildImageMessage failed, else null

    private static boolean hasImage(JsonNode message) {
        JsonNode c = message.path("content");
        if (!c.isArray()) return false;
        for (JsonNode part : c) if ("image_url".equals(part.path("type").asText())) return true;
        return false;
    }

    private void stripImages(List<ObjectNode> conversation) {
        for (int i = 0; i < conversation.size(); i++) {
            ObjectNode m = conversation.get(i);
            if (!hasImage(m)) continue;
            StringBuilder text = new StringBuilder();
            for (JsonNode part : m.path("content"))
                if ("text".equals(part.path("type").asText())) text.append(part.path("text").asText());
            ObjectNode stripped = mgr.mapper.createObjectNode().put("role", m.path("role").asText("user"));
            stripped.put("content", text + " [image removed from context]");
            conversation.set(i, stripped);
        }
    }

    private ObjectNode buildImageMessage(String imageUuid, String imagePath, String intent) {
        try {
            org.soxhlet.pipeline.service.ImageSource.Image image = mgr.images.fetch(imagePath);
            imageLoadError = null;
            String uri = "data:" + image.contentType() + ";base64,"
                    + java.util.Base64.getEncoder().encodeToString(image.bytes());
            ObjectNode msg = mgr.mapper.createObjectNode().put("role", "user");
            ArrayNode parts = msg.putArray("content");
            parts.add(mgr.mapper.createObjectNode().put("type", "image_url")
                    .set("image_url", mgr.mapper.createObjectNode().put("url", uri)));
            parts.add(mgr.mapper.createObjectNode().put("type", "text").put("text",
                    "This is the image for " + imageUuid + ". Compare it with what was asked for"
                    + (intent != null && !intent.isBlank() ? " (generation prompt: " + intent + ")" : "")
                    + ". Then call record_assessment."));
            return msg;
        } catch (Exception e) {
            imageLoadError = e.getClass().getSimpleName() + ": " + e.getMessage();
            return null;
        }
    }

    // -- New tool: wait_for_result ----------------------------------------------

    private String executeWaitForResult(String argsJson) {
        try {
            JsonNode args = mgr.mapper.readTree(argsJson);
            String imageUuid = args.path("image_uuid").asText("");
            if (imageUuid.isBlank()) return "Error: image_uuid is required";

            long deadlineMs = System.currentTimeMillis() + 600_000;

            while (System.currentTimeMillis() < deadlineMs) {
                // Scoring is complete once the images row exists
                List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                    "SELECT image_path, verdict, rejection_reason, clip_score, " +
                    "       north_star_similarity, prompt, session_uuid, critic::text AS critic, critic_error, " +
                    "       extract(epoch FROM now() - created_at) AS age_s " +
                    "FROM images WHERE image_uuid = :id",
                    Map.of("id", UUID.fromString(imageUuid)));

                if (!rows.isEmpty()) {
                    Map<String, Object> row = rows.get(0);
                    // The worker inserts a placeholder row as soon as the image is rendered; the scorer fills in the
                    // verdict a moment later. A row without a verdict has not been scored, whatever else it holds.
                    if (row.get("verdict") == null) {
                        double unscoredAgeS = row.get("age_s") == null ? 0 : ((Number) row.get("age_s")).doubleValue();
                        if (unscoredAgeS >= SCORE_WAIT_S)
                            return "[SCORING FAILED] The image " + imageUuid + " was rendered, but no scoring result "
                                    + "arrived within " + SCORE_WAIT_S + " seconds. The CLIP scorer may be down: call "
                                    + "check_system_status(). Do not treat this image as scored.";
                        if (userMessageWaiting()) return userMessageWaitingResult(imageUuid);
                        Thread.sleep(250);
                        continue;
                    }
                    if ("scoring_failed".equals(row.get("verdict")))
                        return "[SCORING FAILED] The image " + imageUuid + " was rendered but could not be scored: "
                                + row.get("rejection_reason") + ". Call check_system_status(). Do not treat this "
                                + "image as scored.";
                    boolean reviewPending = mgr.criticEnabled && "candidate".equals(row.get("verdict")) && row.get("critic") == null
                            && row.get("critic_error") == null;
                    double ageS = row.get("age_s") == null ? 0 : ((Number) row.get("age_s")).doubleValue();
                    if (reviewPending && ageS < CRITIC_WAIT_S) {
                        Thread.sleep(2_000);   // the independent review is still running
                        continue;
                    }
                    return buildWaitForResultResponse(imageUuid, row);
                }

                // The user has written: stop waiting so the loop can read it. The generation carries on.
                if (userMessageWaiting()) return userMessageWaitingResult(imageUuid);

                // Check if still in pipeline
                UUID imageUuidObj = UUID.fromString(imageUuid);
                boolean generating = !mgr.jdbc.queryForList(
                    "SELECT 1 FROM pending_generations WHERE image_uuid = :id",
                    Map.of("id", imageUuidObj), Integer.class).isEmpty();
                boolean scoring = !mgr.jdbc.queryForList(
                    "SELECT 1 FROM pending_scorings WHERE image_uuid = :id",
                    Map.of("id", imageUuidObj), Integer.class).isEmpty();
                boolean imageExists = !mgr.jdbc.queryForList(
                    "SELECT 1 FROM images WHERE image_uuid = :id",
                    Map.of("id", imageUuidObj), Integer.class).isEmpty();

                if (!generating && !scoring && !imageExists) {
                    return "[GENERATION FAILED]\nimage_uuid: " + imageUuid + "\n\n" +
                           "The generation did not produce an image. The job disappeared from all pipeline queues.\n" +
                           "Call check_system_status() to investigate (likely a bad checkpoint or workflow error).";
                }

                Thread.sleep(15_000);
            }

            return "Timeout: no scoring result after 10 minutes for " + imageUuid + ".\n" +
                   "Call check_system_status() to investigate whether ComfyUI or scoring pipeline is stuck.";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private String buildWaitForResultResponse(String imageUuid, Map<String, Object> row) {
        try {
            String imagePath = (String) row.get("image_path");
            String verdict = (String) row.get("verdict");
            String rejectionReason = (String) row.get("rejection_reason");
            if (verdict == null || row.get("clip_score") == null)
                return "[SCORING FAILED] The image " + imageUuid + " has no scoring result recorded.";
            double clipScore = ((Number) row.get("clip_score")).doubleValue();
            Double northStarSim = row.get("north_star_similarity") != null ? ((Number) row.get("north_star_similarity")).doubleValue() : null;
            String prompt = (String) row.get("prompt");
            String sessionUuid = row.get("session_uuid").toString();

            StringBuilder sb = new StringBuilder("[SCORING RESULT]\n");
            sb.append("image_uuid: ").append(imageUuid).append("\n");
            sb.append("verdict:    ").append(verdict).append("\n");
            if (rejectionReason != null) sb.append("rejected:   ").append(rejectionReason).append("\n");
            sb.append("\n");
            sb.append(String.format("CLIP score:       %.4f%n", clipScore));
            if (northStarSim != null) sb.append(String.format("North star sim:   %.4f%n", northStarSim));

            sb.append("\nGeneration prompt: ").append(prompt != null ? prompt : "").append("\n");

            if (sessionUuid != null && !sessionUuid.isBlank()) {
                try {
                    Budget budget = loadBudget(sessionUuid);
                    int retriesLeft = budget.maxRetries() - budget.retriesUsed();
                    if (INPAINTING_AVAILABLE)
                        sb.append(String.format("Budget remaining: %d retries, %d inpaints%n", retriesLeft,
                                budget.maxInpaints() - budget.inpaintsUsed()));
                    else
                        sb.append(String.format("Budget remaining: %d retries%n", retriesLeft));
                } catch (Exception ignored) {}
            }

            sb.append(reviewSection(row));

            List<RetryGuard.Attempt> attempts = loadAttempts();
            int at = -1;
            for (int k = 0; k < attempts.size(); k++) if (attempts.get(k).imageUuid().equals(imageUuid)) at = k;
            if (at > 0) {
                Double sim = attempts.get(at).similarityToPrevious();
                if (sim != null) {
                    sb.append(String.format("%nSimilarity to your previous attempt: %.2f%s%n", sim,
                            sim >= RetryGuard.SAME_PICTURE
                                    ? " (almost the same picture: your change had little effect)" : ""));
                }
            }

            if (imagePath != null && !"rejected".equals(verdict)) {
                pendingImageMessage = buildImageMessage(imageUuid, imagePath, prompt);
                if (pendingImageMessage != null) {
                    sb.append("\nThe image follows in the next message.\n");
                } else {
                    log.severe("Image for " + imageUuid + " could not be loaded from " + imagePath
                            + (imageLoadError != null ? ": " + imageLoadError : ""));
                    sb.append("\n[IMAGE UNAVAILABLE] The image file could not be loaded, so you cannot see it")
                      .append(imageLoadError != null ? " (" + imageLoadError + ")" : "").append(".\n")
                      .append("Do NOT call record_assessment and do NOT accept an image you have not seen. ")
                      .append("You decide what happens next: call wait_for_result again to retry loading it, ")
                      .append("call check_system_status() to look for the cause, resubmit the generation, ")
                      .append("or tell the user what went wrong and ask what they want.\n");
                }
            }

            // Save scoring result to chat history
            String workflowId = workflowState != null ? workflowState.get("workflow_id") : null;
            saveChatMessage(workflowId, "user", sb.toString(), "scoring");

            return sb.toString();
        } catch (Exception e) {
            return "Error building result: " + e.getMessage();
        }
    }

    // -- Conversation building --------------------------------------------------

    private List<ObjectNode> buildConversation(String convId) {
        return buildConversation(convId, null);
    }

    private List<ObjectNode> buildConversation(String convId, String extraUserMessage) {
        String system = readSystemPrompt() + "\n\n" + buildContextBlock();
        String memory = loadConversationMemory(convId);
        if (memory != null) system += "\n\n" + memory;
        List<ObjectNode> messages = new ArrayList<>();
        messages.add(mgr.mapper.createObjectNode().put("role", "system").put("content", system));

        if (convId != null) {
            List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                    "SELECT role, content, kind FROM (" +
                    "  SELECT role, content, kind, created_at FROM chat_messages " +
                    "  WHERE conversation_id = :convId " +
                    "  ORDER BY created_at DESC LIMIT 60" +
                    ") sub ORDER BY created_at ASC",
                    Map.of("convId", UUID.fromString(convId)));
            for (Map<String, Object> row : rows) {
                String kind = (String) row.get("kind");
                if ("note".equals(kind)) continue;   // progress notes are for the user, not for the next judgement
                String content = (String) row.get("content");
                if ("scoring".equals(kind)) content = ContextIsolation.compactScoringResult(content);
                messages.add(mgr.mapper.createObjectNode()
                        .put("role",    (String) row.get("role"))
                        .put("content", content));
            }
        }

        if (extraUserMessage != null) {
            messages.add(mgr.mapper.createObjectNode().put("role", "user").put("content", extraUserMessage));
        }
        return messages;
    }

    private String buildContextBlock() {
        StringBuilder sb = new StringBuilder("=== CURRENT CONTEXT =============================================\n");

        String northStar = mgr.contextService.northStar();
        if (northStar != null) sb.append("North star:\n").append(northStar).append("\n\n");

        String wfId = workflowState != null ? workflowState.get("workflow_id") : null;
        String sessionDir = mgr.contextService.sessionDirection(wfId);
        if (sessionDir != null) sb.append("Session direction:\n").append(sessionDir).append("\n\n");

        String taste = mgr.contextService.tasteSynthesis(wfId);
        if (taste != null) sb.append("Taste synthesis:\n").append(taste).append("\n\n");

        List<String> workflows = listWorkflowNames();
        sb.append("Available workflows: ").append(
                workflows.isEmpty() ? "(none in loop/workflows/)" : String.join(", ", workflows)).append("\n");

        // Accept thresholds — loaded from config.yaml each call, not hardcoded.
        sb.append(String.format("Accept threshold: CLIP >= %.2f (a coarse category check; you judge the rest by looking at the image)%n",
                mgr.cfg.getDecisions().getAcceptClipMin()));
        return sb.toString();
    }

    // -- New generation ---------------------------------------------------------

    private Map<String, String> queueNewGeneration(JsonNode decision) {
        try {
            String workflowName = ConversationAgentManager.nullIfBlank(decision.path("generate_workflow").asText(""));
            if (workflowName == null) {
                List<String> available = listWorkflowNames();
                if (available.isEmpty()) { log.warning("No workflows available"); return null; }
                workflowName = available.get(0);
            }
            Path workflowPath = mgr.workflowsDir.resolve(workflowName);
            if (!Files.exists(workflowPath)) { log.warning("Workflow not found: " + workflowPath); return null; }

            String prompt    = decision.path("generate_prompt").asText("").strip();
            String modelType = decision.path("generate_model").asText("auto");
            JsonNode params  = decision.has("generate_params")    ? decision.get("generate_params")    : mgr.mapper.createObjectNode();
            JsonNode loras   = decision.has("generate_loras")     ? decision.get("generate_loras")     : mgr.mapper.createArrayNode();
            JsonNode graphOps = decision.has("generate_graph_ops") ? decision.get("generate_graph_ops") : mgr.mapper.createArrayNode();

            if (workflowState == null || !workflowPath.toString().equals(workflowState.get("workflow_path"))) {
                String label = workflowName.replace(".json", "").replace("_", " ");
                label = Character.toUpperCase(label.charAt(0)) + label.substring(1);
                String wfId = createWorkflow(label, workflowPath.toString(), 3, 2);
                if (wfId == null) return null;

                String sessionUuid = UUID.randomUUID().toString();
                mgr.jdbc.update(
                        "INSERT INTO budget (session_uuid, workflow_id, conversation_id, " +
                        "max_retries, max_inpaints, expires_at) " +
                        "VALUES (:sess, :wfId, :convId, :maxRetries, :maxInpaints, " +
                        "now() + interval '24 hours')",
                        new MapSqlParameterSource()
                                .addValue("sess",       UUID.fromString(sessionUuid))
                                .addValue("wfId",       UUID.fromString(wfId))
                                .addValue("convId",     UUID.fromString(conversationId))
                                .addValue("maxRetries", 3)
                                .addValue("maxInpaints", 2));

                workflowState = Map.of(
                        "workflow_id",   wfId,
                        "session_uuid",  sessionUuid,
                        "workflow_path", workflowPath.toString());
            }

            String imageUuid = UUID.randomUUID().toString();
            ObjectNode genMsg = mgr.mapper.createObjectNode();
            genMsg.put("image_uuid",      imageUuid);
            genMsg.put("session_uuid",    workflowState.get("session_uuid"));
            genMsg.put("sequence_number", 0);
            genMsg.put("workflow_path",   workflowState.get("workflow_path"));
            genMsg.put("workflow_id",     workflowState.get("workflow_id"));
            genMsg.put("conversation_id", conversationId);
            genMsg.put("prompt",          prompt);
            String negative = decision.path("generate_negative").asText("");
            if (!negative.isBlank()) genMsg.put("negative_prompt", negative);
            genMsg.put("model_type",      modelType);
            genMsg.set("workflow_params", params);
            genMsg.set("graph_ops",       graphOps);
            genMsg.set("loras",           loras);

            mgr.jmsTemplate.convertAndSend("loop.generate", mgr.mapper.writeValueAsString(genMsg));
            log.info("Generation queued: " + imageUuid + " for conversation " + conversationId);

            Map<String, String> result = new java.util.HashMap<>(workflowState);
            result.put("image_uuid", imageUuid);
            return result;
        } catch (Exception e) {
            log.warning("queueNewGeneration failed: " + e.getMessage());
            return null;
        }
    }

    private String createWorkflow(String name, String workflowPath, int maxRetries, int maxInpaints) {
        try {
            List<String> ids = mgr.jdbc.queryForList(
                    "INSERT INTO workflows (conversation_id, name, workflow_path, max_retries, max_inpaints) " +
                    "VALUES (:convId, :name, :path, :maxRetries, :maxInpaints) RETURNING workflow_id",
                    new MapSqlParameterSource()
                            .addValue("convId",     UUID.fromString(conversationId))
                            .addValue("name",       name)
                            .addValue("path",       workflowPath)
                            .addValue("maxRetries", maxRetries)
                            .addValue("maxInpaints", maxInpaints),
                    String.class);
            return ids.isEmpty() ? null : ids.get(0);
        } catch (Exception e) {
            log.warning("createWorkflow failed: " + e.getMessage());
            return null;
        }
    }

    // -- Chat message persistence -----------------------------------------------

    void saveChatMessage(String workflowId, String role, String content) {
        saveChatMessage(workflowId, role, content, null);
    }

    /** kind: null for an ordinary message, "note" for a progress note, "scoring" for a scoring result. */
    void saveChatMessage(String workflowId, String role, String content, String kind) {
        if (content == null || content.isBlank()) return;
        try {
            mgr.jdbc.update(
                    "INSERT INTO chat_messages (conversation_id, workflow_id, role, content, kind) " +
                    "VALUES (:convId, :wfId, :role, :content, :kind)",
                    new MapSqlParameterSource()
                            .addValue("convId",   UUID.fromString(conversationId))
                            .addValue("wfId",     workflowId != null ? UUID.fromString(workflowId) : null)
                            .addValue("role",     role)
                            .addValue("content",  content)
                            .addValue("kind",     kind));
        } catch (Exception e) {
            log.warning("saveChatMessage failed: " + e.getMessage());
        }
    }

    // -- Budget -----------------------------------------------------------------

    private record Budget(int retriesUsed, int inpaintsUsed, int maxRetries, int maxInpaints) {}

    private Budget loadBudget(String sessionUuid) {
        List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                "SELECT retries_used, inpaints_used, max_retries, max_inpaints " +
                "FROM budget WHERE session_uuid = :sess",
                Map.of("sess", UUID.fromString(sessionUuid)));
        if (rows.isEmpty()) {
            return new Budget(0, 0,
                    mgr.cfg.getDecisions().getMaxRetries(),
                    mgr.cfg.getDecisions().getMaxInpaints());
        }
        Map<String, Object> r = rows.get(0);
        return new Budget(
                ((Number) r.get("retries_used")).intValue(),
                ((Number) r.get("inpaints_used")).intValue(),
                ((Number) r.get("max_retries")).intValue(),
                ((Number) r.get("max_inpaints")).intValue());
    }

    // -- Auto-title -------------------------------------------------------------

    private void maybeAutoTitle(List<ObjectNode> messages) {
        List<String> names = mgr.jdbc.queryForList(
                "SELECT name FROM conversations WHERE conversation_id = :id",
                Map.of("id", UUID.fromString(conversationId)), String.class);
        if (names.isEmpty() || !"Untitled".equals(names.get(0))) return;

        String firstUserMsg = messages.stream()
                .filter(m -> "user".equals(m.path("role").asText("")))
                .map(m -> m.path("content").asText(""))
                .findFirst().orElse("");
        if (firstUserMsg.isBlank()) return;

        Thread.ofVirtual().name("auto-title-" + conversationId.substring(0, 8)).start(() -> {
            try {
                String snippet = firstUserMsg.substring(0, Math.min(200, firstUserMsg.length()));
                ObjectNode body = mgr.mapper.createObjectNode();
                body.put("model", mgr.resolvedModelId);
                body.put("temperature", 0.3);
                body.put("max_tokens", 16);
                body.putArray("messages").add(mgr.mapper.createObjectNode()
                        .put("role", "user")
                        .put("content",
                             "Respond with a short title (2-4 words) capturing the subject, " +
                             "character, or theme of this image request. Do not include words like " +
                             "'image', 'generate', 'picture', 'creation', or any task description. " +
                             "Title case, no punctuation, no quotes:\n" + snippet));
                ObjectNode resp = mgr.llmClient.post()
                        .uri("/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(mgr.mapper.writeValueAsBytes(body))
                        .retrieve().body(ObjectNode.class);
                String title = resp.path("choices").path(0).path("message").path("content")
                        .asText("").strip().replaceAll("[\"']", "");
                if (title.isBlank() || title.length() > 80) return;
                mgr.jdbc.update("UPDATE conversations SET name = :name WHERE conversation_id = :id",
                        Map.of("name", title, "id", UUID.fromString(conversationId)));
                mgr.chatBroadcast.sendRename(conversationId, title);
                log.info("Auto-titled " + conversationId + ": " + title);
            } catch (Exception e) {
                log.warning("Auto-title failed: " + e.getMessage());
            }
        });
    }

    // -- Conversation memory ----------------------------------------------------

    private String loadConversationMemory(String convId) {
        if (convId == null) return null;
        List<String> rows = mgr.jdbc.queryForList(
                "SELECT content FROM conversation_memory WHERE conversation_id = :id",
                Map.of("id", UUID.fromString(convId)), String.class);
        if (rows.isEmpty()) return null;
        return "=== CONVERSATION MEMORY ==========================================\n" + rows.get(0) + "\n";
    }

    private void maybeExtractMemory() {
        Thread.ofVirtual().name("mem-extract-" + conversationId.substring(0, 8)).start(() -> {
            try {
                List<Map<String, Object>> rows = mgr.jdbc.queryForList(
                        "SELECT role, content FROM (" +
                        "  SELECT role, content, created_at FROM chat_messages " +
                        "  WHERE conversation_id = :id " +
                        "  ORDER BY created_at DESC LIMIT 10" +
                        ") sub ORDER BY created_at ASC",
                        Map.of("id", UUID.fromString(conversationId)));
                if (rows.size() < 2) return;

                List<String> existing = mgr.jdbc.queryForList(
                        "SELECT content FROM conversation_memory WHERE conversation_id = :id",
                        Map.of("id", UUID.fromString(conversationId)), String.class);
                String currentMemory = existing.isEmpty() ? null : existing.get(0);

                StringBuilder transcript = new StringBuilder();
                for (Map<String, Object> row : rows) {
                    transcript.append(row.get("role")).append(": ")
                              .append(row.get("content")).append("\n\n");
                }

                String extractPrompt = (currentMemory != null
                        ? "Current memory:\n" + currentMemory + "\n\n"
                        : "") +
                        "Recent conversation:\n" + transcript +
                        "\nUpdate the memory to capture any character names, physical descriptions, " +
                        "style preferences, confirmed decisions, or stated constraints from this conversation. " +
                        "Be concise (under 150 words). Write only the memory text, no preamble. " +
                        "If nothing new, return the existing memory unchanged. /no_think";

                ObjectNode body = mgr.mapper.createObjectNode();
                body.put("model",       mgr.resolvedModelId);
                body.put("temperature", 0.1);
                body.put("max_tokens",  256);
                body.putArray("messages").add(
                        mgr.mapper.createObjectNode().put("role", "user").put("content", extractPrompt));

                ObjectNode resp = mgr.llmClient.post()
                        .uri("/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(mgr.mapper.writeValueAsBytes(body))
                        .retrieve().body(ObjectNode.class);

                String newMemory = resp.path("choices").path(0).path("message").path("content")
                        .asText("").strip();
                if (newMemory.contains("<think>")) {
                    int end = newMemory.indexOf("</think>");
                    if (end != -1) newMemory = newMemory.substring(end + 8).strip();
                }
                if (newMemory.isBlank()) return;

                final String mem = newMemory;
                mgr.jdbc.update(
                        "INSERT INTO conversation_memory (conversation_id, content) " +
                        "VALUES (:id, :content) " +
                        "ON CONFLICT (conversation_id) DO UPDATE SET content = :content, last_updated_at = now()",
                        Map.of("id", UUID.fromString(conversationId), "content", mem));

                log.fine("Conversation memory updated for " + conversationId);
            } catch (Exception e) {
                log.warning("Memory extraction failed for " + conversationId + ": " + e.getMessage());
            }
        });
    }

    // -- Helpers ----------------------------------------------------------------

    private List<String> listWorkflowNames() {
        try {
            if (!Files.isDirectory(mgr.workflowsDir)) return List.of();
            try (var stream = Files.list(mgr.workflowsDir)) {
                return stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                        .map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
            }
        } catch (Exception e) { return List.of(); }
    }

    private JsonNode parseDecisionJson(String raw) {
        try {
            if (raw.contains("<think>")) {
                int end = raw.indexOf("</think>");
                if (end == -1) return null;
                raw = raw.substring(end + "</think>".length()).strip();
            }
            if (raw.startsWith("```")) {
                String[] parts = raw.split("```");
                raw = parts.length > 1 ? parts[1] : raw;
                if (raw.startsWith("json")) raw = raw.substring(4);
                raw = raw.strip();
            }
            // Only an object can be a decision. A reply that merely starts with a quoted word ("Turbo" means...)
            // reads as a JSON string, and the answer it began was discarded as "not a valid decision".
            JsonNode node = mgr.mapper.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) { return null; }
    }

    private String readSystemPrompt() {
        try {
            return Files.readString(mgr.systemPromptPath);
        } catch (Exception e) {
            log.severe("Cannot read the system prompt " + mgr.systemPromptPath + ": " + e
                    + " - running on a one-line fallback prompt");
            return "You are a tactical image generation agent. Output JSON decisions only.";
        }
    }

    private void initiateShutdown() {
        log.info("Escalation - initiating shutdown");
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            SpringApplication.exit(mgr.applicationContext, () -> 0);
        });
    }

    private static boolean isTimeoutException(Exception e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.net.SocketTimeoutException) return true;
            if (t instanceof java.util.concurrent.TimeoutException) return true;
            t = t.getCause();
        }
        return false;
    }

    // -- Model ID resolution (called once by manager at startup) ---------------

    static String resolveModelId(String configured, RestClient llmClient, ObjectMapper mapper) {
        if (configured != null && !configured.isBlank()
                && !"default".equals(configured) && !"auto".equals(configured)) {
            return configured;
        }
        try {
            JsonNode resp = llmClient.get().uri("/models")
                    .header("Authorization", "Bearer none")
                    .retrieve().body(JsonNode.class);
            String id = resp.path("data").path(0).path("id").asText("");
            if (!id.isBlank()) {
                Logger.getLogger(ConversationAgent.class.getName()).info("Resolved model ID: " + id);
                return id;
            }
        } catch (Exception e) {
            Logger.getLogger(ConversationAgent.class.getName())
                    .warning("Could not resolve model ID: " + e.getMessage());
        }
        return configured != null ? configured : "default";
    }
}
