package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The state of the workflow a conversation is generating with: which workflow and model, the settings,
 * the LoRAs and the graph edits (the checkpoint is one of those). It carries over from one submission to
 * the next. A submission only has to say what it changes; leaving something out never resets it.
 *
 * Rules: workflow and model, if omitted, are kept. Settings are merged key by key. LoRAs, if given, replace
 * the old list (an empty list clears it). Graph edits: a set_input replaces an earlier one aimed at the same
 * node and input and the rest are kept; if the new edits contain structural ones (add, remove, rewire node),
 * they replace the earlier structural ones.
 */
final class GenerationState {

    private GenerationState() {}

    /** The state to remember after a submission: the effective workflow, model, settings, LoRAs and edits. */
    static ObjectNode stateOf(ObjectNode args, ObjectMapper m) {
        ObjectNode s = m.createObjectNode();
        for (String k : new String[]{"workflow", "model"})
            if (args.hasNonNull(k) && !args.get(k).asText("").isBlank()) s.put(k, args.get(k).asText());
        JsonNode params = WorkflowParams.normalize(args.path("params")).normalized();
        if (params != null && params.size() > 0) s.set("params", params);
        JsonNode loras = asArray(args.get("loras"), m);
        if (loras != null) s.set("loras", loras);
        JsonNode ops = asArray(args.get("graph_ops"), m);
        if (ops != null && ops.size() > 0) s.set("graph_ops", ops);
        return s;
    }

    /**
     * The submission with everything it left out filled in from the earlier state. Anything that cannot be
     * read (a settings object with problems, a list that is not a list) is left exactly as given, so the
     * submission's own checks report it.
     */
    static ObjectNode inherit(ObjectNode args, ObjectNode state, ObjectMapper m) {
        ObjectNode out = args.deepCopy();
        if (state == null || state.isEmpty()) return out;

        for (String k : new String[]{"workflow", "model"})
            if (!hasValue(out, k) && state.hasNonNull(k)) out.put(k, state.get(k).asText());

        if (state.has("params")) {
            if (!out.has("params")) {
                out.set("params", state.get("params").deepCopy());
            } else {
                WorkflowParams.Result given = WorkflowParams.normalize(out.get("params"));
                if (given.problems().isEmpty()) out.set("params", mergeObjects(state.get("params"), given.normalized(), m));
            }
        }

        if (!out.has("loras") && state.has("loras")) out.set("loras", state.get("loras").deepCopy());

        if (state.has("graph_ops")) {
            if (!out.has("graph_ops")) {
                out.set("graph_ops", state.get("graph_ops").deepCopy());
            } else {
                JsonNode given = asArray(out.get("graph_ops"), m);
                if (given != null) out.set("graph_ops", mergeOps((ArrayNode) state.get("graph_ops"), (ArrayNode) given, m));
            }
        }
        return out;
    }

    /** A JSON array given as an array or as text holding one; an empty string is an empty array; else null. */
    static JsonNode asArray(JsonNode v, ObjectMapper m) {
        if (v == null || v.isNull() || v.isMissingNode()) return null;
        if (v.isArray()) return v;
        if (v.isTextual()) {
            String t = v.asText().strip();
            if (t.isEmpty()) return m.createArrayNode();
            try {
                JsonNode parsed = m.readTree(t);
                return parsed != null && parsed.isArray() ? parsed : null;
            } catch (Exception e) { return null; }
        }
        return null;
    }

    private static boolean hasValue(ObjectNode n, String key) {
        return n.hasNonNull(key) && !n.get(key).asText("").isBlank();
    }

    private static ObjectNode mergeObjects(JsonNode old, JsonNode given, ObjectMapper m) {
        ObjectNode out = old.isObject() ? ((ObjectNode) old).deepCopy() : m.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> it = given.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode existing = out.get(e.getKey());
            if (existing != null && existing.isObject() && e.getValue().isObject())
                out.set(e.getKey(), mergeObjects(existing, e.getValue(), m));
            else out.set(e.getKey(), e.getValue().deepCopy());
        }
        return out;
    }

    private static boolean isSetInput(JsonNode op) {
        return "set_input".equals(op.path("op").asText(""));
    }

    private static String targetOf(JsonNode op) {
        String node = op.path("id").asText("");
        if (node.isBlank()) node = "class:" + op.path("class_type").asText("");
        return node + "|" + op.path("input").asText("");
    }

    static ArrayNode mergeOps(ArrayNode old, ArrayNode given, ObjectMapper m) {
        boolean structural = false;
        List<String> replaced = new ArrayList<>();
        for (JsonNode op : given) {
            if (isSetInput(op)) replaced.add(targetOf(op));
            else structural = true;
        }
        ArrayNode out = m.createArrayNode();
        for (JsonNode op : old) {
            if (isSetInput(op) ? replaced.contains(targetOf(op)) : structural) continue;
            out.add(op.deepCopy());
        }
        for (JsonNode op : given) out.add(op.deepCopy());
        return out;
    }
}
