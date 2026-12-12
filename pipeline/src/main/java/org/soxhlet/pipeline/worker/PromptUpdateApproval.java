package org.soxhlet.pipeline.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Helpers for the approval of a change to the agent's own system prompt. The pipeline, not the model, keeps
 * the proposed text and shows the user a diff of exactly that text; it is applied only when the user's own
 * latest message approves and does not refuse.
 */
final class PromptUpdateApproval {

    private static final Pattern YES = Pattern.compile(
            "\\b(yes|yep|yeah|approve|approved|go ahead|do it|proceed|make it so|apply it|apply that|ok|okay|sure|engage)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NO = Pattern.compile(
            "\\b(no|nope|don't|dont|do not|stop|cancel|reject|rejected|not|wait|hold on)\\b", Pattern.CASE_INSENSITIVE);

    private PromptUpdateApproval() {}

    /** True when the message approves and contains no refusal. A refusal wins over an approval. */
    static boolean approves(String userMessage) {
        if (userMessage == null) return false;
        return YES.matcher(userMessage).find() && !NO.matcher(userMessage).find();
    }

    /** The changed lines between two texts, "- " for removed and "+ " for added, at most maxLines of them. */
    static String diff(String before, String after, int maxLines) {
        String[] a = before.split("\n", -1), b = after.split("\n", -1);
        int[][] lcs = new int[a.length + 1][b.length + 1];
        for (int i = a.length - 1; i >= 0; i--)
            for (int j = b.length - 1; j >= 0; j--)
                lcs[i][j] = a[i].equals(b[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
        List<String> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < a.length && j < b.length) {
            if (a[i].equals(b[j])) { i++; j++; }
            else if (lcs[i + 1][j] >= lcs[i][j + 1]) out.add("- " + a[i++]);
            else out.add("+ " + b[j++]);
        }
        while (i < a.length) out.add("- " + a[i++]);
        while (j < b.length) out.add("+ " + b[j++]);
        if (out.isEmpty()) return "(no change)";
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < Math.min(maxLines, out.size()); k++) sb.append(out.get(k)).append('\n');
        if (out.size() > maxLines) sb.append("… ").append(out.size() - maxLines).append(" more changed lines\n");
        return sb.toString().stripTrailing();
    }
}
