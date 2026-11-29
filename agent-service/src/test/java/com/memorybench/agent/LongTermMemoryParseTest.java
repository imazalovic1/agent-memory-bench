package com.memorybench.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LongTermMemoryParseTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> existing = List.of("User is Marko", "Migrations use Flyway");

    @Test
    void parsesPlainJson() {
        assertThat(LongTermMemory.parseFacts(mapper, "{\"facts\": [\"a\", \"b\"]}", existing))
                .containsExactly("a", "b");
    }

    @Test
    void stripsCodeFencesAndProse() {
        String raw = """
                Here is the updated memory:
                ```json
                {"facts": ["Migrations use Liquibase with YAML changelogs"]}
                ```
                """;
        assertThat(LongTermMemory.parseFacts(mapper, raw, existing))
                .containsExactly("Migrations use Liquibase with YAML changelogs");
    }

    @Test
    void dropsBlankEntriesAndTrims() {
        assertThat(LongTermMemory.parseFacts(mapper, "{\"facts\": [\"  a \", \"\", \"   \"]}", existing))
                .containsExactly("a");
    }

    @Test
    void malformedResponseKeepsExistingFacts() {
        assertThat(LongTermMemory.parseFacts(mapper, "sorry, I can't do that", existing))
                .isEqualTo(existing);
        assertThat(LongTermMemory.parseFacts(mapper, "{\"facts\": [\"a\",", existing))
                .isEqualTo(existing);
    }

    @Test
    void emptyListKeepsExistingFacts() {
        assertThat(LongTermMemory.parseFacts(mapper, "{\"facts\": []}", existing)).isEqualTo(existing);
        assertThat(LongTermMemory.parseFacts(mapper, "{}", existing)).isEqualTo(existing);
    }

    @Test
    void emptyListWithNoExistingFactsIsEmpty() {
        assertThat(LongTermMemory.parseFacts(mapper, "{\"facts\": []}", List.of())).isEmpty();
    }
}
