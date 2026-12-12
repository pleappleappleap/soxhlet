package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IntentChecksTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void aWellFormedReplyIsRead() {
        var c = IntentChecks.parse("{\"setting\": \"outer space with stars\", \"subject\": \"a red-haired woman\", "
                + "\"clothing\": \"a white one-piece swimsuit\"}", M);
        assertThat(c.path("setting").asText()).isEqualTo("outer space with stars");
        assertThat(c.path("clothing").asText()).isEqualTo("a white one-piece swimsuit");
    }

    @Test
    void nullsAndMissingKeysAreKept() {
        var c = IntentChecks.parse("```json\n{\"setting\": null, \"subject\": \"a horse\"}\n```", M);
        assertThat(c.path("setting").isNull()).isTrue();
        assertThat(c.path("clothing").isNull()).isTrue();
        assertThat(c.path("subject").asText()).isEqualTo("a horse");
    }

    @Test
    void theWordNoneIsNotAPhrase() {
        var c = IntentChecks.parse("{\"setting\": \"none\", \"subject\": \"a dog\"}", M);
        assertThat(c.path("setting").isNull()).isTrue();
    }

    @Test
    void anUnusableReplyIsRefusedWithAReason() {
        assertThatThrownBy(() -> IntentChecks.parse("I could not tell.", M)).hasMessageContaining("no JSON");
        assertThatThrownBy(() -> IntentChecks.parse("{\"setting\": null, \"subject\": null}", M)).hasMessageContaining("no checks");
        assertThatThrownBy(() -> IntentChecks.parse("{\"setting\": 5}", M)).hasMessageContaining("not text");
        assertThatThrownBy(() -> IntentChecks.parse("{\"setting\": \"" + "x".repeat(150) + "\"}", M)).hasMessageContaining("short phrase");
    }

    @Test
    void aLongSubjectIsAllowedButALongSettingIsNot() {
        var c = IntentChecks.parse("{\"setting\": \"a starfield\", \"subject\": \"" + "a woman ".repeat(20) + "\"}", M);
        assertThat(c.path("subject").asText().length()).isGreaterThan(100);
    }

    @Test
    void theChecksAreDescribedForTheUser() {
        var c = IntentChecks.parse("{\"setting\": \"a beach\", \"subject\": null, \"clothing\": \"a bikini\"}", M);
        assertThat(IntentChecks.describe(c)).isEqualTo("setting: a beach; clothing: a bikini");
    }
}
