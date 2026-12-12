package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Recognises a model reply that is a tool call written out as text, such as
 * {"type": "tool_use", "name": "wait_for_result", "input": {...}}. It only recognises: nothing written as text
 * is ever carried out, because text can be echoed from something the agent read (a web page, text inside an
 * image) and must never be able to trigger a tool. The model is told off and has to make a real call.
 */
final class WrittenToolCall {

    static final String CORRECTION = "NO. You wrote a tool call as plain text. That does nothing and is never carried "
            + "out. Do not write tool calls as text or JSON, ever. Make the call through the tool-calling interface "
            + "itself: call the tool.";

    /** The agent's tool names, followed by an opening bracket, at the start of a reply. */
    private static final java.util.regex.Pattern FUNCTION_STYLE = java.util.regex.Pattern.compile(
            "^(?:get_available_models|get_workflow|install_model|wait_for_download|search_web|get_system_prompt|"
            + "update_system_prompt|validate_workflow|check_system_status|submit_generation|wait_for_result|"
            + "accept|give_up|await_input|escalate|record_assessment)\\s*\\(");

    private WrittenToolCall() {}

    static boolean looksLike(String content, ObjectMapper mapper) {
        if (content == null) return false;
        String s = content.strip();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n'), end = s.lastIndexOf("```");
            if (nl < 0 || end <= nl) return false;
            s = s.substring(nl + 1, end).strip();
        }
        // A call written like a function: record_assessment(image_uuid="...", ...)
        if (FUNCTION_STYLE.matcher(s).find()) return true;
        if (!s.startsWith("{") || !s.endsWith("}")) return false;
        try {
            JsonNode n = mapper.readTree(s);
            boolean named = !n.path("name").asText("").isBlank();
            boolean withArgs = n.has("input") || n.has("arguments");
            return "tool_use".equals(n.path("type").asText()) || (named && withArgs);
        } catch (Exception e) {
            return false;
        }
    }
}
