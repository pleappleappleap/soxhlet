package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps each image standing on its own. What the agent concluded about one image (its issues, its
 * scores, the reviewer's findings) must not be read back as context when it judges another. What was
 * tried (the prompt) is kept, so it can choose a different approach. Images are named by their uuid.
 */
final class ContextIsolation {

    private static final Pattern UUID_LINE = Pattern.compile("image_uuid:\\s*([0-9a-fA-F-]{36})");
    private static final Pattern PROMPT_LINE = Pattern.compile("Generation prompt:\\s*(.*)");
    static final String SCORING = "[SCORING RESULT]";

    private ContextIsolation() {}

    /** A scoring result reduced to which image it was and what was tried. Other text is returned as is. */
    static String compactScoringResult(String content) {
        if (content == null || !content.startsWith(SCORING)) return content;
        Matcher u = UUID_LINE.matcher(content);
        if (!u.find()) return content;
        Matcher p = PROMPT_LINE.matcher(content);
        String prompt = p.find() ? p.group(1).strip() : "";
        return "[EARLIER IMAGE " + u.group(1) + "] Generation prompt: " + prompt + "\n"
                + "Its scores, problems and review are not carried over: each image is judged on its own.";
    }

    /**
     * Called when a new image arrives. Reduces the scoring results of other images to one line each and
     * strips the issue lists from the agent's earlier assessments of other images.
     */
    static void dropEarlier(List<ObjectNode> conversation, String currentUuid, ObjectMapper mapper) {
        for (ObjectNode m : conversation) {
            String role = m.path("role").asText("");
            if ("tool".equals(role) && m.path("content").isTextual()
                    && m.path("content").asText().startsWith(SCORING)) {
                Matcher u = UUID_LINE.matcher(m.path("content").asText());
                if (u.find() && !u.group(1).equals(currentUuid)) {
                    m.put("content", compactScoringResult(m.path("content").asText()));
                }
            } else if ("assistant".equals(role) && m.path("tool_calls").isArray()) {
                for (JsonNode tc : (ArrayNode) m.path("tool_calls")) {
                    JsonNode fn = tc.path("function");
                    if (!"record_assessment".equals(fn.path("name").asText())) continue;
                    try {
                        String uuid = mapper.readTree(fn.path("arguments").asText("{}")).path("image_uuid").asText("");
                        if (uuid.isBlank() || uuid.equals(currentUuid)) continue;
                        ObjectNode args = mapper.createObjectNode().put("image_uuid", uuid)
                                .put("note", "earlier assessment removed: each image is judged on its own");
                        ((ObjectNode) fn).put("arguments", mapper.writeValueAsString(args));
                    } catch (Exception e) {
                        throw new IllegalStateException("cannot read an earlier assessment: " + e.getMessage(), e);
                    }
                }
            }
        }
    }

    /** The uuid in a scoring result, or null. */
    static String uuidOf(String scoringResult) {
        if (scoringResult == null) return null;
        Matcher u = UUID_LINE.matcher(scoringResult);
        return u.find() ? u.group(1) : null;
    }
}
