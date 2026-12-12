package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;
import org.soxhlet.pipeline.worker.ApproachGuard.Kind;
import org.soxhlet.pipeline.worker.ApproachGuard.Use;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ApproachGuardTest {

    private static Use use(String prompt) { return use(prompt, "blurry", "{}", "a.json"); }

    private static Use use(String prompt, String neg, String params, String wf) {
        return new Use(prompt, neg, params, wf, false);
    }

    @Test
    void plainRewordingIsWordingOnly() {
        assertThat(ApproachGuard.kinds(use("a boat, calm sea"), use("a boat, sailing, calm sea")))
                .containsExactly(Kind.WORDING);
    }

    @Test
    void aWeightedTermIsEmphasisNotWording() {
        assertThat(ApproachGuard.kinds(use("a boat"), use("a boat, (a lighthouse:1.4)")))
                .containsExactly(Kind.EMPHASIS);
    }

    @Test
    void aFramingTermIsFraming() {
        assertThat(ApproachGuard.kinds(use("a sailor"), use("a sailor, waist up, from the side")))
                .containsExactly(Kind.FRAMING);
    }

    @Test
    void negativeSettingsAndWorkflowChangesAreTheirOwnKinds() {
        assertThat(ApproachGuard.kinds(use("a", "x", "{}", "a.json"), use("a", "x, y", "{}", "a.json")))
                .containsExactly(Kind.NEGATIVE);
        assertThat(ApproachGuard.kinds(use("a", "x", "{\"KSampler\":{\"cfg\":7}}", "a.json"),
                use("a", "x", "{\"KSampler\":{\"cfg\":9}}", "a.json"))).containsExactly(Kind.SETTINGS);
        assertThat(ApproachGuard.kinds(use("a", "x", "{}", "a.json"), use("a", "x", "{}", "b.json")))
                .containsExactly(Kind.MODEL);
    }

    @Test
    void theSeedIsNotASettingsChange() {
        assertThat(ApproachGuard.kinds(use("a", "x", "{\"KSampler\":{\"seed\":1}}", "a.json"),
                use("a", "x", "{\"KSampler\":{\"seed\":2}}", "a.json"))).isEmpty();
    }

    @Test
    void thirdWordingOnlyRetryIsRefusedAndTheMessageListsWhatWasNotTried() {
        List<Use> attempts = List.of(use("a boat"), use("a boat, calm"), use("a boat, calm, sailing"));
        var r = ApproachGuard.evaluate(attempts, use("a boat, calm, sailing, blue"), 4.0);
        assertThat(r).get().asString().contains("CHANGE APPROACH").contains("emphasis").contains("framing")
                .contains("negative prompt").contains("settings").contains("model");
    }

    @Test
    void aDifferentKindOfChangeInTheProposalIsAllowed() {
        List<Use> attempts = List.of(use("a boat"), use("a boat, calm"), use("a boat, calm, sailing"));
        assertThat(ApproachGuard.evaluate(attempts, use("a boat, calm, sailing, (a flag:1.3)"), 4.0)).isEmpty();
    }

    @Test
    void aKindAlreadyTriedIsNotOfferedAgain() {
        List<Use> attempts = List.of(use("a boat"), use("a boat, (calm:1.3)"), use("a boat, (calm:1.3), x"),
                use("a boat, (calm:1.3), x, y"));
        var r = ApproachGuard.evaluate(attempts, use("a boat, (calm:1.3), x, y, z"), 4.0);
        assertThat(r).get().asString().doesNotContain("emphasis:");
    }

    @Test
    void anImageThatMeetsTheBarIsNotChallenged() {
        List<Use> attempts = List.of(use("a"), use("a, b"), use("a, b, c"));
        assertThat(ApproachGuard.evaluate(attempts, use("a, b, c, d"), 7.0)).isEmpty();
    }

    @Test
    void tooFewAttemptsAreNeverChallenged() {
        assertThat(ApproachGuard.evaluate(List.of(use("a"), use("a, b")), use("a, b, c"), 3.0)).isEmpty();
    }

    @Test
    void wordingOnlyHelper() {
        assertThat(ApproachGuard.wordingOnly(Set.of())).isTrue();
        assertThat(ApproachGuard.wordingOnly(Set.of(Kind.WORDING))).isTrue();
        assertThat(ApproachGuard.wordingOnly(Set.of(Kind.WORDING, Kind.NEGATIVE))).isFalse();
    }

    @Test
    void aNewKindOfChangeIsRecognisedAndARepeatedOneIsNot() {
        List<Use> attempts = List.of(use("a boat"), use("a boat, (calm:1.2)"), use("a boat, (calm:1.2), x"));
        assertThat(ApproachGuard.triesNewKind(attempts, use("a boat, (calm:1.2), x", "n", "{}", "a.json"))).isTrue();  // negative
        assertThat(ApproachGuard.triesNewKind(attempts, use("a boat, (calm:1.2), x, (y:1.2)"))).isFalse();            // emphasis again
        assertThat(ApproachGuard.untried(attempts)).anyMatch(d -> d.startsWith("negative"))
                .noneMatch(d -> d.startsWith("emphasis"));
    }

    @Test
    void identicalAttemptsAreCountedAsSamplesOfTheSamePrompt() {
        List<Use> attempts = List.of(use("a boat"), use("a boat, calm"), use("a boat, calm"));
        assertThat(ApproachGuard.samples(attempts, use("a boat, calm"))).isEqualTo(2);
        assertThat(ApproachGuard.samples(attempts, use("a boat"))).isEqualTo(1);
        assertThat(ApproachGuard.samples(attempts, use("a boat, calm, x"))).isZero();
        assertThat(ApproachGuard.MAX_SAMPLES).isEqualTo(2);
    }
}
