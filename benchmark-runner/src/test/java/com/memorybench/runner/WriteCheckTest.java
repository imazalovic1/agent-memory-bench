package com.memorybench.runner;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WriteCheckTest {

    private static final Scenario.ExpectMemory EXPECT =
            new Scenario.ExpectMemory(List.of("Liquibase", "YAML"), List.of("HikariCP"));

    @Test
    void storeWithWhatItShouldKeepPasses() {
        var r = WriteCheck.evaluate(EXPECT, List.of("Migrations use Liquibase.", "Changelogs are YAML."));
        assertThat(r.label()).isEqualTo(WriteCheck.PASS);
        assertThat(r.failures()).isEmpty();
    }

    @Test
    void missingAndUnwantedFactsAreBothReported() {
        var r = WriteCheck.evaluate(EXPECT, List.of("Migrations use Liquibase.", "HikariCP pool size is 10."));
        assertThat(r.label()).isEqualTo(WriteCheck.FAIL);
        assertThat(r.failures()).containsExactly("missing:YAML", "present:HikariCP");
    }

    @Test
    void emptyOrNullStoreFailsContains() {
        assertThat(WriteCheck.evaluate(EXPECT, List.of()).failures()).containsExactly("missing:Liquibase", "missing:YAML");
        assertThat(WriteCheck.evaluate(EXPECT, null).label()).isEqualTo(WriteCheck.FAIL);
    }

    @Test
    void absentOnlyCheckPassesOnEmptyStore() {
        var onlyAbsent = new Scenario.ExpectMemory(null, List.of("HikariCP"));
        assertThat(WriteCheck.evaluate(onlyAbsent, List.of()).label()).isEqualTo(WriteCheck.PASS);
    }
}
