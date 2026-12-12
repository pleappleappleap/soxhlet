package org.soxhlet.pipeline.worker;

/** Reads a plain-text reply from the agent (one that made no tool call). */
final class PlainReply {

    private PlainReply() {}

    /**
     * True if the reply ends by asking the user something: its last line ends with a question mark. Such a reply
     * is a question to the user, so the turn stops and waits for the answer; it is not narration to be nudged
     * into a tool call (which discards the question and goes on without the answer).
     */
    static boolean asksTheUser(String reply) {
        if (reply == null) return false;
        String[] lines = reply.strip().split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (line.isEmpty()) continue;
            line = line.replaceAll("[*_`\"'\\u201C\\u201D)\\]]+$", "").strip();
            return line.endsWith("?");
        }
        return false;
    }
}
