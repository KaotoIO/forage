package io.kaoto.forage.plugin;

import java.util.function.BiConsumer;
import java.util.function.Function;
import org.aesh.command.Command;
import org.aesh.command.converter.Converter;
import org.aesh.command.impl.internal.FieldAccessor;
import org.aesh.command.impl.internal.OptionType;
import org.aesh.command.impl.internal.ProcessedCommand;
import org.aesh.command.impl.internal.ProcessedOption;
import org.aesh.command.metadata.CommandMetadataProvider;
import org.aesh.command.metadata.MetadataProviderRegistry;
import org.aesh.command.metadata.MetadataRegistry;
import org.aesh.command.parser.CommandLineParserException;
import org.aesh.converter.CLConverterManager;
import org.apache.camel.dsl.jbang.core.commands.Run_AeshMetadata;

/**
 * The aesh metadata of {@link ForageRun}: the metadata that Camel generates for {@code Run}, and the Forage options
 * {@code --strict} and {@code --skip-validation}.
 *
 * <p>The Camel CLI parses its commands with metadata generated at build time, and aesh uses the metadata of a super
 * class for a command without metadata of its own: {@code ForageRun} would get the metadata of {@code Run}, which
 * misses the Forage options, and the CLI refuses a command with options its metadata does not have. The generated
 * metadata cannot be generated for {@code ForageRun} either, as it sets the fields of {@code Run} directly, which are
 * not visible from another package.
 *
 * <p>aesh looks the metadata up by class name: if two class loaders of the plugin registered it in one JVM, the last one
 * would serve the commands of both, and those of the other would fail. The Camel CLI adds the commands of a plugin once,
 * from the plugin instance it loads at startup, and reuses that instance for new command lines.
 */
final class ForageRunMetadata implements CommandMetadataProvider<ForageRun> {

    private static final MetadataRegistry REGISTRY =
            className -> ForageRun.class.getName().equals(className) ? new ForageRunMetadata() : null;

    private final Run_AeshMetadata run = new Run_AeshMetadata();

    /**
     * Registers the metadata with aesh, ahead of the registry of the Camel CLI. Registering it again does nothing.
     */
    static void register() {
        MetadataProviderRegistry.register(REGISTRY);
    }

    @Override
    public Class<ForageRun> commandType() {
        return ForageRun.class;
    }

    @Override
    public ForageRun newInstance() {
        return new ForageRun();
    }

    @Override
    public ProcessedCommand buildProcessedCommand(ForageRun command) throws CommandLineParserException {
        return withValidationOptions(run.buildProcessedCommand(command));
    }

    @Override
    public ProcessedCommand buildHelpProcessedCommand() throws CommandLineParserException {
        return withValidationOptions(run.buildHelpProcessedCommand());
    }

    @Override
    public boolean isGroupCommand() {
        return false;
    }

    @Override
    public Class<? extends Command>[] groupCommandClasses() {
        return run.groupCommandClasses();
    }

    @Override
    public String commandName() {
        return run.commandName();
    }

    @Override
    public String[] commandAliases() {
        return run.commandAliases();
    }

    private static ProcessedCommand withValidationOptions(ProcessedCommand command) {
        command.addOptionDirect(booleanOption(
                "strict",
                "Fail on property validation warnings",
                validation -> validation.strict,
                (validation, value) -> validation.strict = value));
        command.addOptionDirect(booleanOption(
                "skip-validation",
                "Skip property validation",
                validation -> validation.skipValidation,
                (validation, value) -> validation.skipValidation = value));
        // the lookup generated for Run does not know the options above: look the options up by name instead
        command.setGeneratedOptionLookup(null);
        return command;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ProcessedOption booleanOption(
            String name,
            String description,
            Function<PropertyValidationMixin, Boolean> getter,
            BiConsumer<PropertyValidationMixin, Boolean> setter) {
        Converter converter = CLConverterManager.getInstance().getConverter(Boolean.TYPE);
        // the help of the command is built without a command: the accessors only act on a ForageRun
        FieldAccessor accessor = new FieldAccessor() {
            @Override
            public void set(Object command, Object value) {
                if (command instanceof ForageRun forageRun) {
                    setter.accept(forageRun.validation, Boolean.TRUE.equals(value));
                }
            }

            @Override
            public Object get(Object command) {
                return command instanceof ForageRun forageRun ? getter.apply(forageRun.validation) : Boolean.FALSE;
            }
        };
        return ProcessedOption.createDirect(
                null, name, description, Boolean.TYPE, name, OptionType.BOOLEAN, converter, accessor);
    }
}
