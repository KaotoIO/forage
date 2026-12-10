package io.kaoto.forage.plugin;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Stream;
import io.kaoto.forage.core.common.ExportCustomizer;

/**
 * Utility class for export configuration and version management in the Forage framework.
 */
public final class ExportHelper {

    public enum ResourceType {
        VERSIONS("versions.properties");

        private final String fileName;

        ResourceType(String fileName) {
            this.fileName = fileName;
        }

        public String getFileName() {
            return fileName;
        }
    }

    public static Stream<ExportCustomizer> getAllCustomizers() {
        return getAllCustomizers(Set.of());
    }

    /** @param quarkusModules the modules exported as quarkus.* configuration */
    public static Stream<ExportCustomizer> getAllCustomizers(Set<String> quarkusModules) {
        return getAllCustomizers(quarkusModules, null);
    }

    /**
     * @param quarkusModules the modules exported as quarkus.* configuration
     * @param scanDir        the directory to scan for Forage properties ({@code null}: the default one)
     */
    static Stream<ExportCustomizer> getAllCustomizers(Set<String> quarkusModules, Path scanDir) {
        return Stream.of(new CatalogDrivenExportCustomizer()
                .quarkusModules(quarkusModules)
                .scanDir(scanDir));
    }

    /**
     * Gets the quarkus version from the versions.properties file. (which is populated during buildtime)
     *
     * @return the quarkus version
     */
    public static String getQuarkusVersion() {
        return getString(
                "quarkus.version", ResourceType.VERSIONS, "Could not determine quarkus version from properties file.");
    }

    /**
     * Gets the Quarkus Platform version from the versions.properties file (populated at build time): the Platform
     * release that includes the Camel Quarkus version Forage is built with, for {@code camel.jbang.quarkusVersion}.
     *
     * @return the Quarkus Platform version
     */
    public static String getQuarkusPlatformVersion() {
        return getString(
                "quarkus.platform.version",
                ResourceType.VERSIONS,
                "Could not determine quarkus platform version from properties file.");
    }

    /**
     * Gets the camel version from the versions.properties file. (which is populated during buildtime)
     *
     * @return the camel version
     */
    public static String getCamelVersion() {
        return getString(
                "camel.version", ResourceType.VERSIONS, "Could not determine camel version from properties file.");
    }

    /**
     * Gets the Maven version range of the Camel CLI versions this plugin supports, from the versions.properties file.
     * (which is populated during buildtime)
     *
     * @return the supported Camel version range, e.g. {@code [4.23.0,4.24.0)}
     */
    public static String getSupportedCamelVersions() {
        return getString(
                "camel.jbang.plugin.camel-versions",
                ResourceType.VERSIONS,
                "Could not determine supported camel versions from properties file.");
    }

    /**
     * Gets the project version from the versions.properties file. (which is populated during buildtime)
     *
     * @return the project version
     */
    public static String getProjectVersion() {
        return getString(
                "project.version", ResourceType.VERSIONS, "Could not determine project version from properties file.");
    }

    /**
     * Reads property from the file versions.properties (which contains build time resolved versions)
     */
    public static String getString(String key, ResourceType resourceType, String error) {
        try {
            java.util.Properties properties = new java.util.Properties();
            try (InputStream is = ExportHelper.class.getClassLoader().getResourceAsStream(resourceType.getFileName())) {
                if (is != null) {
                    properties.load(is);
                    String version = properties.getProperty(key);
                    if (version != null && !version.trim().isEmpty()) {
                        return version;
                    }
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(error, e);
        }

        // Ultimate fallback
        return null;
    }
}
