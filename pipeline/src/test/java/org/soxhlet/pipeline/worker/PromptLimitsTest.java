package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PromptLimitsTest {

    @Test
    void aFirstWeightMayBeNudgedAboveOneByAtMostAStep() {
        assertThat(PromptLimits.check(null, "a boat, (a lighthouse:1.2)", "")).isEmpty();
        assertThat(PromptLimits.check(null, "a boat, (a lighthouse:1.4)", "")).get().asString()
                .contains("LIMITS").contains("lighthouse").contains("1.2");
    }

    @Test
    void aWeightMayRiseGraduallyFromAttemptToAttempt() {
        assertThat(PromptLimits.check("a boat, (a lighthouse:1.2)", "a boat, (a lighthouse:1.4)", "")).isEmpty();
        assertThat(PromptLimits.check("a boat, (a lighthouse:1.2)", "a boat, (a lighthouse:1.5)", "")).get()
                .asString().contains("raises the weight");
    }

    @Test
    void noWeightMayPassTheCeilingEvenGradually() {
        assertThat(PromptLimits.check("a, (x:1.5)", "a, (x:1.6)", "")).get().asString().contains("ceiling");
    }

    @Test
    void loweringOrKeepingAWeightIsAlwaysFine() {
        assertThat(PromptLimits.check("a, (x:1.4)", "a, (x:1.1)", "")).isEmpty();
        assertThat(PromptLimits.check("a, (x:1.4)", "a, (x:1.4)", "")).isEmpty();
    }

    @Test
    void aTermIsMatchedByItsTextIgnoringCase() {
        assertThat(PromptLimits.check("a, (Big Hat:1.2)", "a, (big hat:1.4)", "")).isEmpty();
    }

    @Test
    void theNegativeIsLimitedToAFewTerms() {
        assertThat(PromptLimits.check(null, "a", "one, two, three, four, five")).isEmpty();
        assertThat(PromptLimits.check(null, "a", "one, two, three, four, five, six")).get().asString()
                .contains("6 terms").contains("5").contains("worse than too few");
    }

    @Test
    void aWeightedTermWithACommaInsideCountsAsOneNegativeTerm() {
        assertThat(PromptLimits.check(null, "a", "(one, two:1.2), three, four, five, six")).isEmpty();
    }

    @Test
    void plainPromptsAreUntouched() {
        assertThat(PromptLimits.check(null, "a boat, calm sea", null)).isEmpty();
    }
}
