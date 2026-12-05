package com.memorybench.dashboard;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentGatewayTest {

    @Test
    void eachVariantGetsItsOwnUserSoSharedHistoryCannotLeak() {
        assertThat(AgentGateway.scoped("demo-1", "none")).isEqualTo("demo-1.none");
        assertThat(AgentGateway.scoped("demo-1", "smart")).isNotEqualTo(AgentGateway.scoped("demo-1", "none"));
    }
}
