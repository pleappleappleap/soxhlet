package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Optional;

/**
 * Some models write a tool call out as text instead of using the tool-call field, for example
 * {"type": "tool_use", "name": "wait_for_result", "input": {...}}. This recognises that form and turns it
 * into the OpenAI tool_calls shape, so the call is carried out and no turn is wasted on a nudge.
 */
final class ToolCallText {

    private ToolCallText() {}

    /** The tool_calls array for a message whose whole content is one tool call written as JSON, or empty. */
    static Optional<ArrayNode> extract(String content, ObjectMapper mapper) {
        if (content == null) return Optional.empty();
        String s = content.strip();
        if (s.startsWith("```")) {                       // a code fence around the JSON
            int nl = s.indexOf('\n');
            int end = s.lastIndexOf("```");
            if (nl < 0 || end <= nl) return Optional.empty();
            s = s.substring(nl + 1, end).strip();
        }
        if (!s.startsWith("{") || !s.endsWith("}")) return Optional.empty();
        try {
            JsonNode n = mapper.readTree(s);
            String name = n.path("name").asText("");
            JsonNode args = n.has("input") ? n.get("input") : n.get("arguments");
            boolean viaType = "tool_use".equals(n.path("type").asText());
            // A bare {"name":..., "arguments":...} also counts; a decision object has neither "name" nor "input".
            if (name.isBlank() || args == null || !args.isObject() || (!viaType && !n.has("arguments"))) {
                return Optional.empty();
            }
            ArrayNode calls = mapper.createArrayNode();
            ObjectNode call = calls.addObject();
            call.put("id", n.path("id").asText("call_" + Integer.toHexString(s.hashCode())));
            call.put("type", "function");
            call.putObject("function").put("name", name).put("arguments", mapper.writeValueAsString(args));
            return Optional.of(calls);
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
