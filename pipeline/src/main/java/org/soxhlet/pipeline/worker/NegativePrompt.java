package org.soxhlet.pipeline.worker;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Adds the agent's terms to a workflow's own negative prompt without repeating any. */
final class NegativePrompt {

    private NegativePrompt() {}

    /** The workflow's base negative followed by those additions it does not already contain. */
    static String merge(String base, String additions) {
        String b = base == null ? "" : base.strip();
        if (additions == null || additions.isBlank()) return b;
        Set<String> seen = new HashSet<>();
        for (String t : split(b)) seen.add(t.toLowerCase());
        StringBuilder out = new StringBuilder(b);
        for (String t : split(additions)) {
            if (!seen.add(t.toLowerCase())) continue;
            if (out.length() > 0) out.append(", ");
            out.append(t);
        }
        return out.toString();
    }

    /** The terms in additions that existing does not already contain, without repeats. */
    static List<String> novel(String existing, String additions) {
        Set<String> seen = new HashSet<>();
        for (String t : split(existing == null ? "" : existing)) seen.add(t.toLowerCase());
        List<String> out = new ArrayList<>();
        if (additions == null) return out;
        for (String t : split(additions)) if (seen.add(t.toLowerCase())) out.add(t);
        return out;
    }

    /** Splits on commas that are not inside parentheses, so "(a, b:1.2)" stays one term. */
    static List<String> split(String s) {
        List<String> terms = new ArrayList<>();
        int depth = 0, start = 0;
        for (int i = 0; i <= s.length(); i++) {
            char c = i < s.length() ? s.charAt(i) : ',';
            if (c == '(') depth++;
            else if (c == ')' && depth > 0) depth--;
            else if (c == ',' && depth == 0) {
                String term = s.substring(start, i).strip();
                if (!term.isEmpty()) terms.add(term);
                start = i + 1;
            }
        }
        return terms;
    }
}
