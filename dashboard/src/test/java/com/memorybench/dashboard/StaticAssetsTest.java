package com.memorybench.dashboard;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** The page and its assets ship in the jar, and the page loads them by the names they ship under. */
class StaticAssetsTest {

    private static String resource(String path) throws Exception {
        try (InputStream in = StaticAssetsTest.class.getResourceAsStream("/static/" + path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void pageReferencesItsAssets() throws Exception {
        String html = resource("index.html");
        assertThat(html).contains("href=\"styles.css\"", "src=\"app.js\"");
        assertThat(resource("styles.css")).contains("--series-1");
        assertThat(resource("app.js")).contains("/api/runs", "/api/chat");
    }
}
