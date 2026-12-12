package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import org.soxhlet.pipeline.config.TacticalLlmConfig;

import java.util.List;

/**
 * Works out, from what the user asked for, the few short things an image must show (its setting, its subject, what
 * she wears). That is a language task: nothing rule-based can split a request into parts. It is a fresh model call
 * that sees only the user's own words, never the agent's prompt, so the agent's translation of the request cannot
 * leak into what the images are checked against.
 */
@Component
public class IntentChecks {

    /** The parts of a request that are checked. Each value is a short phrase, or null if the user said nothing. */
    static final List<String> KEYS = List.of("setting", "subject", "clothing");

    static final String PROMPT = """
            Below are the messages a user wrote while asking for an image, oldest first. Work out what the finished
            image must show, as short phrases in the user's own words:

            - "setting": the place or background, named as a noun phrase with no "in front of" or "at" in
              front of it (for example "a starfield", "a tropical beach at sunset")
            - "subject": who or what the image is of
            - "clothing": what the subject wears

            Each value is a short noun phrase of at most 8 words, or null if the user did not say. Later messages
            override earlier ones where they conflict; a message that is only a comment on a result (a complaint,
            "continue") changes nothing. Do not add anything the user did not say.

            Reply with only JSON: {"setting": "...", "subject": "...", "clothing": "..."}

            Messages:
            """;

    private final RestClient llm;
    private final ObjectMapper mapper;
    private final TacticalLlmConfig cfg;
    private volatile String modelId;

    public IntentChecks(@Qualifier("tacticalLlmClient") RestClient llm, ObjectMapper mapper, TacticalLlmConfig cfg) {
        this.llm = llm;
        this.mapper = mapper;
        this.cfg = cfg;
    }

    /** Blocking. Throws, with the reason, if the model cannot be reached or its answer cannot be used. */
    public ObjectNode derive(List<String> userMessages) throws Exception {
        StringBuilder sb = new StringBuilder(PROMPT);
        int from = Math.max(0, userMessages.size() - 12);
        for (int i = from; i < userMessages.size(); i++) {
            String m = userMessages.get(i).strip();
            sb.append(i - from + 1).append(". ").append(m.length() > 600 ? m.substring(0, 600) + "..." : m).append("\n");
        }
        if (modelId == null) modelId = ConversationAgent.resolveModelId(cfg.getModel(), llm, mapper);
        String ask = sb.toString();
        for (int attempt = 1; ; attempt++) {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", modelId);
            body.put("temperature", 0);
            body.put("max_tokens", 300);
            body.putObject("chat_template_kwargs").put("enable_thinking", false);
            body.putArray("messages").addObject().put("role", "user").put("content", ask);
            JsonNode resp = llm.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsBytes(body)).retrieve().body(JsonNode.class);
            String reply = resp.path("choices").path(0).path("message").path("content").asText("");
            try {
                return parse(reply, mapper);
            } catch (IllegalArgumentException e) {
                if (attempt >= 2) throw e;
                // One more try, told why the first answer was refused.
                ask = sb + "\nYour earlier reply was refused: " + e.getMessage() + ". Reply again with only the JSON, "
                        + "and keep every value a short phrase.";
            }
        }
    }

    /** The model's reply as {setting, subject, clothing}; throws IllegalArgumentException with the reason if unusable. */
    static ObjectNode parse(String raw, ObjectMapper mapper) {
        String s = raw == null ? "" : raw.strip();
        int a = s.indexOf('{'), b = s.lastIndexOf('}');
        if (a < 0 || b < a) throw new IllegalArgumentException("no JSON object in the reply");
        JsonNode root;
        try {
            root = mapper.readTree(s.substring(a, b + 1));
        } catch (Exception e) {
            throw new IllegalArgumentException("the reply is not valid JSON: " + e.getMessage());
        }
        if (!root.isObject()) throw new IllegalArgumentException("the reply is not a JSON object");
        ObjectNode out = mapper.createObjectNode();
        boolean any = false;
        for (String k : KEYS) {
            JsonNode v = root.path(k);
            if (v.isMissingNode() || v.isNull()) { out.putNull(k); continue; }
            if (!v.isTextual()) throw new IllegalArgumentException("\"" + k + "\" is not text");
            String t = v.asText().strip();
            if (t.isEmpty() || t.equalsIgnoreCase("null") || t.equalsIgnoreCase("none")) { out.putNull(k); continue; }
            // Only the setting is compared with images, so it must be short; the others are shown to the user.
            if (t.length() > ("setting".equals(k) ? 100 : 250))
                throw new IllegalArgumentException("\"" + k + "\" is not a short phrase");
            out.put(k, t);
            any = true;
        }
        if (!any) throw new IllegalArgumentException("no checks found in the reply");
        return out;
    }

    /** The checks as one line for the user to read. */
    static String describe(ObjectNode checks) {
        StringBuilder sb = new StringBuilder();
        for (String k : KEYS) {
            if (checks.path(k).isTextual()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(k).append(": ").append(checks.path(k).asText());
            }
        }
        return sb.toString();
    }
}
