package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;
import org.soxhlet.pipeline.worker.RetryGuard.Attempt;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RetryGuardTest {

    private static Attempt a(String id, List<String> open, Double sim, Double intent) {
        return new Attempt(id, true, open, -1, sim, intent);   // no review
    }

    private static Attempt r(String id, List<String> open, int majors, Double sim) {
        return new Attempt(id, true, open, majors, sim, 6.0);
    }

    @Test
    void firstAttemptIsAlwaysAllowed() {
        assertThat(RetryGuard.evaluate(List.of())).isEmpty();
    }

    @Test
    void unassessedImageBlocksARetry() {
        var last = new Attempt("u1", false, List.of(), -1, null, null);
        assertThat(RetryGuard.evaluate(List.of(last))).get().asString().contains("ASSESS FIRST");
    }

    @Test
    void noOpenIssuesMeansNothingToFix() {
        var r = RetryGuard.evaluate(List.of(a("u1", List.of(), null, 8.0)));
        assertThat(r).get().asString().contains("NOTHING TO FIX").contains("u1");
    }

    @Test
    void aRetryWithFewerProblemsIsAllowed() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("earth in background", "hands at sides"), null, 5.0),
                a("u2", List.of("hands at sides"), 0.80, 6.0)));
        assertThat(r).isEmpty();
    }

    @Test
    void twoAttemptsWithoutProgressStopTheLoopAndNameTheBest() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x", "y"), null, 4.0),
                a("u2", List.of("x"), 0.70, 6.0),      // progress
                a("u3", List.of("x"), 0.80, 6.0),      // no progress
                a("u4", List.of("x"), 0.82, 6.0)));    // no progress
        assertThat(r).get().asString().contains("NO PROGRESS").contains("u2");
    }

    @Test
    void oneStalledAttemptIsStillAllowed() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x", "y"), null, 4.0),
                a("u2", List.of("x"), 0.70, 6.0),
                a("u3", List.of("x"), 0.80, 6.0)));
        assertThat(r).isEmpty();
    }

    @Test
    void anAlmostIdenticalPictureCountsAsNoProgressEvenWithFewerProblems() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x", "y", "z"), null, 4.0),
                a("u2", List.of("x", "y"), 0.97, 5.0),
                a("u3", List.of("x"), 0.98, 5.0)));
        assertThat(r).get().asString().contains("NO PROGRESS").contains("almost identical");
    }

    @Test
    void fewerMajorDefectsFromTheReviewerCountsAsProgress() {
        var r = RetryGuard.evaluate(List.of(
                r("u1", List.of("hand", "skin"), 2, null),
                r("u2", List.of("hand", "skin"), 1, 0.80)));
        assertThat(r).isEmpty();
    }

    @Test
    void theSameNumberOfProblemsIsNoProgress() {
        var r = RetryGuard.evaluate(List.of(
                r("u1", List.of("hand", "skin"), 1, null),
                r("u2", List.of("hand", "skin"), 1, 0.80),
                r("u3", List.of("hand", "skin"), 1, 0.80)));
        assertThat(r).get().asString().contains("NO PROGRESS");
    }

    @Test
    void theAttemptCeilingStopsAnOtherwiseProgressingLoop() {
        List<Attempt> attempts = new ArrayList<>();
        for (int i = 0; i < RetryGuard.CEILING; i++) {
            List<String> open = new ArrayList<>();
            for (int k = 0; k < RetryGuard.CEILING + 1 - i; k++) open.add("p" + k);
            attempts.add(a("u" + i, open, i == 0 ? null : 0.5, 5.0));
        }
        assertThat(RetryGuard.evaluate(attempts)).get().asString().contains("ATTEMPT LIMIT");
    }

    @Test
    void bestAttemptHasFewestOpenIssuesThenHigherIntent() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x"), null, 9.0),
                a("u2", List.of("x", "y"), 0.5, 9.0),
                a("u3", List.of("x", "y", "z"), 0.5, 9.0)));
        assertThat(r).get().asString().contains("u1");
    }
}
