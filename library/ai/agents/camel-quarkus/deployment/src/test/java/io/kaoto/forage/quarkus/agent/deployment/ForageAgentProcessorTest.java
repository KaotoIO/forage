package io.kaoto.forage.quarkus.agent.deployment;

import java.util.List;
import io.kaoto.forage.agent.AgentBeanFactory;
import io.kaoto.forage.agent.AgentConfig;
import io.quarkus.deployment.builditem.SystemPropertyBuildItem;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ForageAgentProcessorTest {

    @Test
    void handsTheDiscoveredAgentsToTheRuntime() {
        SystemPropertyBuildItem property = new ForageAgentProcessor()
                .runtimeManagedAgents(List.of(
                        new ForageAgentBuildItem("writer", new AgentConfig("writer")),
                        new ForageAgentBuildItem("reviewer", new AgentConfig("reviewer"))));

        assertThat(property.getKey()).isEqualTo(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY);
        assertThat(property.getValue()).isEqualTo("reviewer,writer");
    }

    @Test
    void clearsThePropertyWithoutAgents() {
        SystemPropertyBuildItem property = new ForageAgentProcessor().runtimeManagedAgents(List.of());

        assertThat(property.getValue()).isEmpty();
    }
}
