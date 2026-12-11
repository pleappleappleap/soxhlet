package org.soxhlet.pipeline.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImageSourceTest {

    private final ImageSource source = new ImageSource();

    @Test
    void aFileUriIsRefusedWithAClearReason() {
        assertThatThrownBy(() -> source.fetch("file:///tmp/a.png"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fetched over HTTP");
    }

    @Test
    void aPlainPathIsRefused() {
        assertThatThrownBy(() -> source.fetch("/tmp/a.png")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMissingLocationIsRefused() {
        assertThatThrownBy(() -> source.fetch(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
