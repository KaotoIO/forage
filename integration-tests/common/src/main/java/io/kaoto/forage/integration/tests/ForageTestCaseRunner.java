package io.kaoto.forage.integration.tests;

import java.util.List;
import org.citrusframework.GherkinTestActionRunner;
import org.citrusframework.TestAction;
import org.citrusframework.TestActionBuilder;
import org.citrusframework.TestCase;
import org.citrusframework.api.actions.camel.CamelIntegrationRunCustomizedActionBuilder;
import org.citrusframework.base.DefaultTestCaseRunner;
import org.citrusframework.camel.actions.CamelStopIntegrationAction;
import org.citrusframework.context.TestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.kaoto.forage.plugin.ExportHelper;

/**
 * Custom test case runner takes care of the quarkus version used by citrus framework
 */
public class ForageTestCaseRunner extends DefaultTestCaseRunner {
    private static final Logger LOG = LoggerFactory.getLogger(ForageTestCaseRunner.class);

    private final TestContext context;

    public ForageTestCaseRunner(TestContext context) {
        super(context);
        this.context = context;
    }

    public ForageTestCaseRunner(TestCase testCase, TestContext context) {
        super(testCase, context);
        this.context = context;
    }

    @Override
    public <T extends TestAction> GherkinTestActionRunner given(TestActionBuilder<T> builder) {
        if (builder instanceof CamelIntegrationRunCustomizedActionBuilder<?, ?> camelBuilder) {
            initializeTestAction(camelBuilder);
            try {
                return super.given(builder);
            } finally {
                stopIntegrationsWithTheirProcesses();
            }
        }
        return super.given(builder);
    }

    @Override
    public <T extends TestAction> GherkinTestActionRunner when(TestActionBuilder<T> builder) {
        if (builder instanceof CamelIntegrationRunCustomizedActionBuilder<?, ?> camelBuilder) {
            initializeTestAction(camelBuilder);
            try {
                return super.when(builder);
            } finally {
                stopIntegrationsWithTheirProcesses();
            }
        }
        return super.when(builder);
    }

    /**
     * Replaces the {@code camel stop} that Citrus runs at the end of the test for an integration it started (unless
     * the test turned {@code autoRemove} off) by stopping the processes of the integration, as
     * {@link IntegrationTestSetupExtension} does for the integration of a test class.
     *
     * <p>Citrus stops the launcher process it started, then each process of the launcher, and fails the test when
     * {@code camel stop} does not exit with 0. Since Camel 4.24, {@code camel stop} exits with 3 for a process that is
     * not a running integration, such as the CLI itself or an integration that has stopped or exited before the end
     * of the test. It also waits up to 60 seconds for the JVM of the integration to exit, and exits with 124 when it
     * keeps running once Camel has stopped, as the Spring Boot integrations and the Spring RabbitMQ ones of these
     * tests do.
     */
    private void stopIntegrationsWithTheirProcesses() {
        List<TestActionBuilder<?>> finalActions = context.getFinalActions();
        for (int i = 0; i < finalActions.size(); i++) {
            if (finalActions.get(i) instanceof CamelStopIntegrationAction.Builder stop) {
                String integrationName = stop.build().getIntegrationName();
                TestActionBuilder<TestAction> destroy = () -> testContext -> {
                    Object pid = testContext.getVariables().get(integrationName + ":pid");
                    if (pid != null) {
                        IntegrationTestSetupExtension.destroyProcess(integrationName, Long.parseLong(pid.toString()));
                    }
                };
                finalActions.set(i, destroy);
            }
        }
    }

    private <T extends TestAction> void initializeTestAction(CamelIntegrationRunCustomizedActionBuilder<?, ?> builder) {
        builder.withSystemProperty("camel.jbang.quarkusVersion", ExportHelper.getQuarkusVersion());
        String runtime = System.getProperty(
                IntegrationTestSetupExtension.RUNTIME_PROPERTY,
                System.getenv(IntegrationTestSetupExtension.RUNTIME_PROPERTY));
        if (runtime != null) {
            builder.withArg("--runtime=" + runtime);
            // CAMEL-23355 narrowed the export dry-run stub pattern from "*" to
            // "component:*", so bean references registered by ContextServicePlugin
            // are no longer stubbed and cause NoSuchBeanException during export.
            // Only needed for exported runtimes (spring-boot, quarkus), not plain Camel.
            builder.withArg("--ignore-loading-error");
        }
        logTextInBox(runtime);
    }

    private void logTextInBox(String text) {

        int totalLength = 80;

        var _text = "runtime: " + (text == null || text.isBlank() ? "camel-main" : text);

        String paddedText = " " + _text + " ";
        int textLength = paddedText.length();

        int dashLength = totalLength - textLength;
        int leftDashes = dashLength / 2;
        int rightDashes = dashLength - leftDashes;

        String line = "-".repeat(leftDashes) + paddedText + "-".repeat(rightDashes);

        LOG.info("-".repeat(totalLength));
        LOG.info(line);
        LOG.info("-".repeat(totalLength));
    }
}
