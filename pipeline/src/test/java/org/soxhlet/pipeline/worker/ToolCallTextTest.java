package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ToolCallTextTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void aToolUseBlockBecomesAToolCall() {
        var r = ToolCallText.extract("{\"type\": \"tool_use\", \"id\": \"t1\", \"name\": \"wait_for_result\", "
                + "\"input\": {\"image_uuid\": \"abc\"}}", M);
        assertThat(r).isPresent();
        var fn = r.get().get(0).path("function");
        assertThat(fn.path("name").asText()).isEqualTo("wait_for_result");
        assertThat(fn.path("arguments").asText()).contains("abc");
        assertThat(r.get().get(0).path("id").asText()).isEqualTo("t1");
    }

    @Test
    void aFencedBlockAndTheNameArgumentsFormAreAccepted() {
        assertThat(ToolCallText.extract("```json\n{\"name\":\"search_web\",\"arguments\":{\"query\":\"x\"}}\n```", M)).isPresent();
    }

    @Test
    void aDecisionObjectIsNotAToolCall() {
        assertThat(ToolCallText.extract("{\"decision\":\"await_input\",\"message\":\"hi?\"}", M)).isEmpty();
    }

    @Test
    void ordinaryTextAndBrokenJsonAreLeftAlone() {
        assertThat(ToolCallText.extract("I will call the tool now", M)).isEmpty();
        assertThat(ToolCallText.extract("{\"type\": \"tool_use\", \"name\": ", M)).isEmpty();
        assertThat(ToolCallText.extract(null, M)).isEmpty();
    }
}
