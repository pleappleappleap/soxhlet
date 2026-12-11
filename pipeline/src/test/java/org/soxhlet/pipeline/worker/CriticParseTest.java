package org.soxhlet.pipeline.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CriticParseTest {

    private final ObjectMapper m = new ObjectMapper();

    @Test
    void parsesAFencedReplyWithSeveritiesAndScores() {
        var r = Critic.parse("```json\n{\"defects\":[{\"text\":\"fused fingers\",\"severity\":\"major\"},"
                + "{\"text\":\"waxy skin\",\"severity\":\"minor\"}],\"photorealism\":6,"
                + "\"anatomical_coherence\":4,\"lighting_consistency\":5}\n```", m);
        assertThat(r.path("defects")).hasSize(2);
        assertThat(r.path("defects").get(0).path("severity").asText()).isEqualTo("major");
        assertThat(r.path("scores").path("anatomical_coherence").asDouble()).isEqualTo(4.0);
    }

    @Test
    void unwrapsAnArrayAroundTheObject() {
        var r = Critic.parse("[{\"defects\":[{\"text\":\"x\",\"severity\":\"major\"}]}]", m);
        assertThat(r.path("defects")).hasSize(1);
    }

    @Test
    void aBareStringDefectCountsAsMinorNotMajor() {
        var r = Critic.parse("{\"defects\":[\"waxy skin\"]}", m);
        assertThat(r.path("defects").get(0).path("severity").asText()).isEqualTo("minor");
    }

    @Test
    void readsThePreviousDefectStatuses() {
        var r = Critic.parse("{\"defects\":[],\"previous\":[{\"text\":\"a\",\"status\":\"fixed\"},"
                + "{\"text\":\"b\",\"status\":\"present\"}]}", m);
        assertThat(r.path("previous").get(0).path("status").asText()).isEqualTo("fixed");
        assertThat(r.path("previous").get(1).path("status").asText()).isEqualTo("present");
    }

    @Test
    void aReplyWithoutADefectListIsAnErrorNotAnEmptyReview() {
        assertThatThrownBy(() -> Critic.parse("{\"photorealism\":7}", m))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no defects list");
        assertThatThrownBy(() -> Critic.parse("sorry, I cannot", m))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Critic.parse("{\"defects\":[{\"text\":\"cut off", m))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
