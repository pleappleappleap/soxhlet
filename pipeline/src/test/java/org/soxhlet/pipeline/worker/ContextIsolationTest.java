package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ContextIsolationTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String A = "11111111-1111-1111-1111-111111111111";
    private static final String B = "22222222-2222-2222-2222-222222222222";

    private static String scoring(String uuid, String prompt) {
        return "[SCORING RESULT]\nimage_uuid: " + uuid + "\nverdict:    candidate\n\nCLIP score: 0.28\n\n"
                + "Generation prompt: " + prompt + "\nIndependent review:\n  - [major] hands are wrong\n";
    }

    @Test
    void anOldScoringResultKeepsTheUuidAndPromptButNotTheFindings() {
        String c = ContextIsolation.compactScoringResult(scoring(A, "a boat on the water"));
        assertThat(c).contains(A).contains("a boat on the water").doesNotContain("hands are wrong")
                .doesNotContain("CLIP");
    }

    @Test
    void textThatIsNotAScoringResultIsUntouched() {
        assertThat(ContextIsolation.compactScoringResult("hello")).isEqualTo("hello");
    }

    private static ObjectNode assistantCall(String name, String args) {
        ObjectNode m = M.createObjectNode().put("role", "assistant");
        ArrayNode calls = m.putArray("tool_calls");
        calls.addObject().put("id", "c1").putObject("function").put("name", name).put("arguments", args);
        return m;
    }

    @Test
    void whenANewImageArrivesOtherImagesLoseTheirFindingsAndTheNewOneKeepsItsOwn() {
        List<ObjectNode> conv = new ArrayList<>();
        conv.add(M.createObjectNode().put("role", "tool").put("content", scoring(A, "first")));
        conv.add(assistantCall("record_assessment", "{\"image_uuid\":\"" + A + "\",\"issues\":\"six fingers\"}"));
        conv.add(M.createObjectNode().put("role", "tool").put("content", scoring(B, "second")));
        conv.add(assistantCall("record_assessment", "{\"image_uuid\":\"" + B + "\",\"issues\":\"blurry\"}"));

        ContextIsolation.dropEarlier(conv, B, M);

        assertThat(conv.get(0).path("content").asText()).contains("EARLIER IMAGE").doesNotContain("hands are wrong");
        assertThat(conv.get(1).toString()).doesNotContain("six fingers").contains(A);
        assertThat(conv.get(2).path("content").asText()).contains("hands are wrong");   // the current image
        assertThat(conv.get(3).toString()).contains("blurry");
    }

    @Test
    void uuidOfReadsTheImageLine() {
        assertThat(ContextIsolation.uuidOf(scoring(A, "x"))).isEqualTo(A);
        assertThat(ContextIsolation.uuidOf("nothing")).isNull();
    }
}
