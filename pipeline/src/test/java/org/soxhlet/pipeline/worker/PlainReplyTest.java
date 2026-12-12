package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PlainReplyTest {

    @Test
    void aReplyEndingWithAQuestionAsksTheUser() {
        assertThat(PlainReply.asksTheUser("Done.\n\nShould I revise the prompt, or accept this image as-is?")).isTrue();
        assertThat(PlainReply.asksTheUser("What do you want me to change?\n")).isTrue();
        assertThat(PlainReply.asksTheUser("Shall I proceed with **this one**?**")).isTrue();
    }

    @Test
    void narrationAndStatementsDoNot() {
        assertThat(PlainReply.asksTheUser("Let me check the models first.")).isFalse();
        assertThat(PlainReply.asksTheUser("Why would that matter? It does not. I will retry now.")).isFalse();
        assertThat(PlainReply.asksTheUser("")).isFalse();
        assertThat(PlainReply.asksTheUser(null)).isFalse();
    }
}
