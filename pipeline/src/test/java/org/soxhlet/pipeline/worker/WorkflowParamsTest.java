package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowParamsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static WorkflowParams.Result norm(String json) throws Exception {
        return WorkflowParams.normalize(M.readTree(json));
    }

    @Test
    void flatSettingsAreMappedToTheirNodes() throws Exception {
        var r = norm("{\"cfg\":7.0,\"steps\":32,\"width\":768,\"height\":1024}");
        assertThat(r.problems()).isEmpty();
        assertThat(r.normalized().path("KSampler").path("steps").asInt()).isEqualTo(32);
        assertThat(r.normalized().path("KSampler").path("cfg").asDouble()).isEqualTo(7.0);
        assertThat(r.normalized().path("EmptyLatentImage").path("width").asInt()).isEqualTo(768);
        assertThat(r.normalized().path("EmptyLatentImage").path("height").asInt()).isEqualTo(1024);
    }

    @Test
    void samplerIsRenamedToWhatTheNodeExpects() throws Exception {
        var r = norm("{\"sampler\":\"dpmpp_2m\"}");
        assertThat(r.normalized().path("KSampler").path("sampler_name").asText()).isEqualTo("dpmpp_2m");
        var n = norm("{\"KSampler\":{\"sampler\":\"euler\"}}");
        assertThat(n.normalized().path("KSampler").path("sampler_name").asText()).isEqualTo("euler");
    }

    @Test
    void alreadyNestedSettingsPassThrough() throws Exception {
        var r = norm("{\"KSampler\":{\"cfg\":9},\"EmptyLatentImage\":{\"width\":512}}");
        assertThat(r.problems()).isEmpty();
        assertThat(r.normalized().path("KSampler").path("cfg").asInt()).isEqualTo(9);
    }

    @Test
    void anUnknownSettingIsAnErrorNotSilentlyDropped() throws Exception {
        var r = norm("{\"cfg\":7,\"zoom\":2}");
        assertThat(r.problems()).containsExactly("unknown setting 'zoom'");
    }

    @Test
    void aJsonStringIsAccepted() {
        var r = WorkflowParams.normalize(M.getNodeFactory().textNode("{\"steps\":20}"));
        assertThat(r.normalized().path("KSampler").path("steps").asInt()).isEqualTo(20);
    }

    @Test
    void describeShowsWhatWillReallyBeApplied() throws Exception {
        var r = norm("{\"cfg\":7.0,\"steps\":32,\"width\":768,\"height\":1024}");
        assertThat(WorkflowParams.describe(r.normalized())).containsExactly("768×1024", "32 steps", "cfg 7.0");
    }

    @Test
    void noParamsIsFine() {
        assertThat(WorkflowParams.normalize(null).problems()).isEmpty();
        assertThat(WorkflowParams.normalize(M.createObjectNode()).normalized().size()).isZero();
    }
}
