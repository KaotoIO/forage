package io.kaoto.forage.plugin.config;

import java.io.File;
import org.apache.camel.dsl.jbang.core.commands.CamelJBangMain;
import org.apache.camel.dsl.jbang.core.common.CommandTree;
import io.kaoto.forage.catalog.reader.ForageCatalogReader;
import io.kaoto.forage.config.editor.PropertiesFileStrategyType;

import static io.kaoto.forage.plugin.config.ConfigCommandTestSupport.getStrategy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the {@code --strategy} and {@code --dir} options of the {@code config} commands.
 */
class PropertiesFileStrategyOptionTest {

    @Test
    void optionDefaultsToApplication() throws Exception {
        ConfigReadCommand command = new ConfigReadCommand(new CamelJBangMain());
        new CommandTree(command).parse();
        assertThat(getStrategy(command)).isEqualTo("application");
    }

    @ParameterizedTest
    @ValueSource(strings = {"forage", "Forage", "FORAGE"})
    void optionAcceptsAnyCase(String value) throws Exception {
        ConfigWriteCommand command = new ConfigWriteCommand(new CamelJBangMain());
        new CommandTree(command).parse("--strategy", value);
        assertThat(PropertiesFileStrategyType.fromId(getStrategy(command)))
                .isEqualTo(PropertiesFileStrategyType.FORAGE);
    }

    @Test
    void optionDefersValidationToTheCommand() throws Exception {
        // the option accepts any value so that the command can report it as a JSON error
        ConfigWriteCommand command = new ConfigWriteCommand(new CamelJBangMain());
        new CommandTree(command).parse("-s", "app");
        assertThat(getStrategy(command)).isEqualTo("app");

        PropertiesFileStrategyOption option = new PropertiesFileStrategyOption();
        option.strategy = "app";
        assertThatThrownBy(() -> option.resolve(ForageCatalogReader.getInstance()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown properties file strategy 'app'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"~", "~/forage", "config", "/tmp/forage"})
    void directoryIsTakenAsWritten(String value) throws Exception {
        // aesh's own file converter would turn ~ into the parent of the home directory
        ConfigReadCommand read = new ConfigReadCommand(new CamelJBangMain());
        new CommandTree(read).parse("--dir", value);
        assertThat(read.directory).isEqualTo(new File(value));

        ConfigWriteCommand write = new ConfigWriteCommand(new CamelJBangMain());
        new CommandTree(write).parse("-d", value);
        assertThat(write.directory).isEqualTo(new File(value));
    }
}
