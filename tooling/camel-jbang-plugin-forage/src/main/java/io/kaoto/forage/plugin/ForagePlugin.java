package io.kaoto.forage.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.camel.dsl.jbang.core.commands.CamelJBangMain;
import org.apache.camel.dsl.jbang.core.common.CamelJBangPlugin;
import org.apache.camel.dsl.jbang.core.common.CommandTree;
import org.apache.camel.dsl.jbang.core.common.Plugin;
import org.apache.camel.dsl.jbang.run.common.PluginExporter;
import org.apache.camel.dsl.jbang.run.common.PluginRunCustomizer;
import org.apache.camel.dsl.jbang.run.common.Printer;
import org.apache.camel.main.KameletMain;
import org.apache.camel.util.FileUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.kaoto.forage.core.common.ExportCustomizer;
import io.kaoto.forage.core.common.RuntimeType;
import io.kaoto.forage.plugin.config.ConfigCommand;
import io.kaoto.forage.plugin.config.ConfigReadCommand;
import io.kaoto.forage.plugin.config.ConfigWriteCommand;

@CamelJBangPlugin(name = "camel-jbang-plugin-forage", firstVersion = "4.16.0")
public class ForagePlugin implements Plugin {

    private static final Logger LOG = LoggerFactory.getLogger(ForagePlugin.class);

    @Override
    public void customize(CommandTree commandLine, CamelJBangMain main) {
        // customize() runs for `camel forage ...`; `camel run` and `camel export` only use the customizer/exporter
        CamelCompatibility.warnIfIncompatible();
        // before the commands are added: the CLI checks that ForageRun has metadata of its own
        ForageRunMetadata.register();
        commandLine.addSubcommand(
                "forage",
                new CommandTree(main.command(new ForageCommand()))
                        .addSubcommand(
                                "config",
                                new CommandTree(main.command(new ConfigCommand()))
                                        .addSubcommand("read", new CommandTree(main.command(new ConfigReadCommand())))
                                        .addSubcommand(
                                                "write", new CommandTree(main.command(new ConfigWriteCommand()))))
                        .addSubcommand("run", new CommandTree(main.command(new ForageRun())))
                        .addSubcommand("export", new CommandTree(main.command(new ForageExport()))));
    }

    @Override
    public Optional<PluginRunCustomizer> getRunCustomizer() {
        return Optional.of(this::beforeRun);
    }

    /**
     * Exporter is used to add runtime dependencies for both `camel run` and `camel export`
     */
    @Override
    public Optional<PluginExporter> getExporter() {
        return Optional.of(new PluginExporter() {
            @Override
            public Set<String> getDependencies(org.apache.camel.dsl.jbang.run.common.RuntimeType runtimeType) {
                CamelCompatibility.warnIfIncompatible();
                // gather dependencies across all (enabled) export customizers for the specific runtime
                return ExportHelper.getAllCustomizers()
                        .filter(ExportCustomizer::isEnabled)
                        .map(exportCustomizer ->
                                exportCustomizer.resolveRuntimeDependencies(RuntimeType.fromValue(runtimeType.name())))
                        .flatMap(Set::stream)
                        .collect(Collectors.toSet());
            }

            @Override
            public boolean contributeRuntimeDependencies() {
                return true;
            }

            @Override
            public void addSourceFiles(Path buildDir, String packageName, Printer printer) {
                // This exporter contributes only runtime dependencies, not source files.
            }
        });
    }

    private void beforeRun(KameletMain main, List<String> files) {
        CamelCompatibility.warnIfIncompatible();
        resolveConfigDir(files);
        propagateProfile(main);
        addCatalogDrivenRepos(main);
        validateProperties();
    }

    /**
     * Validates Forage properties when running via plain {@code camel run}.
     *
     * <p>Skipped when a Forage command ({@code camel forage run}/{@code camel forage export}) has
     * already validated with the user's {@code --skip-validation}/{@code --strict} flags, to avoid
     * printing warnings twice.
     *
     * <p>For plain {@code camel run} (where the Forage command options are not available),
     * validation is controlled via the {@code forage.validation.skip} system property (or
     * {@code FORAGE_VALIDATION_SKIP} environment variable) to skip validation, and
     * {@code forage.validation.strict} (or {@code FORAGE_VALIDATION_STRICT}) to fail the run on
     * validation warnings.
     *
     * <p>{@link PluginRunCustomizer#beforeRun} returns {@code void} and Camel JBang's {@code Run}
     * invokes it outside any try/catch, so in strict mode the only way to abort the run is to
     * throw. The exception propagates to the CLI's execution exception handler, which prints it
     * and exits with a non-zero code.
     */
    private static void validateProperties() {
        if (ForagePropertyValidator.consumeValidationHandled()) {
            return;
        }

        boolean skip = booleanOverride("forage.validation.skip", "FORAGE_VALIDATION_SKIP");
        boolean strict = booleanOverride("forage.validation.strict", "FORAGE_VALIDATION_STRICT");

        int result = ForagePropertyValidator.validateAndReport(new Printer.SystemOutPrinter(), skip, strict);
        if (result != 0) {
            throw new RuntimeException("Forage property validation failed in strict mode. "
                    + "Fix the reported warnings, or unset forage.validation.strict / FORAGE_VALIDATION_STRICT.");
        }
    }

    private static boolean booleanOverride(String systemProperty, String envVar) {
        String value = System.getProperty(systemProperty);
        if (value == null) {
            value = System.getenv(envVar);
        }
        return Boolean.parseBoolean(value);
    }

    // JVM-global side effect: sets camel.main.profile so ForagePropertyScanner can resolve the
    // active profile. Safe because camel run/export each run in their own JVM process — no cleanup
    // needed. Consistent with how forage.config.dir is handled in resolveConfigDir.
    private static void propagateProfile(KameletMain main) {
        if (System.getProperty("camel.main.profile") != null) {
            return;
        }
        String profile = main.getProfile();
        if (profile != null) {
            LOG.debug("Propagating camel.main.profile={} from KameletMain", profile);
            System.setProperty("camel.main.profile", profile);
        }
    }

    private static void addCatalogDrivenRepos(KameletMain main) {
        try {
            CatalogDrivenExportCustomizer customizer = new CatalogDrivenExportCustomizer();
            Set<String> repos = customizer.resolveRepositories();
            for (String repoUrl : repos) {
                addRepository(main, repoUrl);
            }
        } catch (Exception e) {
            LOG.warn("Failed to resolve catalog-driven repositories: {}", e.getMessage());
        }
    }

    private static void addRepository(KameletMain main, String repoUrl) {
        String existing = main.getRepositories();
        if (existing != null && existing.contains(repoUrl)) {
            return;
        }
        String repos = existing == null || existing.isBlank() ? repoUrl : existing + "," + repoUrl;
        main.setRepositories(repos);
    }

    /**
     * The files with their wildcards expanded. Camel expands a wildcard the shell did not, such as a quoted
     * {@code 'app/*'}, itself (CAMEL-26930), but only once the command runs or exports: after camel forage run and
     * camel forage export resolve the configuration directory from the files.
     */
    /**
     * @return the files with their wildcards expanded, or null when a wildcard matches nothing
     */
    private static List<String> expandWildcards(List<String> files) {
        List<String> expanded = new ArrayList<>(files);
        try {
            org.apache.camel.dsl.jbang.run.common.ExportHelper.expandWildcards(expanded);
            return expanded;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Derives the configuration directory from the file arguments, mirroring
     * how Camel's {@code Run} resolves its base directory.
     *
     * <ul>
     *   <li>Single directory argument (e.g., {@code camel run agent}) — use that directory</li>
     *   <li>Multiple files sharing a common parent different from CWD
     *       (e.g., shell-expanded {@code agent/*}) — use that common parent</li>
     *   <li>Otherwise — leave unset (CWD is fine)</li>
     * </ul>
     *
     * <p>Sets {@code forage.config.dir} system property so that {@code ConfigStore},
     * {@code ConfigHelper}, and {@code ForagePropertyValidator}
     * all resolve properties from the correct location.
     *
     * <p>Called from both the {@link PluginRunCustomizer} SPI ({@code camel run})
     * and {@link ForageRun} ({@code camel forage run}).
     */
    static void resolveConfigDir(List<String> files) {
        if (files == null || files.isEmpty()) {
            return;
        }
        files = expandWildcards(files);
        if (files == null) {
            // a wildcard that matches nothing: the command reports it (a path with a wildcard is invalid on Windows)
            return;
        }

        Path configDir = null;

        // Single directory argument
        if (files.size() == 1) {
            String name = FileUtil.stripTrailingSeparator(files.get(0));
            Path first = Path.of(name);
            if (Files.isDirectory(first)) {
                configDir = first;
            }
        }

        // Multiple files (e.g., shell-expanded glob) — find common parent
        if (configDir == null && files.size() > 1) {
            configDir = commonParent(files);
        }

        if (configDir != null) {
            Path cwd = Path.of("").toAbsolutePath();
            Path resolved = configDir.toAbsolutePath().normalize();
            if (!resolved.equals(cwd)) {
                LOG.debug("Setting forage.config.dir={} (derived from file arguments)", resolved);
                System.setProperty("forage.config.dir", resolved.toString());
            }
        }
    }

    /**
     * Returns the common parent directory of the given file paths,
     * or {@code null} if there is no single common parent.
     */
    static Path commonParent(List<String> filePaths) {
        Path common = null;
        for (String filePath : filePaths) {
            Path parent = Path.of(filePath).toAbsolutePath().normalize().getParent();
            if (parent == null) {
                return null;
            }
            if (common == null) {
                common = parent;
            } else if (!common.equals(parent)) {
                return null;
            }
        }
        return common;
    }
}
