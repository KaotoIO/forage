package io.kaoto.forage.agent;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.camel.CamelContext;
import org.apache.camel.component.langchain4j.agent.api.Agent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.kaoto.forage.core.annotations.FactoryType;
import io.kaoto.forage.core.annotations.ForageFactory;
import io.kaoto.forage.core.common.BeanFactory;
import io.kaoto.forage.core.util.config.ConfigStore;

/**
 * BeanFactory that registers Agent beans into the CamelContext registry.
 *
 * <p>Uses prefix auto-detection like JDBC and JMS factories. Agent prefixes are
 * detected from properties matching pattern {@code {prefix}.agent.*}.
 *
 * <p>Example configurations:
 * <pre>
 * # Single agent (no prefix needed)
 * agent.model.kind=ollama
 * agent.base.url=http://localhost:11434
 * agent.model.name=llama3
 *
 * # Multiple agents (prefixes auto-detected)
 * google.agent.model.kind=google-gemini
 * google.agent.api.key=your-key
 * google.agent.model.name=gemini-2.0-flash
 *
 * ollama.agent.model.kind=ollama
 * ollama.agent.base.url=http://localhost:11434
 * ollama.agent.model.name=llama3
 * </pre>
 */
@ForageFactory(
        value = "Agent",
        components = {"camel-langchain4j-agent"},
        description =
                "Creates AI agents with configurable chat models and memory providers for LangChain4j integration",
        type = FactoryType.AGENT,
        defaultBeanName = "agent",
        autowired = true,
        configClass = AgentConfig.class)
public class AgentBeanFactory implements BeanFactory {
    private static final Logger LOG = LoggerFactory.getLogger(AgentBeanFactory.class);

    /**
     * System property listing, comma-separated, the agents that the runtime creates itself. The Forage Quarkus
     * extension sets it, before Camel Quarkus builds the CamelContext, to the agents it found at build time and
     * creates at runtime initialization with the full runtime configuration. On a Camel Quarkus CamelContext this
     * factory leaves those agents to the runtime and still creates the others, for example agents configured only
     * when the application starts.
     */
    public static final String RUNTIME_MANAGED_AGENTS_PROPERTY = "io.kaoto.forage.agent.runtime-managed";

    private static final String QUARKUS_PACKAGE = "org.apache.camel.quarkus.";

    private CamelContext camelContext;

    @Override
    public void cleanup() {
        ClassLoader cl = camelContext.getApplicationContextClassLoader();
        Set<String> prefixes = AgentCreator.detectPrefixes(cl);
        Set<String> runtimeManaged = runtimeManagedAgents();

        for (String agentName : prefixes) {
            if (!runtimeManaged.contains(agentName)) {
                camelContext.getRegistry().unbind(agentName);
            }
        }
        if (!runtimeManaged.contains(AgentCreator.DEFAULT_AGENT)) {
            camelContext.getRegistry().unbind(AgentCreator.DEFAULT_AGENT);
        }
    }

    @Override
    public void configure() {
        ClassLoader cl = camelContext.getApplicationContextClassLoader();
        Set<String> prefixes = AgentCreator.detectPrefixes(cl);

        if (!prefixes.isEmpty()) {
            LOG.info("Detected agent prefixes: {}", prefixes);
            configureMultiAgent(prefixes, cl);
        } else if (AgentCreator.hasDefaultConfig(cl)) {
            LOG.info("Detected default agent configuration");
            configureDefaultAgent(cl);
        } else {
            LOG.debug("No agent configuration found, skipping agent registration");
        }
    }

    private void configureMultiAgent(Set<String> prefixes, ClassLoader cl) {
        Set<String> runtimeManaged = runtimeManagedAgents();
        for (String agentName : prefixes) {
            if (runtimeManaged.contains(agentName)) {
                LOG.debug("Skipping agent '{}': the runtime creates it", agentName);
            } else if (camelContext.getRegistry().lookupByNameAndType(agentName, Agent.class) == null) {
                AgentConfig agentConfig = new AgentConfig(agentName);
                Agent agent = AgentCreator.createAgent(agentConfig, agentName, cl);
                if (agent == null) {
                    throw new IllegalStateException(
                            "Failed to create agent '%s': AgentCreator returned null. ".formatted(agentName)
                                    + "Check that the model kind, provider dependency, and configuration are correct.");
                }
                camelContext.getRegistry().bind(agentName, agent);
                LOG.info("Registered Agent bean with name: {}", agentName);
            }
        }
    }

    private void configureDefaultAgent(ClassLoader cl) {
        if (runtimeManagedAgents().contains(AgentCreator.DEFAULT_AGENT)) {
            LOG.debug("Skipping agent '{}': the runtime creates it", AgentCreator.DEFAULT_AGENT);
        } else if (camelContext.getRegistry().lookupByNameAndType(AgentCreator.DEFAULT_AGENT, Agent.class) == null) {
            AgentConfig agentConfig = new AgentConfig();
            Agent agent = AgentCreator.createAgent(agentConfig, AgentCreator.DEFAULT_AGENT, cl);
            if (agent == null) {
                throw new IllegalStateException("Failed to create default agent: AgentCreator returned null. "
                        + "Check that the model kind, provider dependency, and configuration are correct.");
            }
            camelContext.getRegistry().bind(AgentCreator.DEFAULT_AGENT, agent);
            LOG.info("Registered default Agent bean with name: {}", AgentCreator.DEFAULT_AGENT);
        }
    }

    private Set<String> runtimeManagedAgents() {
        if (!isQuarkus(camelContext)) {
            // The property is JVM-wide: only the Quarkus application that set it creates these agents
            return Set.of();
        }
        String names = System.getProperty(RUNTIME_MANAGED_AGENTS_PROPERTY, "");
        return Arrays.stream(names.split(","))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toSet());
    }

    private static boolean isQuarkus(CamelContext camelContext) {
        for (Class<?> type = camelContext.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().startsWith(QUARKUS_PACKAGE)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void setCamelContext(CamelContext camelContext) {
        this.camelContext = camelContext;
        ConfigStore.getInstance().setClassLoader(camelContext.getApplicationContextClassLoader());
    }

    @Override
    public CamelContext getCamelContext() {
        return camelContext;
    }
}
