package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import org.postgresql.util.PGobject;

import org.soxhlet.pipeline.config.TacticalLlmConfig;
import org.soxhlet.pipeline.service.ImageSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Reviews each candidate image in a fresh context that holds nothing about the request, so the
 * review is not shaped by what the agent hoped for. It uses the tactical model with thinking off.
 * The result is stored on the image row; a failure is stored too, never swallowed.
 */
@Component
public class Critic {

    private static final Logger log = Logger.getLogger(Critic.class.getName());

    static final String PROMPT = """
            You are shown an image with no information about how it was made or what anyone hoped for.
            Your job is to find defects: anatomy (hands, fingers, limbs, joints, faces, proportions), rendering
            artifacts, plastic or illustrated-looking skin, duplicated or intrusive elements, odd perspective or
            scale, cropping, text or symbols that make no sense, anything a careful viewer would notice. Say where
            in the image each defect is. Do not soften or balance your findings; do not praise.

            Report only what you can plainly see. A part that is hidden, cropped or covered (for example feet inside
            closed shoes, or hands out of frame) is not a defect, and you must not describe what you cannot make out.
            Do not name an object or garment (sandals, a ring, a pattern) unless you can identify it clearly. If you
            are unsure whether something is wrong, leave it out.

            Mark each defect "major" (a viewer would object: broken anatomy, fused or missing fingers, a duplicated
            or intrusive element, a clear artifact) or "minor" (a flaw only a careful look reveals).

            Then score the image 0-10 on photorealism, anatomical_coherence and lighting_consistency.
            5 is a typical Stable Diffusion 1.5 render; 7 would pass a casual glance; 8 or more is hard to tell
            from a photograph; 9-10 is essentially never. Any anatomy error scores 3 or lower.
            """;

    static final String FORMAT = """
            Reply with only JSON: {"defects": [{"text": "...", "severity": "major"|"minor"}],%s
            "photorealism": n, "anatomical_coherence": n, "lighting_consistency": n}""";

    static final String PREVIOUS = """

            An earlier version of this image had these major defects:
            %s
            In "defects", list everything wrong with THIS image, including any of those that are still there.
            In "previous", say for each of them whether it is "present" or "fixed" in this image. Those descriptions may
            be mistaken: say "present" only if you can plainly see that exact problem now; if the thing described is not in
            this image, say "fixed":
            "previous": [{"text": "...", "status": "present"|"fixed"}].""";

    private final NamedParameterJdbcTemplate jdbc;
    private final RestClient llm;
    private final ObjectMapper mapper;
    private final TacticalLlmConfig cfg;
    private final ImageSource images;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "critic");
        t.setDaemon(true);
        return t;
    });
    private volatile String modelId;

    public Critic(NamedParameterJdbcTemplate jdbc,
                  @Qualifier("tacticalLlmClient") RestClient llm,
                  ObjectMapper mapper,
                  TacticalLlmConfig cfg,
                  ImageSource images) {
        this.jdbc = jdbc;
        this.llm = llm;
        this.mapper = mapper;
        this.cfg = cfg;
        this.images = images;
    }

    /** Review in the background. The outcome, or the failure, is written to the image row. */
    public void reviewAsync(String imageUuid, String conversationId, String imagePath) {
        executor.submit(() -> {
            try {
                ObjectNode result = review(imagePath, previousMajors(imageUuid, conversationId));
                store(imageUuid, result.toString(), null);
                log.info("Critic reviewed " + imageUuid + ": " + result.path("defects").size() + " defect(s)");
            } catch (Exception e) {
                log.severe("Critic failed for " + imageUuid + ": " + e);
                store(imageUuid, null, e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        });
    }

    private ObjectNode review(String imagePath, List<String> previousMajors) throws Exception {
        ImageSource.Image image = images.fetch(imagePath);
        String uri = "data:" + image.contentType() + ";base64," + Base64.getEncoder().encodeToString(image.bytes());
        String prompt = PROMPT + "\n" + String.format(FORMAT, previousMajors.isEmpty() ? "" : " \"previous\": [...],")
                + (previousMajors.isEmpty() ? "" : String.format(PREVIOUS, String.join("\n", previousMajors.stream()
                        .map(s -> "- " + s).toList())));
        String raw = "";
        for (int maxTokens : new int[]{900, 1800}) {          // one retry with more room if it was cut off
            ObjectNode body = mapper.createObjectNode();
            body.put("model", model());
            body.put("temperature", 0.1);
            body.put("max_tokens", maxTokens);
            body.putObject("chat_template_kwargs").put("enable_thinking", false);
            ArrayNode content = body.putArray("messages").addObject().put("role", "user").putArray("content");
            content.addObject().put("type", "image_url").putObject("image_url").put("url", uri);
            content.addObject().put("type", "text").put("text", prompt);
            JsonNode resp = llm.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsBytes(body)).retrieve().body(JsonNode.class);
            raw = resp.path("choices").path(0).path("message").path("content").asText("");
            try {
                return parse(raw, mapper);
            } catch (IllegalArgumentException e) {
                log.warning("Critic reply not usable (" + e.getMessage() + "), max_tokens=" + maxTokens);
            }
        }
        return parse(raw, mapper);   // throws with the reason; the caller records it
    }

    private String model() {
        if (modelId == null) modelId = ConversationAgent.resolveModelId(cfg.getModel(), llm, mapper);
        return modelId;
    }

    /** The major defects of the previous image in this request that were still present there. */
    private List<String> previousMajors(String imageUuid, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return List.of();
        List<String> rows = jdbc.queryForList(
                "SELECT critic::text FROM images WHERE conversation_id = :c AND image_uuid <> :id " +
                "AND critic IS NOT NULL " +
                "AND created_at < (SELECT created_at FROM images WHERE image_uuid = :id) " +
                "AND created_at > COALESCE((SELECT max(created_at) FROM chat_messages WHERE conversation_id = :c " +
                "     AND role = 'user' AND content NOT LIKE '[SCORING RESULT]%'), '-infinity') " +
                "ORDER BY created_at DESC LIMIT 1",
                Map.of("c", UUID.fromString(conversationId), "id", UUID.fromString(imageUuid)), String.class);
        List<String> out = new ArrayList<>();
        if (rows.isEmpty()) return out;
        try {
            for (JsonNode d : mapper.readTree(rows.get(0)).path("defects"))
                if ("major".equals(d.path("severity").asText())) out.add(d.path("text").asText());
        } catch (Exception e) {
            throw new IllegalStateException("cannot read the previous review: " + e.getMessage(), e);
        }
        return out;
    }

    private void store(String imageUuid, String criticJson, String error) {
        try {
            PGobject json = null;
            if (criticJson != null) {
                json = new PGobject();
                json.setType("jsonb");
                json.setValue(criticJson);
            }
            int n = jdbc.update("UPDATE images SET critic = :c, critic_error = :e WHERE image_uuid = :id",
                    new MapSqlParameterSource().addValue("c", json).addValue("e", error)
                            .addValue("id", UUID.fromString(imageUuid)));
            if (n != 1) log.severe("Critic result for " + imageUuid + " matched " + n + " rows; nothing was stored");
        } catch (Exception e) {
            log.severe("Could not store the critic result for " + imageUuid + ": " + e);
        }
    }

    /**
     * Turns the model's reply into {"defects":[{text,severity}], "previous":[{text,status}], "scores":{..}}.
     * Accepts a code fence, or an array wrapped around the object. Throws if there is no usable defect list.
     */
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
        if (!root.path("defects").isArray())
            throw new IllegalArgumentException("the reply has no defects list");
        ObjectNode out = mapper.createObjectNode();
        ArrayNode defects = out.putArray("defects");
        for (JsonNode d : root.path("defects")) {
            ObjectNode n = defects.addObject();
            if (d.isTextual()) {                       // a bare string carries no severity
                n.put("text", d.asText()).put("severity", "minor");
            } else {
                n.put("text", d.path("text").asText(""));
                n.put("severity", "major".equals(d.path("severity").asText()) ? "major" : "minor");
            }
        }
        ArrayNode previous = out.putArray("previous");
        for (JsonNode p : root.path("previous"))
            previous.addObject().put("text", p.path("text").asText(""))
                    .put("status", "fixed".equals(p.path("status").asText()) ? "fixed" : "present");
        ObjectNode scores = out.putObject("scores");
        for (String k : new String[]{"photorealism", "anatomical_coherence", "lighting_consistency"})
            if (root.path(k).isNumber()) scores.put(k, root.path(k).asDouble());
        return out;
    }
}
