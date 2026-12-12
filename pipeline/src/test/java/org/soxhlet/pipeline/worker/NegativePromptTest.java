package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NegativePromptTest {

    @Test
    void appendsNewTermsAfterTheBase() {
        assertThat(NegativePrompt.merge("blurry, watermark", "bad hands, extra fingers"))
                .isEqualTo("blurry, watermark, bad hands, extra fingers");
    }

    @Test
    void skipsTermsTheBaseAlreadyHasIgnoringCase() {
        assertThat(NegativePrompt.merge("blurry, Watermark", "watermark, fused fingers, BLURRY"))
                .isEqualTo("blurry, Watermark, fused fingers");
    }

    @Test
    void aWeightedTermWithACommaInsideStaysOneTerm() {
        assertThat(NegativePrompt.split("(bad hands, extra fingers:1.3), blurry"))
                .containsExactly("(bad hands, extra fingers:1.3)", "blurry");
    }

    @Test
    void noAdditionsLeavesTheBaseUnchanged() {
        assertThat(NegativePrompt.merge("blurry", null)).isEqualTo("blurry");
        assertThat(NegativePrompt.merge("blurry", "  ")).isEqualTo("blurry");
    }

    @Test
    void anEmptyBaseTakesTheAdditionsAlone() {
        assertThat(NegativePrompt.merge("", "bad hands")).isEqualTo("bad hands");
    }

    @Test
    void novelListsOnlyTermsNotAlreadyPresent() {
        assertThat(NegativePrompt.novel("blurry, bad hands", "Bad Hands, cgi, cgi, blurry, 3d render"))
                .containsExactly("cgi", "3d render");
    }

    @Test
    void novelIsEmptyWhenEverythingIsAlreadyThere() {
        assertThat(NegativePrompt.novel("blurry, cgi", "cgi, blurry")).isEmpty();
    }
}
