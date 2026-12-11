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
     * resolvedAny: the agent's claim that it fixed something from the attempt before.
     * criticMajors: how many major defects the reviewer found, or -1 if there is no review.
     * criticFixedAny: the reviewer says an earlier major defect is now fixed.
     */
    record Attempt(String imageUuid, boolean assessed, List<String> openIssues, boolean resolvedAny,
                   int criticMajors, boolean criticFixedAny, Double similarityToPrevious, Double intentScore) {}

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
                    + "Emit accept for it, or, if you now see a problem, record it with record_assessment.");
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
                                   : "none of the earlier problems was resolved. ")
                    + bestAdvice(best));
        }
        return Optional.empty();
    }

    private static String bestAdvice(Attempt best) {
        return "The best attempt so far is " + best.imageUuid() + " (" + best.openIssues().size()
                + " open problem(s)). Emit accept for it, or emit await_input and ask the user what to change. "
                + "Do not submit another generation.";
    }

    /**
     * Whether an attempt, compared with the one before it, got anywhere. When the reviewer found major
     * defects in the earlier image, only the reviewer's verdict counts: the agent's own claim that it
     * fixed something does not override a reviewer who says the major defect is still there.
     * Otherwise (nothing major, or no review) the agent's ledger decides.
     */
    private static boolean madeProgress(Attempt prev, Attempt cur) {
        boolean changed = cur.similarityToPrevious() == null || cur.similarityToPrevious() < SAME_PICTURE;
        boolean improved;
        if (prev.criticMajors() > 0 && cur.criticMajors() >= 0) {
            improved = cur.criticFixedAny() || cur.criticMajors() < prev.criticMajors();
        } else {
            improved = cur.resolvedAny() || cur.openIssues().size() < prev.openIssues().size();
        }
        return changed && improved;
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
