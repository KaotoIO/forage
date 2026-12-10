package io.kaoto.forage.plugin;

import org.apache.camel.dsl.jbang.core.commands.CamelJBangMain;
import org.apache.camel.dsl.jbang.core.common.CommandTree;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Tests that {@code camel forage run} takes the options of {@code camel run} and the Forage validation options.
 */
class ForageRunTest {

    @BeforeAll
    static void registerMetadata() {
        ForageRunMetadata.register();
    }

    @Test
    void theCliAcceptsTheCommand() {
        // the CLI refuses a command that would get the metadata of Run while it has options of its own
        assertThatCode(() -> CommandTree.checkMetadataOf(new ForageRun())).doesNotThrowAnyException();
    }

    @Test
    void validationOptionsAreOffByDefault() throws Exception {
        ForageRun command = parse("route.camel.yaml");

        assertThat(command.validation.strict).isFalse();
        assertThat(command.validation.skipValidation).isFalse();
        assertThat(command.files).containsExactly("route.camel.yaml");
    }

    @Test
    void parsesTheValidationOptionsWithTheRunOptions() throws Exception {
        ForageRun command =
                parse("--strict", "--dep=camel:timer", "--port=18080", "route.camel.yaml", "app.properties");

        assertThat(command.validation.strict).isTrue();
        assertThat(command.validation.skipValidation).isFalse();
        assertThat(command.files).containsExactly("route.camel.yaml", "app.properties");
    }

    @Test
    void acceptsExplicitBooleanValues() throws Exception {
        ForageRun command = parse("--strict=true", "--skip-validation=false", "route.camel.yaml");

        assertThat(command.validation.strict).isTrue();
        assertThat(command.validation.skipValidation).isFalse();
    }

    @Test
    void anOptionValueIsNotTakenForAValidationOption() throws Exception {
        // aesh takes a value that starts with -- after =, as for every option of camel run
        ForageRun command = parse("--name=--skip-validation", "route.camel.yaml");

        assertThat(command.validation.skipValidation).isFalse();
        assertThat(command.files).containsExactly("route.camel.yaml");
    }

    private static ForageRun parse(String... args) throws Exception {
        ForageRun command = new CamelJBangMain().command(new ForageRun());
        new CommandTree(command).parse(args);
        return command;
    }
}
