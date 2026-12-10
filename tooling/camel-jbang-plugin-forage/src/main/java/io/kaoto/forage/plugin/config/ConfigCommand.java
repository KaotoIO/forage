package io.kaoto.forage.plugin.config;

import org.aesh.command.CommandDefinition;
import org.apache.camel.dsl.jbang.core.commands.CamelCommand;
import org.apache.camel.dsl.jbang.core.commands.CamelJBangMain;

@CommandDefinition(name = "config", description = "Forage configuration management commands", generateHelp = true)
public class ConfigCommand extends CamelCommand {

    public ConfigCommand() {}

    public ConfigCommand(CamelJBangMain main) {
        setCamelMain(main);
    }

    @Override
    public Integer doCall() {
        return printHelp();
    }
}
