package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PromptUpdateApprovalTest {

    @Test
    void aClearYesApproves() {
        assertThat(PromptUpdateApproval.approves("Yes, go ahead")).isTrue();
        assertThat(PromptUpdateApproval.approves("approved")).isTrue();
        assertThat(PromptUpdateApproval.approves("Make it so.")).isTrue();
    }

    @Test
    void aRefusalWinsOverAnApproval() {
        assertThat(PromptUpdateApproval.approves("yes but don't change the first part")).isFalse();
        assertThat(PromptUpdateApproval.approves("No")).isFalse();
        assertThat(PromptUpdateApproval.approves("ok, but wait")).isFalse();
    }

    @Test
    void anUnrelatedMessageDoesNotApprove() {
        assertThat(PromptUpdateApproval.approves("The image looks great")).isFalse();
        assertThat(PromptUpdateApproval.approves("")).isFalse();
        assertThat(PromptUpdateApproval.approves(null)).isFalse();
    }

    @Test
    void theDiffShowsOnlyChangedLines() {
        String d = PromptUpdateApproval.diff("a\nb\nc", "a\nB\nc\nd", 50);
        assertThat(d).contains("- b").contains("+ B").contains("+ d").doesNotContain("- a").doesNotContain("+ a");
    }

    @Test
    void identicalTextsHaveNoChange() {
        assertThat(PromptUpdateApproval.diff("x\ny", "x\ny", 50)).isEqualTo("(no change)");
    }

    @Test
    void aLongDiffIsCutOffAndSaysHowMuchWasLeftOut() {
        String d = PromptUpdateApproval.diff("", "1\n2\n3\n4\n5", 2);
        assertThat(d).contains("more changed lines");
    }
}
