package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;
import org.soxhlet.pipeline.worker.RetryGuard.Attempt;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RetryGuardTest {

    private static Attempt a(String id, List<String> open, boolean resolved, Double sim, Double intent) {
        return new Attempt(id, true, open, resolved, -1, false, sim, intent);   // no review
    }

    private static Attempt r(String id, List<String> open, boolean claimed, int majors, boolean fixed, Double sim) {
        return new Attempt(id, true, open, claimed, majors, fixed, sim, 6.0);
    }

    @Test
    void firstAttemptIsAlwaysAllowed() {
        assertThat(RetryGuard.evaluate(List.of())).isEmpty();
    }

    @Test
    void unassessedImageBlocksARetry() {
        var last = new Attempt("u1", false, List.of(), false, -1, false, null, null);
        assertThat(RetryGuard.evaluate(List.of(last))).get().asString().contains("ASSESS FIRST");
    }

    @Test
    void noOpenIssuesMeansNothingToFix() {
        var r = RetryGuard.evaluate(List.of(a("u1", List.of(), false, null, 8.0)));
        assertThat(r).get().asString().contains("NOTHING TO FIX").contains("u1");
    }

    @Test
    void aRetryThatFixesSomethingIsAllowed() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("earth in background", "hands at sides"), false, null, 5.0),
                a("u2", List.of("hands at sides"), true, 0.80, 6.0)));
        assertThat(r).isEmpty();
    }

    @Test
    void twoAttemptsWithoutProgressStopTheLoopAndNameTheBest() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x", "y"), false, null, 4.0),
                a("u2", List.of("x"), true, 0.70, 6.0),      // progress
                a("u3", List.of("x"), false, 0.80, 6.0),     // no progress
                a("u4", List.of("x"), false, 0.82, 6.0)));   // no progress
        assertThat(r).get().asString().contains("NO PROGRESS").contains("u2");
    }

    @Test
    void oneStalledAttemptIsStillAllowed() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x", "y"), false, null, 4.0),
                a("u2", List.of("x"), true, 0.70, 6.0),
                a("u3", List.of("x"), false, 0.80, 6.0)));
        assertThat(r).isEmpty();
    }

    @Test
    void anAlmostIdenticalPictureCountsAsNoProgressEvenIfIssuesWereClaimedResolved() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x", "y"), false, null, 4.0),
                a("u2", List.of("x"), true, 0.97, 5.0),
                a("u3", List.of("x"), true, 0.98, 5.0)));
        assertThat(r).get().asString().contains("NO PROGRESS").contains("almost identical");
    }

    @Test
    void theReviewersVerdictOutweighsTheAgentsClaimOfFixingMinorThings() {
        // The reviewer says the one major defect is still there; the agent claims to have fixed others.
        var r = RetryGuard.evaluate(List.of(
                r("u1", List.of("hand", "skin"), false, 1, false, null),
                r("u2", List.of("hand", "skin"), true, 1, false, 0.80),
                r("u3", List.of("hand", "skin"), true, 1, false, 0.80)));
        assertThat(r).get().asString().contains("NO PROGRESS");
    }

    @Test
    void aMajorDefectTheReviewerSaysIsFixedCountsAsProgress() {
        var r = RetryGuard.evaluate(List.of(
                r("u1", List.of("hand", "skin"), false, 1, false, null),
                r("u2", List.of("skin"), false, 0, true, 0.80)));
        assertThat(r).isEmpty();
    }

    @Test
    void theAgentsLedgerDecidesWhenThereWasNothingMajorToJudge() {
        var r = RetryGuard.evaluate(List.of(
                r("u1", List.of("earth not held"), false, 0, false, null),
                r("u2", List.of(), true, 0, false, 0.80)));
        assertThat(r).get().asString().contains("NOTHING TO FIX");   // all fixed: accept, not retry
    }

    @Test
    void theAttemptCeilingStopsAnOtherwiseProgressingLoop() {
        List<Attempt> attempts = new ArrayList<>();
        for (int i = 0; i < RetryGuard.CEILING; i++) {
            List<String> open = new ArrayList<>();
            for (int k = 0; k < RetryGuard.CEILING + 1 - i; k++) open.add("p" + k);
            attempts.add(a("u" + i, open, i > 0, i == 0 ? null : 0.5, 5.0));
        }
        assertThat(RetryGuard.evaluate(attempts)).get().asString().contains("ATTEMPT LIMIT");
    }

    @Test
    void bestAttemptHasFewestOpenIssuesThenHigherIntent() {
        var r = RetryGuard.evaluate(List.of(
                a("u1", List.of("x"), false, null, 9.0),
                a("u2", List.of("x", "y"), false, 0.5, 9.0),
                a("u3", List.of("x", "y", "z"), false, 0.5, 9.0)));
        assertThat(r).get().asString().contains("u1");
    }
}
