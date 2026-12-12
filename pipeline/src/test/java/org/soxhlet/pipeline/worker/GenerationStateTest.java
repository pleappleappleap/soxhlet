package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GenerationStateTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode obj(String json) throws Exception {
        return (ObjectNode) M.readTree(json);
    }

    private static final String CKPT =
            "{\"op\":\"set_input\",\"id\":\"4\",\"input\":\"ckpt_name\",\"value\":\"rv.safetensors\"}";

    @Test
    void aSubmissionThatSaysNothingKeepsEverything() throws Exception {
        ObjectNode state = GenerationState.stateOf(obj(
                "{\"prompt\":\"a\",\"workflow\":\"sd15_base.json\",\"params\":{\"cfg\":7,\"steps\":30},"
                        + "\"graph_ops\":[" + CKPT + "]}"), M);
        ObjectNode out = GenerationState.inherit(obj("{\"prompt\":\"b\"}"), state, M);
        assertThat(out.path("workflow").asText()).isEqualTo("sd15_base.json");
        assertThat(out.path("params").path("KSampler").path("cfg").asInt()).isEqualTo(7);
        assertThat(out.path("graph_ops").get(0).path("value").asText()).isEqualTo("rv.safetensors");
        assertThat(out.path("prompt").asText()).isEqualTo("b");
    }

    @Test
    void settingsAreMergedKeyByKey() throws Exception {
        ObjectNode state = GenerationState.stateOf(obj("{\"params\":{\"cfg\":7,\"steps\":30}}"), M);
        ObjectNode out = GenerationState.inherit(obj("{\"params\":{\"cfg\":9}}"), state, M);
        assertThat(out.path("params").path("KSampler").path("cfg").asInt()).isEqualTo(9);
        assertThat(out.path("params").path("KSampler").path("steps").asInt()).isEqualTo(30);
    }

    @Test
    void aNewSetInputOnTheSameTargetReplacesTheOldAndOthersStay() throws Exception {
        String steps = "{\"op\":\"set_input\",\"id\":\"3\",\"input\":\"denoise\",\"value\":0.9}";
        ObjectNode state = GenerationState.stateOf(obj("{\"graph_ops\":[" + CKPT + "," + steps + "]}"), M);
        String other = "{\"op\":\"set_input\",\"id\":\"4\",\"input\":\"ckpt_name\",\"value\":\"other.safetensors\"}";
        ObjectNode out = GenerationState.inherit(obj("{\"graph_ops\":[" + other + "]}"), state, M);
        assertThat(out.path("graph_ops")).hasSize(2);
        assertThat(out.path("graph_ops").toString()).contains("other.safetensors").doesNotContain("rv.safetensors")
                .contains("denoise");
    }

    @Test
    void graphEditsSentAsTextAreReadAsAList() throws Exception {
        ObjectNode state = GenerationState.stateOf(obj("{\"graph_ops\":[" + CKPT + "]}"), M);
        ObjectNode given = obj("{}");
        given.put("graph_ops", "[{\"op\":\"set_input\",\"id\":\"3\",\"input\":\"denoise\",\"value\":0.8}]");
        ObjectNode out = GenerationState.inherit(given, state, M);
        assertThat(out.path("graph_ops")).hasSize(2);
    }

    @Test
    void structuralEditsReplaceEarlierStructuralOnes() throws Exception {
        String add1 = "{\"op\":\"add_node\",\"id\":\"n1\",\"class_type\":\"LoraLoader\",\"inputs\":{}}";
        String add2 = "{\"op\":\"add_node\",\"id\":\"n2\",\"class_type\":\"VAELoader\",\"inputs\":{}}";
        ObjectNode state = GenerationState.stateOf(obj("{\"graph_ops\":[" + CKPT + "," + add1 + "]}"), M);
        ObjectNode out = GenerationState.inherit(obj("{\"graph_ops\":[" + add2 + "]}"), state, M);
        assertThat(out.path("graph_ops").toString()).contains("VAELoader").doesNotContain("LoraLoader")
                .contains("rv.safetensors");
    }

    @Test
    void lorasReplaceAndAnEmptyListClears() throws Exception {
        ObjectNode state = GenerationState.stateOf(obj("{\"loras\":[{\"name\":\"a.safetensors\"}]}"), M);
        assertThat(GenerationState.inherit(obj("{}"), state, M).path("loras")).hasSize(1);
        assertThat(GenerationState.inherit(obj("{\"loras\":[]}"), state, M).path("loras")).isEmpty();
    }

    @Test
    void anUnreadableListIsLeftAsGivenForTheSubmissionToRefuse() throws Exception {
        ObjectNode state = GenerationState.stateOf(obj("{\"graph_ops\":[" + CKPT + "]}"), M);
        ObjectNode given = obj("{}");
        given.put("graph_ops", "not a list");
        assertThat(GenerationState.inherit(given, state, M).path("graph_ops").asText()).isEqualTo("not a list");
    }

    @Test
    void anEmptyStateChangesNothing() throws Exception {
        ObjectNode given = obj("{\"prompt\":\"a\"}");
        assertThat(GenerationState.inherit(given, M.createObjectNode(), M)).isEqualTo(given);
    }
}
