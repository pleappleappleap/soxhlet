package org.soxhlet.pipeline.worker;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SettingCheckTest {

    @Test
    void aRivalSharingAWordWithTheSettingIsLeftOut() {
        var rivals = SettingCheck.rivalsFor("a home kitchen with a window");
        assertThat(rivals).doesNotContain("a kitchen");
        assertThat(rivals).contains("a swimming pool");
    }

    @Test
    void everyRivalStaysForASettingThatSharesNothing() {
        assertThat(SettingCheck.rivalsFor("outer space with stars")).hasSameSizeAs(SettingCheck.RIVALS);
    }

    @Test
    void wordsLikeSeaAndSkyRemoveTheMatchingRivals() {
        var rivals = SettingCheck.rivalsFor("the sea at sunset");
        assertThat(rivals).doesNotContain("a beach with sand and sea", "the sea and the sky");
    }
}
