package io.kaoto.forage.agent;

import org.apache.camel.CamelContext;
import org.apache.camel.component.langchain4j.agent.api.Agent;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.quarkus.test.QuarkusLikeCamelContext;
import io.kaoto.forage.core.util.config.ConfigStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentBeanFactoryTest {

    private static final String WRITER_KIND = "forage.writer.agent.model.kind";
    private static final String REVIEWER_KIND = "forage.reviewer.agent.model.kind";
    private static final String DEFAULT_KIND = "forage.agent.model.kind";

    private CamelContext context;
    private AgentBeanFactory factory;

    @BeforeEach
    void setUp() {
        CapturingChatModelProvider.reset();
        useContext(new QuarkusLikeCamelContext());
    }

    private void useContext(CamelContext camelContext) {
        context = camelContext;
        context.setApplicationContextClassLoader(getClass().getClassLoader());
        factory = new AgentBeanFactory();
        factory.setCamelContext(context);
    }

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY);
        System.clearProperty(WRITER_KIND);
        System.clearProperty(REVIEWER_KIND);
        System.clearProperty(DEFAULT_KIND);
        ConfigStore.getInstance().reload();
        CapturingChatModelProvider.reset();
        context.close();
    }

    @Test
    void createsTheConfiguredAgents() {
        configure(WRITER_KIND);

        // The test provider creates no chat model, so the factory gets as far as creating the agent and fails
        assertThatThrownBy(factory::configure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to create agent 'writer'");
        assertThat(CapturingChatModelProvider.capturedId()).isNotNull();
    }

    @Test
    void leavesTheAgentsTheRuntimeCreatesToIt() {
        configure(WRITER_KIND);
        System.setProperty(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY, "reviewer, writer");

        factory.configure();

        assertThat(CapturingChatModelProvider.capturedId()).isNull();
        assertThat(context.getRegistry().lookupByName("writer")).isNull();
    }

    @Test
    void stillCreatesTheAgentsTheRuntimeDoesNotKnow() {
        // For example an agent configured only when the application starts
        configure(WRITER_KIND, REVIEWER_KIND);
        System.setProperty(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY, "writer");

        assertThatThrownBy(factory::configure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to create agent 'reviewer'");
    }

    @Test
    void ignoresTheRuntimeManagedAgentsOutsideQuarkus() throws Exception {
        // The property is JVM-wide; camel export also runs the routes on plain Camel before it writes the project
        context.close();
        useContext(new DefaultCamelContext());
        configure(WRITER_KIND);
        System.setProperty(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY, "writer");

        assertThatThrownBy(factory::configure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to create agent 'writer'");
    }

    @Test
    void leavesTheDefaultAgentToTheRuntime() {
        configure(DEFAULT_KIND);
        System.setProperty(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY, AgentCreator.DEFAULT_AGENT);

        factory.configure();

        assertThat(CapturingChatModelProvider.capturedId()).isNull();
    }

    @Test
    void cleanupKeepsTheAgentsTheRuntimeCreated() {
        configure(WRITER_KIND, REVIEWER_KIND);
        System.setProperty(AgentBeanFactory.RUNTIME_MANAGED_AGENTS_PROPERTY, "writer");
        Agent runtimeAgent = (body, toolProvider) -> null;
        Agent factoryAgent = (body, toolProvider) -> null;
        context.getRegistry().bind("writer", runtimeAgent);
        context.getRegistry().bind("reviewer", factoryAgent);

        factory.cleanup();

        assertThat(context.getRegistry().lookupByName("writer")).isSameAs(runtimeAgent);
        assertThat(context.getRegistry().lookupByName("reviewer")).isNull();
    }

    private static void configure(String... modelKindKeys) {
        for (String key : modelKindKeys) {
            System.setProperty(key, CapturingChatModelProvider.KIND);
        }
        ConfigStore.getInstance().reload();
        // On this branch prefix discovery does not read system properties: creating the configuration registers them
        for (String key : modelKindKeys) {
            if (DEFAULT_KIND.equals(key)) {
                new AgentConfig();
            } else {
                new AgentConfig(key.substring("forage.".length(), key.indexOf(".agent.")));
            }
        }
    }
}
