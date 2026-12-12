package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * A cheap check, with CLIP, that an image shows the setting the request asked for: how much better the image fits
 * the setting phrase than the best of a list of other places. The margin is recorded for every image. Nothing acts
 * on it yet (it only records); a threshold comes once the numbers have been compared with real judgements.
 * A failure is recorded on the image, not swallowed.
 */
@Component
public class SettingCheck {

    private static final Logger log = Logger.getLogger(SettingCheck.class.getName());

    /** Places the image might show instead. A phrase that shares a content word with the request's setting is left out. */
    static final List<String> RIVALS = List.of(
            "a kitchen", "a bathroom with a bathtub", "a swimming pool", "a living room with furniture",
            "a beach with sand and sea", "an indoor room with walls", "a daytime blue sky with clouds",
            "a photography studio backdrop", "a plain white background", "a plain grey background",
            "the sea and the sky", "a beach with palm trees", "a studio with a white backdrop",
            "a sunlit outdoor scene");

    private static final Set<String> STOP = Set.of("a", "an", "the", "with", "and", "of", "in", "on", "at", "to", "her", "his");

    private final NamedParameterJdbcTemplate jdbc;
    private final RestClient clip;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "setting-check");
        t.setDaemon(true);
        return t;
    });

    public SettingCheck(NamedParameterJdbcTemplate jdbc, @Qualifier("clipScorerClient") RestClient clip, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.clip = clip;
        this.mapper = mapper;
    }

    /** The rival places for a setting phrase: every rival that does not share a content word with it. */
    static List<String> rivalsFor(String setting) {
        Set<String> mine = words(setting);
        List<String> out = new ArrayList<>();
        for (String r : RIVALS) {
            boolean shares = false;
            for (String w : words(r)) if (mine.contains(w)) { shares = true; break; }
            if (!shares) out.add(r);
        }
        return out;
    }

    private static Set<String> words(String s) {
        Set<String> out = new java.util.HashSet<>();
        for (String w : s.toLowerCase(Locale.ROOT).split("[^a-z]+")) if (!w.isEmpty() && !STOP.contains(w)) out.add(w);
        return out;
    }

    /** Record the setting check in the background. */
    public void checkAsync(String imageUuid, String conversationId, String imagePath) {
        if (conversationId == null) return;
        executor.submit(() -> {
            String setting = null;
            try {
                setting = currentSetting(conversationId);
                if (setting == null) return;   // the request does not name a setting: nothing to check
                List<String> rivals = rivalsFor(setting);
                List<String> texts = new ArrayList<>();
                texts.add(setting);
                texts.addAll(rivals);
                JsonNode resp = clip.post().uri("/compare").contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("image_path", imagePath, "texts", texts)).retrieve().body(JsonNode.class);
                JsonNode sims = resp.path("similarities");
                if (!sims.isArray() || sims.size() != texts.size())
                    throw new IllegalStateException("the CLIP sidecar returned " + sims.size() + " similarities for "
                            + texts.size() + " texts");
                double target = sims.get(0).asDouble();
                double rival = -2;
                String rivalPhrase = null;
                for (int i = 0; i < rivals.size(); i++) {
                    double v = sims.get(i + 1).asDouble();
                    if (v > rival) { rival = v; rivalPhrase = rivals.get(i); }
                }
                boolean truncated = resp.path("truncated").isArray() && resp.path("truncated").get(0).asBoolean(false);
                store(imageUuid, setting, target, rival, rivalPhrase, target - rival, truncated, null);
                log.info("Setting check " + imageUuid + ": '" + setting + "' margin " + String.format("%+.4f", target - rival));
            } catch (Exception e) {
                log.severe("Setting check failed for " + imageUuid + ": " + e);
                store(imageUuid, setting, null, null, null, null, null, e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        });
    }

    private String currentSetting(String conversationId) throws Exception {
        List<String> rows = jdbc.queryForList(
                "SELECT checks::text FROM request_checks WHERE conversation_id = :c AND checks IS NOT NULL " +
                "ORDER BY id DESC LIMIT 1", Map.of("c", UUID.fromString(conversationId)), String.class);
        if (rows.isEmpty()) throw new IllegalStateException("no checks have been worked out for this conversation");
        JsonNode checks = mapper.readTree(rows.get(0));
        return checks.path("setting").isTextual() ? checks.path("setting").asText() : null;
    }

    private void store(String imageUuid, String phrase, Double target, Double rival, String rivalPhrase, Double margin,
                       Boolean truncated, String error) {
        try {
            jdbc.update("INSERT INTO image_checks (image_uuid, check_name, phrase, target_sim, rival_sim, rival_phrase, " +
                            "margin, truncated, error) VALUES (:id, 'setting', :p, :t, :r, :rp, :m, :tr, :e) " +
                            "ON CONFLICT (image_uuid, check_name) DO UPDATE SET phrase = EXCLUDED.phrase, " +
                            "target_sim = EXCLUDED.target_sim, rival_sim = EXCLUDED.rival_sim, " +
                            "rival_phrase = EXCLUDED.rival_phrase, margin = EXCLUDED.margin, " +
                            "truncated = EXCLUDED.truncated, error = EXCLUDED.error, created_at = now()",
                    new MapSqlParameterSource().addValue("id", UUID.fromString(imageUuid)).addValue("p", phrase)
                            .addValue("t", target).addValue("r", rival).addValue("rp", rivalPhrase)
                            .addValue("m", margin).addValue("tr", truncated).addValue("e", error));
        } catch (Exception e) {
            log.severe("Could not store the setting check for " + imageUuid + ": " + e);
        }
    }
}
