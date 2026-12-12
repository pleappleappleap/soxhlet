package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * How a request's attempts went, for the user, built from what is recorded rather than from the model's
 * wording. It shows the path, not every image: an attempt that scored very badly and was backed away from
 * is left out, but named, so nothing is hidden silently. Images are named by their uuid.
 */
final class Progression {

    /** Intent score at or below which an attempt counts as an obvious failure. */
    static final double OBVIOUS_FAIL = 2.0;
    private static final ObjectMapper M = new ObjectMapper();

    /** One image of the request. problems: the agent's issues plus the reviewer's major defects. */
    record Row(String uuid, String prompt, String negative, String paramsJson, Double intent, List<String> problems) {}

    record Selection(List<Row> shown, List<Row> omitted) {}

    private Progression() {}

    /** Obvious failures are left out, except the latest attempt and the one the agent is presenting. */
    static Selection select(List<Row> rows, String presentedUuid) {
        List<Row> shown = new ArrayList<>(), omitted = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            boolean fail = r.intent() != null && r.intent() <= OBVIOUS_FAIL;
            boolean keep = i == rows.size() - 1 || r.uuid().equals(presentedUuid);
            if (fail && !keep) omitted.add(r); else shown.add(r);
        }
        return new Selection(shown, omitted);
    }

    /** What an attempt changed from the one before it: prompt terms, negative terms and settings. */
    static String diff(Row prev, Row cur) {
        if (prev == null) return "first attempt";
        List<String> parts = new ArrayList<>();
        List<String> added = NegativePrompt.novel(prev.prompt(), cur.prompt());
        List<String> removed = NegativePrompt.novel(cur.prompt(), prev.prompt());
        if (!added.isEmpty()) parts.add("prompt added: " + String.join(", ", added));
        if (!removed.isEmpty()) parts.add("prompt removed: " + String.join(", ", removed));
        if (added.isEmpty() && removed.isEmpty() && !same(prev.prompt(), cur.prompt())) parts.add("prompt reordered");
        List<String> negAdded = NegativePrompt.novel(prev.negative(), cur.negative());
        List<String> negRemoved = NegativePrompt.novel(cur.negative(), prev.negative());
        if (!negAdded.isEmpty()) parts.add("negative added: " + String.join(", ", negAdded));
        if (!negRemoved.isEmpty()) parts.add("negative removed: " + String.join(", ", negRemoved));
        parts.addAll(paramChanges(prev.paramsJson(), cur.paramsJson()));
        return parts.isEmpty() ? "no change to the prompt or settings" : String.join("; ", parts);
    }

    private static boolean same(String a, String b) {
        return (a == null ? "" : a.strip()).equals(b == null ? "" : b.strip());
    }

    private static List<String> paramChanges(String before, String after) {
        List<String> out = new ArrayList<>();
        try {
            JsonNode a = M.readTree(before == null || before.isBlank() ? "{}" : before);
            JsonNode b = M.readTree(after == null || after.isBlank() ? "{}" : after);
            Iterator<Map.Entry<String, JsonNode>> nodes = b.fields();
            while (nodes.hasNext()) {
                Map.Entry<String, JsonNode> node = nodes.next();
                Iterator<Map.Entry<String, JsonNode>> fields = node.getValue().fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> f = fields.next();
                    JsonNode old = a.path(node.getKey()).path(f.getKey());
                    if (f.getKey().equals("seed") || old.equals(f.getValue())) continue;
                    out.add(node.getKey() + "." + f.getKey() + " " + (old.isMissingNode() ? "(unset)" : old.asText())
                            + " → " + f.getValue().asText());
                }
            }
        } catch (Exception e) {
            out.add("settings could not be compared");
        }
        return out;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("`", "'");
    }

    private static String shorten(String s, int n) {
        String t = esc(s).replaceAll("\\s+", " ").strip();
        return t.length() <= n ? t : t.substring(0, n - 1) + "…";
    }

    /** Markdown for the chat: a row of thumbnails, then one entry per attempt shown. Empty for fewer than two. */
    static String render(List<Row> rows, String presentedUuid) {
        if (rows.size() < 2) return "";
        Selection sel = select(rows, presentedUuid);
        StringBuilder sb = new StringBuilder("\n\n**How the attempts went** (").append(rows.size()).append(" attempts");
        if (!sel.omitted().isEmpty()) sb.append(", ").append(sel.omitted().size()).append(" left out");
        sb.append("):\n\n<div>");
        for (Row r : sel.shown()) {
            sb.append("<a href=\"/image/").append(r.uuid()).append("\" target=\"_blank\" rel=\"noopener\">")
              .append("<img src=\"/image/").append(r.uuid()).append("\" title=\"").append(r.uuid())
              .append("\" style=\"width:100px;margin:2px;display:inline-block\"></a>");
        }
        sb.append("</div>\n\n");
        for (Row r : sel.shown()) {
            Row prev = null;
            for (Row x : rows) { if (x.uuid().equals(r.uuid())) break; prev = x; }
            sb.append("- `").append(r.uuid()).append("`")
              .append(r.intent() != null ? " (intent " + (r.intent() % 1 == 0 ? String.valueOf(r.intent().intValue()) : r.intent()) + ")" : "")
              .append("\n  - Changed: ").append(diff(prev, r));
            if (!r.problems().isEmpty()) {
                sb.append("\n  - Problems: ");
                for (int i = 0; i < Math.min(3, r.problems().size()); i++)
                    sb.append(i > 0 ? "; " : "").append(shorten(r.problems().get(i), 140));
            }
            sb.append("\n");
        }
        if (!sel.omitted().isEmpty()) {
            sb.append("\nLeft out as clear failures: ");
            for (int i = 0; i < sel.omitted().size(); i++) {
                Row r = sel.omitted().get(i);
                sb.append(i > 0 ? "; " : "").append("`").append(r.uuid()).append("` (intent ")
                  .append(r.intent().intValue()).append(r.problems().isEmpty() ? "" : ": " + shorten(r.problems().get(0), 80))
                  .append(")");
            }
            sb.append("\n");
        }
        return sb.toString();
    }
}
