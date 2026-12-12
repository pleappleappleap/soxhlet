package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import org.postgresql.util.PGobject;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

@Component
public class Scorer {

    /** About half a minute of retries (a poll every two seconds): long enough for a sidecar restart. */
    private static final int MAX_SCORING_ATTEMPTS = 15;

    private static final Logger log = Logger.getLogger(Scorer.class.getName());

    @Value("${scoring.clip-threshold:0.25}")
    private double clipThreshold;

    private final RestClient clipClient;
    private final Critic critic;
    private final SettingCheck settingCheck;
    private final NamedParameterJdbcTemplate jdbc;
    private final JmsTemplate jmsTemplate;
    private final ObjectMapper mapper;
    private final TransactionTemplate requiresNew;

    public Scorer(
            @Qualifier("clipScorerClient") RestClient clipClient,
            Critic critic,
            SettingCheck settingCheck,
            NamedParameterJdbcTemplate jdbc,
            JmsTemplate jmsTemplate,
            ObjectMapper mapper,
            PlatformTransactionManager txManager) {
        this.clipClient = clipClient;
        this.critic = critic;
        this.settingCheck = settingCheck;
        this.jdbc = jdbc;
        this.jmsTemplate = jmsTemplate;
        this.mapper = mapper;
        this.requiresNew = new TransactionTemplate(txManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // -- JMS listener - stage only, return immediately --------------------------

    @Transactional
    @JmsListener(destination = "loop.generated")
    public void onGenerated(String body) throws Exception {
        JsonNode msg = mapper.readTree(body);
        jdbc.update(
                "INSERT INTO pending_scorings (image_uuid, session_uuid, payload) " +
                "VALUES (:id, :sess, :payload) ON CONFLICT DO NOTHING",
                Map.of(
                        "id",      UUID.fromString(msg.get("image_uuid").asText()),
                        "sess",    UUID.fromString(msg.get("session_uuid").asText()),
                        "payload", pgObj("jsonb", body)));
    }

    // -- Polling loop - processes staged work (normal path + crash recovery) ----

    @Scheduled(fixedDelay = 2000)
    public void pollAndProcess() {
        // Images that have failed before go last, so one bad image cannot hold up the rest.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT image_uuid, payload, attempts FROM pending_scorings ORDER BY attempts, created_at LIMIT 1",
                Map.of());
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.get(0);
        String imageUuid   = row.get("image_uuid").toString();
        String payloadJson = row.get("payload").toString();
        int attempts = ((Number) row.get("attempts")).intValue() + 1;
        try {
            JsonNode msg = mapper.readTree(payloadJson);
            scoreImage(imageUuid, msg);
        } catch (Exception e) {
            String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
            if (attempts >= MAX_SCORING_ATTEMPTS) {
                log.severe("Scoring failed for " + imageUuid + " " + attempts + " times, giving up: " + reason);
                recordScoringFailure(imageUuid, reason);
            } else {
                log.warning("Scoring failed for " + imageUuid + " (attempt " + attempts + " of "
                        + MAX_SCORING_ATTEMPTS + "): " + reason);
                jdbc.update("UPDATE pending_scorings SET attempts = :n WHERE image_uuid = :id",
                        Map.of("n", attempts, "id", UUID.fromString(imageUuid)));
            }
        }
    }

    /** Scoring will not happen: say so on the image, so nobody mistakes it for a scored one, and stop retrying. */
    private void recordScoringFailure(String imageUuid, String reason) {
        requiresNew.execute(status -> {
            jdbc.update("UPDATE images SET verdict = 'scoring_failed', rejection_reason = :r WHERE image_uuid = :id",
                    Map.of("r", reason.length() > 500 ? reason.substring(0, 500) : reason,
                            "id", UUID.fromString(imageUuid)));
            jdbc.update("DELETE FROM pending_scorings WHERE image_uuid = :id", Map.of("id", UUID.fromString(imageUuid)));
            return null;
        });
    }

    // -- Core scoring logic -----------------------------------------------------

    private void scoreImage(String imageUuid, JsonNode msg) throws Exception {
        String sessionUuid      = msg.get("session_uuid").asText();
        int    sequenceNumber   = msg.get("sequence_number").asInt();
        String prompt           = msg.path("prompt").asText("");
        String workflowPath     = msg.path("workflow_path").asText("");
        String workflowParamsJson = mapper.writeValueAsString(
                msg.has("workflow_params") ? msg.get("workflow_params") : mapper.createObjectNode());
        String workflowId       = nullIfBlank(msg.path("workflow_id").asText(""));
        String conversationId   = nullIfBlank(msg.path("conversation_id").asText(""));
        String imagePath        = msg.path("image_path").asText("");

        log.info("Scoring image " + imageUuid);

        // -- CLIP sidecar -------------------------------------------------------
        JsonNode clipResult = clipClient.post().uri("/score")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("image_uuid", imageUuid, "image_path", imagePath, "prompt", prompt))
                .retrieve()
                .body(JsonNode.class);
        double clipScore = clipResult.path("clip_score").asDouble(0.0);
        JsonNode imageEmbedding = clipResult.path("image_embedding");
        // Store in pgvector text format ([f1,f2,...]) so the column needs no fixed dimension.
        // Cast to vector at similarity query time with ::vector.
        String embeddingStr = null;
        if (imageEmbedding != null && imageEmbedding.isArray() && imageEmbedding.size() > 0) {
            StringBuilder sb = new StringBuilder("[");
            for (int k = 0; k < imageEmbedding.size(); k++) {
                if (k > 0) sb.append(',');
                sb.append(imageEmbedding.get(k).asDouble());
            }
            sb.append(']');
            embeddingStr = sb.toString();
        }

        // -- North star similarity ----------------------------------------------
        Double northStarSimilarity = null;
        if (embeddingStr != null) {
            List<Double> simRows = jdbc.queryForList(
                    "SELECT (1 - (ns.embedding::vector <=> :emb)) " +
                    "FROM north_star ns " +
                    "WHERE ns.superseded_at IS NULL AND ns.embedding IS NOT NULL " +
                    "ORDER BY ns.id DESC LIMIT 1",
                    Map.of("emb", pgObj("vector", embeddingStr)), Double.class);
            if (!simRows.isEmpty()) northStarSimilarity = simRows.get(0);
        }

        // -- Threshold logic ----------------------------------------------------
        String verdict;
        String rejectionReason = null;
        if (clipScore < clipThreshold) {
            verdict = "rejected";
            rejectionReason = "clip_threshold";
        } else {
            verdict = "candidate";
        }

        // -- Tx2: delete staging row, upsert scores, publish verdict -----------
        final String  finalVerdict         = verdict;
        final String  finalRejectionReason = rejectionReason;
        final String  finalEmbedding        = embeddingStr;
        final Double  finalNorthStarSim    = northStarSimilarity;

        requiresNew.execute(status -> {
            try {
                jdbc.update("DELETE FROM pending_scorings WHERE image_uuid = :id",
                        Map.of("id", UUID.fromString(imageUuid)));

                String sql = """
                        INSERT INTO images (
                            image_uuid, session_uuid, sequence_number, prompt,
                            workflow_path, workflow_params, workflow_id, conversation_id,
                            clip_score,
                            verdict, rejection_reason, image_path, embedding, north_star_similarity
                        ) VALUES (
                            :imageUuid, :sessionUuid, :seqNum, :prompt,
                            :workflowPath, :workflowParams, :workflowId, :conversationId,
                            :clipScore,
                            :verdict, :rejectionReason, :imagePath, :embedding, :northStarSim
                        )
                        ON CONFLICT (image_uuid) DO UPDATE SET
                            clip_score            = EXCLUDED.clip_score,
                            verdict               = EXCLUDED.verdict,
                            rejection_reason      = EXCLUDED.rejection_reason,
                            embedding             = EXCLUDED.embedding,
                            north_star_similarity = EXCLUDED.north_star_similarity
                        """;

                MapSqlParameterSource params = new MapSqlParameterSource()
                        .addValue("imageUuid", UUID.fromString(imageUuid))
                        .addValue("sessionUuid", UUID.fromString(sessionUuid))
                        .addValue("seqNum", sequenceNumber)
                        .addValue("prompt", prompt)
                        .addValue("workflowPath", workflowPath)
                        .addValue("workflowParams", pgObj("jsonb", workflowParamsJson))
                        .addValue("workflowId", workflowId != null ? UUID.fromString(workflowId) : null)
                        .addValue("conversationId", conversationId != null ? UUID.fromString(conversationId) : null)
                        .addValue("clipScore", clipScore)
                        .addValue("verdict", finalVerdict)
                        .addValue("rejectionReason", finalRejectionReason)
                        .addValue("imagePath", imagePath)
                        .addValue("embedding", finalEmbedding)
                        .addValue("northStarSim", finalNorthStarSim);

                jdbc.update(sql, params);
                log.info("Stored image " + imageUuid + " verdict=" + finalVerdict);

                if ("candidate".equals(finalVerdict)) {
                    ObjectNode verdictMsg = buildVerdictMessage(
                            imageUuid, sessionUuid, sequenceNumber, prompt,
                            workflowPath, workflowId, conversationId, imagePath,
                            clipScore, finalNorthStarSim);
                    jmsTemplate.convertAndSend("loop.verdicts", mapper.writeValueAsString(verdictMsg));
                    log.info("Published verdict for " + imageUuid);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return null;
        });

        // Only after the commit: the critic updates this row from another thread.
        if ("candidate".equals(finalVerdict)) critic.reviewAsync(imageUuid, imagePath);
        settingCheck.checkAsync(imageUuid, conversationId, imagePath);   // recorded for every image, rejected or not
    }

    private ObjectNode buildVerdictMessage(
            String imageUuid, String sessionUuid, int sequenceNumber,
            String prompt, String workflowPath,
            String workflowId, String conversationId, String imagePath,
            double clipScore, Double northStarSimilarity) {
        ObjectNode scores = mapper.createObjectNode()
                .put("clip_score", clipScore);
        if (northStarSimilarity != null) scores.put("north_star_similarity", northStarSimilarity);

        ObjectNode msg = mapper.createObjectNode();
        msg.put("image_uuid", imageUuid);
        msg.put("verdict", "candidate");
        msg.put("session_uuid", sessionUuid);
        msg.put("sequence_number", sequenceNumber);
        msg.put("prompt", prompt);
        msg.put("workflow_path", workflowPath);
        msg.put("workflow_id", workflowId != null ? workflowId : "");
        msg.put("conversation_id", conversationId != null ? conversationId : "");
        msg.put("image_path", imagePath != null ? imagePath : "");
        msg.set("scores", scores);
        return msg;
    }

    private static String nullIfBlank(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    private static PGobject pgObj(String type, String value) {
        try {
            PGobject o = new PGobject();
            o.setType(type);
            o.setValue(value);
            return o;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }
}
