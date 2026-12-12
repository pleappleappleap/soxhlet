package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Stops the agent repeating the same kind of change when it is not working. Each retry changes something;
 * this looks at what kind of thing it changed, not at what the problems were. When the last retries only
 * reworded the prompt and the image still falls short, another rewording is refused and the agent is told
 * which other kinds of change it has not tried in this request.
 */
final class ApproachGuard {

    enum Kind { WORDING, EMPHASIS, FRAMING, NEGATIVE, SETTINGS, MODEL }

    /** How many wording-only retries in a row are allowed; the next one is refused. */
    static final int WORDING_ONLY_LIMIT = 3;
    /** Intent score below which an image still falls short and another retry is expected. */
    static final double FALLS_SHORT = 7.0;

    /** What an attempt used. negative: the full negative prompt; params: the settings overrides as JSON. */
    record Use(String prompt, String negative, String paramsJson, String workflow, boolean loraOrGraphOps) {}

    private static final ObjectMapper M = new ObjectMapper();
    private static final Pattern WEIGHTED = Pattern.compile("\\(.*:\\s*[0-9]*\\.?[0-9]+\\s*\\)");
    private static final Pattern FRAMING = Pattern.compile("\\b(?:close-up|close up|closeup|waist up|bust|portrait|"
            + "full body|three-quarter|from the side|profile|from above|from below|low angle|high angle|wide shot|"
            + "medium shot|head and shoulders|over the shoulder|cowboy shot|from behind|from the front)\\b");

    private ApproachGuard() {}

    /** The kinds of change from one attempt to the next. Empty when nothing changed. */
    static Set<Kind> kinds(Use prev, Use cur) {
        Set<Kind> k = EnumSet.noneOf(Kind.class);
        List<String> added = NegativePrompt.novel(prev.prompt(), cur.prompt());
        List<String> removed = NegativePrompt.novel(cur.prompt(), prev.prompt());
        boolean reordered = added.isEmpty() && removed.isEmpty() && !norm(prev.prompt()).equals(norm(cur.prompt()));
        if (!added.isEmpty() || !removed.isEmpty() || reordered) k.add(Kind.WORDING);
        for (String t : added) if (WEIGHTED.matcher(t).find()) k.add(Kind.EMPHASIS);
        for (String t : concat(added, removed)) {
            if (FRAMING.matcher(t.toLowerCase()).find()) k.add(Kind.FRAMING);
        }
        if (!NegativePrompt.novel(prev.negative(), cur.negative()).isEmpty()
                || !NegativePrompt.novel(cur.negative(), prev.negative()).isEmpty()) k.add(Kind.NEGATIVE);
        if (settingsDiffer(prev.paramsJson(), cur.paramsJson())) k.add(Kind.SETTINGS);
        if (!norm(prev.workflow()).equals(norm(cur.workflow())) || cur.loraOrGraphOps()) k.add(Kind.MODEL);
        // A weighted or framing term is a different lever from plain rewording, not an instance of it.
        if (k.contains(Kind.EMPHASIS) || k.contains(Kind.FRAMING)) k.remove(Kind.WORDING);
        return k;
    }

    /** True when the change was only to the wording (or nothing at all). */
    static boolean wordingOnly(Set<Kind> kinds) {
        return kinds.isEmpty() || kinds.equals(EnumSet.of(Kind.WORDING));
    }

    /**
     * The reason a submission must not go ahead, or empty. attempts: what earlier attempts of this request
     * used, oldest first. lastIntent: the agent's intent score for the latest attempt, or null.
     */
    static Optional<String> evaluate(List<Use> attempts, Use proposed, Double lastIntent) {
        if (attempts.size() < WORDING_ONLY_LIMIT) return Optional.empty();
        if (lastIntent != null && lastIntent >= FALLS_SHORT) return Optional.empty();
        List<Set<Kind>> transitions = new ArrayList<>();
        for (int i = 1; i < attempts.size(); i++) transitions.add(kinds(attempts.get(i - 1), attempts.get(i)));
        Set<Kind> now = kinds(attempts.get(attempts.size() - 1), proposed);
        transitions.add(now);
        if (transitions.size() < WORDING_ONLY_LIMIT) return Optional.empty();
        for (int i = transitions.size() - WORDING_ONLY_LIMIT; i < transitions.size(); i++)
            if (!wordingOnly(transitions.get(i))) return Optional.empty();

        Set<Kind> used = EnumSet.noneOf(Kind.class);
        for (Set<Kind> t : transitions) used.addAll(t);
        List<String> untried = new ArrayList<>();
        for (Kind k : Kind.values()) if (k != Kind.WORDING && !used.contains(k)) untried.add(describe(k));
        return Optional.of("[CHANGE APPROACH] The last " + WORDING_ONLY_LIMIT + " attempts changed only the wording "
                + "of the prompt, and the image still falls short. More rewording is not fixing it, so this "
                + "submission is refused. Change something of a different kind. Not yet tried in this request: "
                + (untried.isEmpty() ? "nothing; every kind has been tried" : String.join("; ", untried))
                + ". Or stop: emit await_input and tell the user plainly what is not working; they will see the "
                + "attempts so far.");
    }

    /** The most times the same prompt, negative and settings may be sampled (each time with a new random seed). */
    static final int MAX_SAMPLES = 2;

    /** How many earlier attempts used exactly what the proposal would use. */
    static int samples(List<Use> attempts, Use proposed) {
        int n = 0;
        for (Use u : attempts) if (kinds(u, proposed).isEmpty()) n++;
        return n;
    }

    /** The kinds of change (other than rewording) already used somewhere in this request's attempts. */
    static Set<Kind> usedKinds(List<Use> attempts) {
        Set<Kind> used = EnumSet.noneOf(Kind.class);
        for (int i = 1; i < attempts.size(); i++) used.addAll(kinds(attempts.get(i - 1), attempts.get(i)));
        used.remove(Kind.WORDING);
        return used;
    }

    /** Descriptions of the kinds of change not yet tried in this request. */
    static List<String> untried(List<Use> attempts) {
        Set<Kind> used = usedKinds(attempts);
        List<String> out = new ArrayList<>();
        for (Kind k : Kind.values()) if (k != Kind.WORDING && !used.contains(k)) out.add(describe(k));
        return out;
    }

    /** True when the proposal changes something of a kind this request has not tried yet. */
    static boolean triesNewKind(List<Use> attempts, Use proposed) {
        if (attempts.isEmpty()) return false;
        Set<Kind> used = usedKinds(attempts);
        for (Kind k : kinds(attempts.get(attempts.size() - 1), proposed))
            if (k != Kind.WORDING && !used.contains(k)) return true;
        return false;
    }

    static String describe(Kind k) {
        return switch (k) {
            case WORDING -> "wording";
            case EMPHASIS -> "emphasis: weight the element that is missing or weak, e.g. (a lighthouse at dusk:1.1), then a little higher if still weak";
            case FRAMING -> "framing: ask for a shot that shows what matters, e.g. waist up, from the side, close-up";
            case NEGATIVE -> "negative prompt: name what must not appear in `negative`";
            case SETTINGS -> "settings: `params` such as cfg, steps, sampler, or the image size and aspect ratio";
            case MODEL -> "model: another workflow or checkpoint, a LoRA, or graph_ops";
        };
    }

    private static String norm(String s) { return s == null ? "" : s.strip(); }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    /** Settings overrides differ, ignoring the seed (it is random every time). */
    private static boolean settingsDiffer(String before, String after) {
        try {
            JsonNode a = M.readTree(before == null || before.isBlank() ? "{}" : before);
            JsonNode b = M.readTree(after == null || after.isBlank() ? "{}" : after);
            return !strip(a).equals(strip(b));
        } catch (Exception e) {
            return !norm(before).equals(norm(after));
        }
    }

    private static JsonNode strip(JsonNode n) {
        JsonNode copy = n.deepCopy();
        Iterator<Map.Entry<String, JsonNode>> it = copy.fields();
        while (it.hasNext()) {
            JsonNode v = it.next().getValue();
            if (v.isObject()) ((com.fasterxml.jackson.databind.node.ObjectNode) v).remove("seed");
        }
        return copy;
    }
}
