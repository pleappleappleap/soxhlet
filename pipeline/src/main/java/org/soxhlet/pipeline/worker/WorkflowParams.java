package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The agent's settings overrides, put into the one shape the worker applies: an object keyed by node class
 * ({"KSampler": {...}, "EmptyLatentImage": {...}}). The agent often sends flat settings ({"cfg": 8,
 * "width": 768}); those are mapped to the right node, and a setting that cannot be mapped is an error to
 * the agent, never silently ignored.
 */
final class WorkflowParams {

    private static final ObjectMapper M = new ObjectMapper();

    /** normalized: what the worker applies. problems: what could not be understood, for the agent. */
    record Result(ObjectNode normalized, List<String> problems) {}

    private WorkflowParams() {}

    private static String nodeFor(String key) {
        return switch (key) {
            case "cfg", "steps", "sampler", "sampler_name", "scheduler", "denoise", "seed" -> "KSampler";
            case "width", "height", "batch_size" -> "EmptyLatentImage";
            default -> null;
        };
    }

    private static String inputName(String key) {
        return "sampler".equals(key) ? "sampler_name" : key;
    }

    static Result normalize(JsonNode params) {
        ObjectNode out = M.createObjectNode();
        List<String> problems = new ArrayList<>();
        JsonNode p = params;
        try {
            if (p != null && p.isTextual()) p = M.readTree(p.asText());
        } catch (Exception e) {
            return new Result(out, List.of("`params` is not valid JSON: " + e.getMessage()));
        }
        if (p == null || p.isMissingNode() || p.isNull()) return new Result(out, problems);
        if (!p.isObject()) return new Result(out, List.of("`params` must be an object"));
        Iterator<Map.Entry<String, JsonNode>> it = p.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String node = nodeFor(e.getKey());
            if (e.getValue().isObject()) {                       // already keyed by node class
                ObjectNode target = out.has(e.getKey()) ? (ObjectNode) out.get(e.getKey()) : out.putObject(e.getKey());
                e.getValue().fields().forEachRemaining(f -> target.set(inputName(f.getKey()), f.getValue()));
            } else if (node != null) {                           // a flat setting
                ObjectNode target = out.has(node) ? (ObjectNode) out.get(node) : out.putObject(node);
                target.set(inputName(e.getKey()), e.getValue());
            } else {
                problems.add("unknown setting '" + e.getKey() + "'");
            }
        }
        return new Result(out, problems);
    }

    /** Human-readable form of the settings that will really be applied, e.g. "768×1024, 32 steps, cfg 7". */
    static List<String> describe(ObjectNode normalized) {
        List<String> parts = new ArrayList<>();
        JsonNode lat = normalized.path("EmptyLatentImage");
        if (lat.has("width") && lat.has("height")) parts.add(lat.path("width").asText() + "×" + lat.path("height").asText());
        JsonNode ks = normalized.path("KSampler");
        if (ks.has("steps")) parts.add(ks.path("steps").asText() + " steps");
        if (ks.has("cfg")) parts.add("cfg " + ks.path("cfg").asText());
        if (ks.has("sampler_name")) parts.add(ks.path("sampler_name").asText());
        if (ks.has("scheduler")) parts.add(ks.path("scheduler").asText());
        return parts;
    }
}
