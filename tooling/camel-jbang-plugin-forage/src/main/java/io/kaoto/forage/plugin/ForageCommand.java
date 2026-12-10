package io.kaoto.forage.plugin;

import org.aesh.command.CommandDefinition;
import org.apache.camel.dsl.jbang.core.commands.CamelCommand;
import org.apache.camel.dsl.jbang.core.commands.CamelJBangMain;

@CommandDefinition(
        name = "forage",
        description = "Forage commands (use --help to see sub commands)",
        generateHelp = true)
public class ForageCommand extends CamelCommand {

    public ForageCommand() {}

    public ForageCommand(CamelJBangMain main) {
        setCamelMain(main);
    }

    @Override
    public Integer doCall() {
        return printHelp();
    }
}
