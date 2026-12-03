package de.cmdjulian.kirc;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class KircVersionJavaTest {
    @Test
    void versionIsAccessibleFromJava() {
        assertThat(KircVersion.VERSION).isNotBlank();
        assertThat(KircVersion.USER_AGENT).startsWith("kirc/");
    }
}
