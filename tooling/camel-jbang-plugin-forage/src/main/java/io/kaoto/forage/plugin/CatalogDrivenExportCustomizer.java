package io.kaoto.forage.plugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.kaoto.forage.catalog.model.ConditionalBeanGroup;
import io.kaoto.forage.catalog.model.ConfigEntry;
import io.kaoto.forage.catalog.reader.ForageCatalogReader;
import io.kaoto.forage.config.editor.ForagePropertyParser;
import io.kaoto.forage.config.editor.PropertyKeys;
import io.kaoto.forage.core.common.ExportCustomizer;
import io.kaoto.forage.core.common.RuntimeType;

/**
 * Generic, catalog-driven export customizer that replaces all per-module customizers.
 * Uses the Forage catalog metadata to resolve runtime dependencies for any factory type.
 */
public class CatalogDrivenExportCustomizer implements ExportCustomizer {

    private static final Logger LOG = LoggerFactory.getLogger(CatalogDrivenExportCustomizer.class);
    private static final String FORAGE_PREFIX = "forage.";
    private static final String MVN_PREFIX = "mvn:";
    private static final String CAMEL_QUARKUS_EXTENSION_PREFIX = "org.apache.camel.quarkus:camel-quarkus-";
    private static final String CAMEL_QUARKUS_SUPPORT_PREFIX = "support-";
    private static final String CAMEL_QUARKUS_DEPLOYMENT_SUFFIX = "-deployment";

    private Map<String, Map<String, List<String>>> scannedProperties;
    private Boolean enabled;
    private Set<String> quarkusModules = Set.of();
    private Path scanDir;

    /** The modules exported as quarkus.* configuration: their Forage artifacts are not added. */
    CatalogDrivenExportCustomizer quarkusModules(Set<String> modules) {
        this.quarkusModules = modules;
        return this;
    }

    /** The directory to scan for Forage properties ({@code null}: forage.config.dir or the working directory). */
    CatalogDrivenExportCustomizer scanDir(Path dir) {
        this.scanDir = dir;
        return this;
    }

    @Override
    public boolean isEnabled() {
        if (enabled == null) {
            enabled = !getScannedProperties().isEmpty();
        }
        return enabled;
    }

    @Override
    public Set<String> resolveRuntimeDependencies(RuntimeType runtime) {
        Set<String> all = new LinkedHashSet<>();
        ForageCatalogReader catalog = ForageCatalogReader.getInstance();
        Map<String, Map<String, List<String>>> properties = getScannedProperties();

        String variantName = mapRuntimeToVariant(runtime);

        for (String factoryTypeKey : properties.keySet()) {
            Map<String, List<String>> factoryProperties = properties.get(factoryTypeKey);
            Set<String> dependencies = new LinkedHashSet<>();

            // 1. Add the factory variant GAV (or fall back to base if variant doesn't exist)
            var variantGav = catalog.getFactoryVariantGav(factoryTypeKey, variantName);
            if (variantGav.isPresent()) {
                dependencies.add(toJBangDependency(variantGav.get(), runtime));
            } else {
                // No variant-specific module; use base
                catalog.getFactoryVariantGav(factoryTypeKey, "base")
                        .map(gav -> toJBangDependency(gav, runtime))
                        .ifPresent(dependencies::add);
            }

            // 2. Add variant additional dependencies (e.g., camel:sql for camel-quarkus-sql)
            List<String> additionalDeps = catalog.getVariantAdditionalDependencies(factoryTypeKey, variantName);
            additionalDeps.stream().map(gav -> toJBangDependency(gav, runtime)).forEach(dependencies::add);

            // 3. Find bean-name config entries and resolve bean GAVs
            catalog.getFactoryMetadata(factoryTypeKey).ifPresent(metadata -> {
                if (metadata.configEntries() != null) {
                    for (ConfigEntry entry : metadata.configEntries()) {
                        if ("bean-name".equals(entry.getType())) {
                            // Extract the property suffix (e.g., "db.kind" from "forage.jdbc.db.kind")
                            String propSuffix = extractPropertySuffix(entry.getName(), factoryTypeKey);
                            if (propSuffix != null) {
                                // Collect ALL bean kind values across all instances
                                Set<String> beanKinds =
                                        findAllValues(factoryProperties, propSuffix, entry.isMultiValue());
                                if (beanKinds.isEmpty()
                                        && entry.getDefaultValue() != null
                                        && !entry.getDefaultValue().isEmpty()) {
                                    beanKinds = Set.of(entry.getDefaultValue());
                                }
                                for (String kind : beanKinds) {
                                    // Add bean GAVs
                                    Collection<String> beanGavs = catalog.getBeanGavs(kind);
                                    beanGavs.stream()
                                            .map(gav -> toJBangDependency(gav, runtime))
                                            .forEach(dependencies::add);

                                    // Add bean runtime dependencies for this variant
                                    List<String> beanDeps = catalog.getBeanRuntimeDependencies(kind, variantName);
                                    beanDeps.stream()
                                            .map(gav -> toJBangDependency(gav, runtime))
                                            .forEach(dependencies::add);
                                }
                            }
                        }
                    }
                }
            });

            // Provider-backed factories (for example Security Policy) select their
            // implementation through technology-specific property prefixes rather than a
            // generic bean-name property, and some beans are used as soon as a factory property
            // turns their feature on (for example the agent RAG pipeline). Add each bean artifact
            // whose configuration, or one of whose enabledBy entries, is present in the scanned
            // properties.
            addConfiguredBeanDependencies(
                    catalog, factoryTypeKey, factoryProperties, variantName, runtime, dependencies);

            // 4. Check conditional beans for runtime dependencies
            List<ConditionalBeanGroup> conditionalGroups = catalog.getConditionalBeans(factoryTypeKey);
            for (ConditionalBeanGroup group : conditionalGroups) {
                if (isConditionMet(group.getConfigEntry(), factoryProperties)) {
                    List<String> conditionalDeps =
                            catalog.getConditionalRuntimeDependencies(factoryTypeKey, group.getId(), variantName);
                    conditionalDeps.stream()
                            .map(gav -> toJBangDependency(gav, runtime))
                            .forEach(dependencies::add);
                }
            }

            if (quarkusModules.contains(factoryTypeKey)) {
                dependencies.removeIf(dependency -> dependency.startsWith("mvn:io.kaoto.forage:"));
            }
            all.addAll(dependencies);
        }

        LOG.debug("Resolved {} dependencies for runtime {}", all.size(), runtime);
        all.forEach(dep -> LOG.debug("  Dependency: {}", dep));

        return all;
    }

    private static void addConfiguredBeanDependencies(
            ForageCatalogReader catalog,
            String factoryTypeKey,
            Map<String, List<String>> factoryProperties,
            String variantName,
            RuntimeType runtime,
            Set<String> dependencies) {
        for (io.kaoto.forage.catalog.model.ForageBean bean : catalog.getAllBeansForFactory(factoryTypeKey)) {
            if (!isConfigured(bean, factoryTypeKey, factoryProperties)) {
                continue;
            }
            if (bean.getGav() != null && !bean.getGav().isBlank()) {
                dependencies.add(toJBangDependency(bean.getGav(), runtime));
            }
            if (bean.getRuntimeDependencies() != null) {
                List<String> beanDependencies = bean.getRuntimeDependencies().get(variantName);
                if (beanDependencies != null) {
                    beanDependencies.stream()
                            .map(gav -> toJBangDependency(gav, runtime))
                            .forEach(dependencies::add);
                }
            }
        }
    }

    /**
     * A bean is configured when one of its own config entries, or one of the factory config entries listed
     * in its {@code enabledBy}, is set in any instance.
     */
    private static boolean isConfigured(
            io.kaoto.forage.catalog.model.ForageBean bean,
            String factoryTypeKey,
            Map<String, List<String>> factoryProperties) {
        Stream<String> ownEntries = bean.getConfigEntries() == null
                ? Stream.empty()
                : bean.getConfigEntries().stream().map(ConfigEntry::getName);
        Stream<String> enabledBy = bean.getEnabledBy() == null ? Stream.empty() : bean.getEnabledBy().stream();
        return Stream.concat(ownEntries, enabledBy)
                .filter(name -> name != null && name.startsWith(FORAGE_PREFIX))
                .anyMatch(name -> isSet(name, factoryTypeKey, factoryProperties));
    }

    /**
     * Whether a config entry is set in any instance. The scanner groups keys without their instance name (see
     * {@link ForagePropertyParser}): factory properties relative to the factory key
     * ({@code forage.myAgent.agent.rag.max.results} and {@code forage.ollama.agent.rag.max.results} both become
     * {@code rag.max.results}), bean properties with their bean prefix ({@code forage.a1.ollama.model.name}
     * becomes {@code ollama.model.name}), and factory properties outside the factory prefix whole
     * ({@code forage.multi.agent.names} becomes {@code multi.agent.names}).
     */
    private static boolean isSet(String entryName, String factoryTypeKey, Map<String, List<String>> factoryProperties) {
        String entryKey = entryName.substring(FORAGE_PREFIX.length());
        String factoryPrefix = FORAGE_PREFIX + factoryTypeKey + ".";
        String factoryRelativeKey =
                entryName.startsWith(factoryPrefix) ? entryName.substring(factoryPrefix.length()) : null;
        return factoryProperties.keySet().stream()
                .anyMatch(key -> PropertyKeys.matches(key, entryKey)
                        || (factoryRelativeKey != null && PropertyKeys.matchesExactly(key, factoryRelativeKey)));
    }

    /**
     * Resolves additional Maven repository URLs from the catalog for active beans.
     * Used by {@link ForagePlugin} to conditionally add repos during {@code camel run}.
     */
    public Set<String> resolveRepositories() {
        Set<String> repositories = new LinkedHashSet<>();
        ForageCatalogReader catalog = ForageCatalogReader.getInstance();
        Map<String, Map<String, List<String>>> properties = getScannedProperties();

        for (String factoryTypeKey : properties.keySet()) {
            for (io.kaoto.forage.catalog.model.ForageBean bean : catalog.getAllBeansForFactory(factoryTypeKey)) {
                repositories.addAll(catalog.getBeanRepositories(bean.getName()));
            }
        }

        return repositories;
    }

    private Map<String, Map<String, List<String>>> getScannedProperties() {
        if (scannedProperties == null) {
            try {
                String configDir = System.getProperty("forage.config.dir");
                File workingDir = scanDir != null
                        ? scanDir.toFile()
                        : configDir != null ? new File(configDir) : new File(System.getProperty("user.dir"));
                ForageCatalogReader catalog = ForageCatalogReader.getInstance();
                scannedProperties = ForagePropertyScanner.scanProperties(workingDir, catalog);
            } catch (IOException e) {
                LOG.warn("Failed to scan for forage properties: {}", e.getMessage());
                scannedProperties = Map.of();
            }
        }
        return scannedProperties;
    }

    private static String mapRuntimeToVariant(RuntimeType runtime) {
        return switch (runtime) {
            case MAIN -> "base";
            case SPRING_BOOT -> "springboot";
            case QUARKUS -> "quarkus";
        };
    }

    /**
     * Converts a catalog GAV to the dependency form Camel JBang expects.
     * <p>
     * Catalog GAVs are stored as "groupId:artifactId[:version]", and Camel JBang expects them with the "mvn:"
     * prefix. For the Quarkus runtime only, the Camel Quarkus extensions that {@link #toCamelComponent(String)}
     * recognises use the "camel:" form instead; the other runtimes keep the declared coordinates.
     */
    static String toJBangDependency(String gav, RuntimeType runtime) {
        if (gav == null) {
            return null;
        }
        String rawGav = gav.startsWith(MVN_PREFIX) ? gav.substring(MVN_PREFIX.length()) : gav;
        if (runtime == RuntimeType.QUARKUS) {
            Optional<String> component = toCamelComponent(rawGav);
            if (component.isPresent()) {
                return component.get();
            }
        }
        return MVN_PREFIX + rawGav;
    }

    /**
     * Returns the "camel:" form of a Camel Quarkus extension without a version (e.g. "camel:sql" for
     * "org.apache.camel.quarkus:camel-quarkus-sql"), or empty for any other GAV.
     * <p>
     * Camel JBang declares the components a route uses in that form and maps them to the Camel Quarkus
     * extensions on export, so the same extension would otherwise be declared twice in the generated pom.xml.
     * Deployment and support artifacts have no Camel component counterpart, so they keep their Maven
     * coordinates, as do versioned GAVs.
     */
    private static Optional<String> toCamelComponent(String rawGav) {
        if (!rawGav.startsWith(CAMEL_QUARKUS_EXTENSION_PREFIX)) {
            return Optional.empty();
        }
        String component = rawGav.substring(CAMEL_QUARKUS_EXTENSION_PREFIX.length());
        if (component.isEmpty()
                || component.indexOf(':') >= 0
                || component.startsWith(CAMEL_QUARKUS_SUPPORT_PREFIX)
                || component.endsWith(CAMEL_QUARKUS_DEPLOYMENT_SUFFIX)) {
            return Optional.empty();
        }
        return Optional.of("camel:" + component);
    }

    /**
     * Extracts the property suffix from a full config entry name.
     * E.g., "forage.jdbc.db.kind" with factoryTypeKey "jdbc" -> "db.kind"
     */
    private static String extractPropertySuffix(String entryName, String factoryTypeKey) {
        if (entryName == null) {
            return null;
        }
        // Try with the factoryTypeKey first (e.g., "forage.jdbc." for jdbc factory)
        String prefix = FORAGE_PREFIX + factoryTypeKey + ".";
        if (entryName.startsWith(prefix)) {
            return entryName.substring(prefix.length());
        }
        // Fallback: extract the suffix using the entry's own prefix segment
        // This handles cases where the factoryTypeKey differs from the config entry prefix
        // (e.g., agent factory has key "multi" but bean-name entries use "forage.agent.*")
        if (entryName.startsWith(FORAGE_PREFIX)) {
            String remaining = entryName.substring(FORAGE_PREFIX.length());
            int dotIndex = remaining.indexOf('.');
            if (dotIndex > 0) {
                return remaining.substring(dotIndex + 1);
            }
        }
        return null;
    }

    /**
     * Finds all unique values for properties matching the given suffix.
     * Collects values from all named instances (e.g., both "mysql" and "postgresql"
     * from ds1.jdbc.db.kind=mysql and ds2.jdbc.db.kind=postgresql), from every value
     * of a placeholder suffix (e.g., "policy.{routeId}.name" for each route) and, for a
     * multi-value entry, every bean of a comma-separated list (e.g., "schedule,flip").
     * A single-value entry takes the value as one bean name.
     */
    private static Set<String> findAllValues(
            Map<String, List<String>> factoryProperties, String propSuffix, boolean multiValue) {
        Set<String> values = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : factoryProperties.entrySet()) {
            // Match direct property or property within a named instance
            if (PropertyKeys.matches(entry.getKey(), propSuffix)) {
                for (String value : entry.getValue()) {
                    if (multiValue) {
                        values.addAll(PropertyKeys.splitValues(value));
                    } else if (value != null && !value.isEmpty()) {
                        values.add(value);
                    }
                }
            }
        }
        return values;
    }

    /**
     * Checks if a conditional config entry is set to a truthy value in any instance.
     * The configEntry is the full property name (e.g., "forage.jdbc.transaction.enabled").
     */
    private static boolean isConditionMet(String configEntry, Map<String, List<String>> factoryProperties) {
        if (configEntry == null) {
            return false;
        }

        for (Map.Entry<String, List<String>> entry : factoryProperties.entrySet()) {
            String key = entry.getKey();
            if (configEntry.endsWith("." + key) || configEntry.equals(FORAGE_PREFIX + key)) {
                for (String value : entry.getValue()) {
                    if ("true".equalsIgnoreCase(value)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
