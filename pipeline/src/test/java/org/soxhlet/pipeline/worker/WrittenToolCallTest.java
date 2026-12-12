package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WrittenToolCallTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void aToolUseBlockIsRecognised() {
        assertThat(WrittenToolCall.looksLike(
                "{\"type\": \"tool_use\", \"id\": \"t\", \"name\": \"wait_for_result\", \"input\": {}}", M)).isTrue();
    }

    @Test
    void theNameArgumentsFormAndAFencedBlockAreRecognised() {
        assertThat(WrittenToolCall.looksLike("{\"name\":\"search_web\",\"arguments\":{\"query\":\"x\"}}", M)).isTrue();
        assertThat(WrittenToolCall.looksLike("```json\n{\"type\":\"tool_use\",\"name\":\"a\",\"input\":{}}\n```", M)).isTrue();
    }

    @Test
    void aCallWrittenLikeAFunctionIsRecognised() {
        assertThat(WrittenToolCall.looksLike("record_assessment(image_uuid=\"x\", intent_adherence=3)", M)).isTrue();
        assertThat(WrittenToolCall.looksLike("  wait_for_result (image_uuid=\"x\")", M)).isTrue();
        // a sentence that merely names a tool is ordinary text
        assertThat(WrittenToolCall.looksLike("I will call record_assessment next.", M)).isFalse();
        assertThat(WrittenToolCall.looksLike("accept this image? It is good.", M)).isFalse();
    }

    @Test
    void aDecisionObjectAndOrdinaryTextAreNot() {
        assertThat(WrittenToolCall.looksLike("{\"decision\":\"await_input\",\"message\":\"hi?\"}", M)).isFalse();
        assertThat(WrittenToolCall.looksLike("I will call the tool now", M)).isFalse();
        assertThat(WrittenToolCall.looksLike(null, M)).isFalse();
    }

    @Test
    void theCorrectionIsFirm() {
        assertThat(WrittenToolCall.CORRECTION).startsWith("NO.").contains("never carried out");
    }
}
