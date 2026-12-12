package org.soxhlet.pipeline.worker;

import java.util.List;
import java.util.Optional;

/**
 * Decides whether the agent may submit another generation for the current request.
 * Retries are allowed while they make progress. Progress is judged from the agent's
 * issue ledger and from how different the new picture is, not from its scores.
 */
final class RetryGuard {

    static final int CEILING = 10;
    static final int STALL_STREAK = 2;
    /** CLIP cosine similarity at or above which two images count as the same picture. */
    static final double SAME_PICTURE = 0.95;

    /**
     * One generated image of the current request, oldest first.
     * openIssues: the agent's own issues plus the reviewer's major defects.
     * criticMajors: how many major defects the reviewer found, or -1 if there is no review.
     */
    record Attempt(String imageUuid, boolean assessed, List<String> openIssues,
                   int criticMajors, Double similarityToPrevious, Double intentScore) {}

    private RetryGuard() {}

    /** The reason a new submission must not go ahead, or empty if it may. */
    static Optional<String> evaluate(List<Attempt> attempts) {
        if (attempts.isEmpty()) return Optional.empty();
        Attempt last = attempts.get(attempts.size() - 1);
        Attempt best = best(attempts);

        if (!last.assessed()) {
            return Optional.of("[ASSESS FIRST] You have not recorded an assessment of the last image ("
                    + last.imageUuid() + "). Call record_assessment before submitting another generation.");
        }
        if (last.openIssues().isEmpty()) {
            return Optional.of("[NOTHING TO FIX] Your assessment of the last image (" + last.imageUuid()
                    + ") lists no open problems, so there is nothing for another generation to improve. "
                    + "Call accept for it, or, if you now see a problem, record it with record_assessment.");
        }
        if (attempts.size() >= CEILING) {
            return Optional.of("[ATTEMPT LIMIT] This request has used " + attempts.size() + " generations. "
                    + bestAdvice(best));
        }
        int streak = stallStreak(attempts);
        if (streak >= STALL_STREAK) {
            Attempt latest = attempts.get(attempts.size() - 1);
            boolean samePicture = latest.similarityToPrevious() != null
                    && latest.similarityToPrevious() >= SAME_PICTURE;
            return Optional.of("[NO PROGRESS] The last " + streak + " attempts made no progress: "
                    + (samePicture ? "the picture is almost identical to the one before. "
                                   : "the number of problems did not go down. ")
                    + bestAdvice(best));
        }
        return Optional.empty();
    }

    private static String bestAdvice(Attempt best) {
        return "The best attempt so far is " + best.imageUuid() + " (" + best.openIssues().size()
                + " open problem(s)). Call accept for it, or call await_input and ask the user what to change. "
                + "Do not submit another generation.";
    }

    /**
     * Whether an attempt, compared with the one before it, got anywhere. Every image is judged on its own:
     * nothing about the earlier image's defects is handed to the agent or the reviewer. Only the counts
     * are compared. The picture must have changed, and there must be fewer problems than before, either
     * in the agent's list or in the reviewer's major defects.
     */
    private static boolean madeProgress(Attempt prev, Attempt cur) {
        boolean changed = cur.similarityToPrevious() == null || cur.similarityToPrevious() < SAME_PICTURE;
        boolean fewerIssues = cur.openIssues().size() < prev.openIssues().size();
        boolean fewerMajors = prev.criticMajors() >= 0 && cur.criticMajors() >= 0
                && cur.criticMajors() < prev.criticMajors();
        return changed && (fewerIssues || fewerMajors);
    }

    private static int stallStreak(List<Attempt> attempts) {
        int streak = 0;
        for (int i = attempts.size() - 1; i >= 1; i--) {
            if (madeProgress(attempts.get(i - 1), attempts.get(i))) break;
            streak++;
        }
        return streak;
    }

    /** Fewest open problems, then the higher intent score, then the earlier attempt. */
    private static Attempt best(List<Attempt> attempts) {
        Attempt best = attempts.get(0);
        for (Attempt a : attempts) {
            int byIssues = Integer.compare(a.openIssues().size(), best.openIssues().size());
            double ai = a.intentScore() == null ? -1 : a.intentScore();
            double bi = best.intentScore() == null ? -1 : best.intentScore();
            if (byIssues < 0 || (byIssues == 0 && ai > bi)) best = a;
        }
        return best;
    }
}
