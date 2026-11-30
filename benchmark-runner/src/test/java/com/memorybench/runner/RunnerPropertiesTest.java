package com.memorybench.runner;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RunnerPropertiesTest {

    private final RunnerProperties props = new RunnerProperties("test", Map.of(), "", 1,
            new RunnerProperties.Judge(false, "m"),
            Map.of("sonnet", new RunnerProperties.Price(2.00, 10.00)), null);

    @Test
    void costIsPerMillionTokens() {
        // 1M input * $2 + 0.5M output * $10 = $7
        assertThat(props.cost("sonnet", 1_000_000, 500_000)).isCloseTo(7.0, within(1e-9));
        assertThat(props.cost("sonnet", 1_000, 200)).isCloseTo(0.004, within(1e-9));
    }

    @Test
    void unknownOrMissingModelCostsNothing() {
        assertThat(props.cost("unknown", 1_000, 1_000)).isZero();
        assertThat(props.cost(null, 1_000, 1_000)).isZero();
        assertThat(new RunnerProperties("t", Map.of(), "", 1, null, null, null).cost("sonnet", 1, 1)).isZero();
    }
}
