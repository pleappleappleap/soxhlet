package org.soxhlet.pipeline.worker;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Limits on how hard the agent may push the image model in one step. A weight is a nudge, raised a little
 * at a time while the element is still weak; a negative prompt works through a few well-chosen terms, and
 * a long one dilutes every term in it.
 */
final class PromptLimits {

    /** The most a term's weight may rise from one attempt to the next. */
    static final double MAX_STEP = 0.2;
    /** No weight may exceed this, however gradually it was reached. */
    static final double CEILING = 1.5;
    /** The most terms the agent may add to the negative prompt in one generation. */
    static final int MAX_NEGATIVE_TERMS = 5;

    private static final Pattern WEIGHTED = Pattern.compile("^\\((.+):\\s*([0-9]*\\.?[0-9]+)\\s*\\)$");
    private static final double EPS = 1e-9;

    private PromptLimits() {}

    /** term text (lower case) to weight, for the weighted terms of a prompt. */
    static Map<String, Double> weights(String prompt) {
        Map<String, Double> out = new HashMap<>();
        if (prompt == null) return out;
        for (String term : NegativePrompt.split(prompt)) {
            Matcher m = WEIGHTED.matcher(term.strip());
            if (m.matches()) out.put(m.group(1).strip().toLowerCase(), Double.parseDouble(m.group(2)));
        }
        return out;
    }

    /** The reason a submission breaks the limits, or empty. previousPrompt: the last attempt's, or null. */
    static Optional<String> check(String previousPrompt, String prompt, String negativeAdditions) {
        List<String> problems = new ArrayList<>();
        Map<String, Double> before = weights(previousPrompt);
        for (Map.Entry<String, Double> e : weights(prompt).entrySet()) {
            double was = before.getOrDefault(e.getKey(), 1.0), now = e.getValue();
            if (now > CEILING + EPS) {
                problems.add("(" + e.getKey() + ":" + fmt(now) + ") is above the ceiling of " + fmt(CEILING));
            } else if (now - was > MAX_STEP + EPS) {
                problems.add("(" + e.getKey() + ":" + fmt(now) + ") raises the weight from " + fmt(was) + " by more than "
                        + fmt(MAX_STEP) + "; use at most " + fmt(was + MAX_STEP));
            }
        }
        int negatives = negativeAdditions == null ? 0 : NegativePrompt.split(negativeAdditions).size();
        if (negatives > MAX_NEGATIVE_TERMS) {
            problems.add("`negative` has " + negatives + " terms; the most allowed is " + MAX_NEGATIVE_TERMS
                    + ". Too many negatives is worse than too few: keep only the ones for problems you have seen");
        }
        if (problems.isEmpty()) return Optional.empty();
        return Optional.of("[LIMITS] " + String.join("; ", problems) + ". A weight is a nudge: start near 1.1 and "
                + "raise it a little on each retry while the element is still weak. Submit again within these limits.");
    }

    private static String fmt(double d) {
        return String.format(java.util.Locale.ROOT, "%.2f", d).replaceAll("0+$", "").replaceAll("\\.$", ".0");
    }
}
