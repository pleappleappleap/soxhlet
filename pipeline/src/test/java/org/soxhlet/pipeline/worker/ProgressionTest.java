package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;
import org.soxhlet.pipeline.worker.Progression.Row;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProgressionTest {

    private static final String U1 = "11111111-1111-1111-1111-111111111111";
    private static final String U2 = "22222222-2222-2222-2222-222222222222";
    private static final String U3 = "33333333-3333-3333-3333-333333333333";
    private static final String U4 = "44444444-4444-4444-4444-444444444444";

    private static Row row(String u, String prompt, String neg, String params, Double intent, String... problems) {
        return new Row(u, prompt, neg, params, intent, List.of(problems));
    }

    @Test
    void anObviousFailureInTheMiddleIsLeftOutButNamed() {
        var rows = List.of(row(U1, "a", "", "{}", 5.0, "x"), row(U2, "a, b", "", "{}", 2.0, "no boat"),
                row(U3, "a, c", "", "{}", 4.0, "y"), row(U4, "a, c, d", "", "{}", 5.0, "z"));
        var sel = Progression.select(rows, U4);
        assertThat(sel.omitted()).extracting(Row::uuid).containsExactly(U2);
        assertThat(Progression.render(rows, U4)).contains("left out").contains(U2).contains("no boat");
    }

    @Test
    void theLatestAndThePresentedAttemptsAreKeptEvenIfTheyScoredBadly() {
        var rows = List.of(row(U1, "a", "", "{}", 1.0, "bad"), row(U2, "b", "", "{}", 1.0, "bad"));
        assertThat(Progression.select(rows, U1).omitted()).isEmpty();
    }

    @Test
    void anAttemptWithNoScoreIsKept() {
        var rows = List.of(row(U1, "a", "", "{}", null), row(U2, "b", "", "{}", 5.0));
        assertThat(Progression.select(rows, U2).omitted()).isEmpty();
    }

    @Test
    void diffNamesAddedAndRemovedPromptTermsAndNegatives() {
        var d = Progression.diff(row(U1, "a boat, calm sea", "blurry", "{}", 4.0),
                row(U2, "a boat, (lighthouse:1.3)", "blurry, cropped", "{}", 4.0));
        assertThat(d).contains("prompt added: (lighthouse:1.3)").contains("prompt removed: calm sea")
                .contains("negative added: cropped");
    }

    @Test
    void diffNamesChangedSettingsButNotTheSeed() {
        var d = Progression.diff(
                row(U1, "a", "", "{\"KSampler\":{\"cfg\":7,\"seed\":1}}", 4.0),
                row(U2, "a", "", "{\"KSampler\":{\"cfg\":8,\"seed\":2}}", 4.0));
        assertThat(d).contains("KSampler.cfg 7 → 8").doesNotContain("seed");
    }

    @Test
    void anIdenticalAttemptIsSaidToHaveChangedNothing() {
        var d = Progression.diff(row(U1, "a", "n", "{}", 4.0), row(U2, "a", "n", "{}", 4.0));
        assertThat(d).isEqualTo("no change to the prompt or settings");
    }

    @Test
    void aSingleAttemptHasNoProgression() {
        assertThat(Progression.render(List.of(row(U1, "a", "", "{}", 4.0)), U1)).isEmpty();
    }

    @Test
    void renderUsesFullUuidsAndEscapesTextFromTheModel() {
        var rows = List.of(row(U1, "a", "", "{}", 4.0, "<script>x</script>"), row(U2, "a, b", "", "{}", 5.0));
        String md = Progression.render(rows, U2);
        assertThat(md).contains("`" + U1 + "`").contains("/image/" + U2).doesNotContain("<script>");
    }
}
