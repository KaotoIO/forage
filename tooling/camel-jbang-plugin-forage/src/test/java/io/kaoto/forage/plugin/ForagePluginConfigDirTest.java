package io.kaoto.forage.plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests how the Forage commands find the configuration directory from the files they run or export.
 */
class ForagePluginConfigDirTest {

    private static final String CONFIG_DIR = "forage.config.dir";

    @TempDir
    Path tempDir;

    private Path app;
    private String previous;

    @BeforeEach
    void createProject() throws Exception {
        previous = System.clearProperty(CONFIG_DIR);
        app = Files.createDirectory(tempDir.resolve("app"));
        Files.writeString(app.resolve("route.camel.yaml"), "- from:\n    uri: timer:tick\n");
        Files.writeString(app.resolve("application.properties"), "forage.jdbc.db.kind=postgresql\n");
    }

    @AfterEach
    void restoreConfigDir() {
        if (previous != null) {
            System.setProperty(CONFIG_DIR, previous);
        } else {
            System.clearProperty(CONFIG_DIR);
        }
    }

    @Test
    void usesTheCommonParentOfTheFiles() {
        ForagePlugin.resolveConfigDir(List.of(
                app.resolve("route.camel.yaml").toString(),
                app.resolve("application.properties").toString()));

        assertThat(System.getProperty(CONFIG_DIR)).isEqualTo(normalized(app));
    }

    @Test
    void expandsAWildcardTheShellDidNotExpand() {
        // camel forage run 'app/*': Camel expands the wildcard itself, after the configuration directory is resolved
        ForagePlugin.resolveConfigDir(List.of(app + "/*"));

        assertThat(System.getProperty(CONFIG_DIR)).isEqualTo(normalized(app));
    }

    @Test
    void leavesAWildcardThatMatchesNothingToTheCommand() {
        ForagePlugin.resolveConfigDir(List.of(app + "/*.xml"));

        assertThat(System.getProperty(CONFIG_DIR)).isNull();
    }

    private static String normalized(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }
}
