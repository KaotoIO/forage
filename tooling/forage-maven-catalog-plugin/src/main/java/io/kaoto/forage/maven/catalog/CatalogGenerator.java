package io.kaoto.forage.maven.catalog;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;
import io.kaoto.forage.catalog.model.ConfigEntry;
import io.kaoto.forage.catalog.model.ConfigurationModule;
import io.kaoto.forage.catalog.model.FactoryVariant;
import io.kaoto.forage.catalog.model.FactoryVariants;
import io.kaoto.forage.catalog.model.FeatureBeans;
import io.kaoto.forage.catalog.model.ForageBean;
import io.kaoto.forage.catalog.model.ForageCatalog;
import io.kaoto.forage.catalog.model.ForageConfigurationCatalog;
import io.kaoto.forage.catalog.model.ForageFactory;
import io.kaoto.forage.catalog.model.QuarkusBean;
import io.kaoto.forage.catalog.model.QuarkusSelector;
import io.kaoto.forage.core.annotations.FactoryType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

/**
 * Core catalog generation logic for Forage components.
 *
 * This class generates a simplified catalog structure for Kaoto integration,
 * grouping factories with their platform variants, beans by feature, and config entries.
 */
public class CatalogGenerator {

    private final Log log;
    private final ObjectMapper objectMapper;
    private final ObjectMapper yamlObjectMapper;

    private String format = "json";
    private List<ExcludedBean> excludedBeans = List.of();
    /** Per module prefix: why the Quarkus export keeps it on forage.* (sorted: a stable catalog). */
    private final Map<String, String> quarkusUnsupported = new TreeMap<>();
    /** Per module prefix: how the Quarkus export creates its bean with camel.beans.* (sorted: a stable catalog). */
    private final Map<String, QuarkusBean> quarkusBeans = new TreeMap<>();

    public CatalogGenerator(Log log) {
        this.log = log;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);

        this.yamlObjectMapper = new ObjectMapper(new YAMLFactory());
    }

    /**
     * Generate a catalog from the given Maven project.
     *
     * @param project the Maven project to scan
     * @param outputDirectory the directory to write catalog files
     * @return the catalog generation result
     * @throws IOException if file operations fail
     * @throws CatalogValidationException if a scanned bean or factory would be missing from the catalog
     */
    public CatalogResult generateCatalog(MavenProject project, File outputDirectory, File rootDir)
            throws IOException, CatalogValidationException {
        log.info("Scanning project dependencies for Forage components...");

        List<ForageComponent> components = discoverComponents(project, rootDir);

        log.info("Found " + components.size() + " Forage components");

        addQuarkusProperties(project, components);

        return generateCatalog(components, project.getProperties(), outputDirectory);
    }

    /** Rejects a descriptor that mixes {@code quarkusProperties()}, {@code quarkusBean()} and a reason. */
    static void checkQuarkusDeclarations(String descriptorClass, boolean properties, boolean bean, boolean reason) {
        if ((properties || bean) && reason) {
            throw new IllegalStateException(
                    descriptorClass + " declares quarkusUnsupportedReason() with quarkusProperties() or quarkusBean()");
        }
        if (properties && bean) {
            throw new IllegalStateException(descriptorClass + " declares both quarkusProperties() and quarkusBean()");
        }
    }

    /**
     * Sets {@code quarkusProperty} / {@code quarkusUnit} on the config entries listed by a module descriptor's
     * {@code quarkusProperties()} (forageKey, quarkusKey, unit), and {@code quarkusIgnored} on those listed by
     * {@code quarkusIgnoredProperties()}, {@code quarkusHandled} on those listed by {@code quarkusHandledProperties()},
     * {@code quarkusRequired} on those listed by {@code quarkusRequiredProperties()} (Forage keys), and {@code quarkusSelector} on the entry named by {@code quarkusSelector()}. A descriptor without
     * {@code quarkusProperties()} may give {@code quarkusUnsupportedReason()}, written to the catalog's
     * {@code quarkusUnsupported} under its {@code modulePrefix()}. The descriptors are
     * loaded from the project classpath in an isolated class loader and read by reflection: the plugin does not depend
     * on the modules.
     */
    private void addQuarkusProperties(MavenProject project, List<ForageComponent> components) throws IOException {
        List<URL> urls = new ArrayList<>();
        for (Artifact artifact : project.getArtifacts()) {
            if (artifact.getFile() != null) {
                urls.add(artifact.getFile().toURI().toURL());
            }
        }
        try (URLClassLoader loader =
                new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            for (ForageComponent component : components) {
                for (String descriptorClass : component.getModuleDescriptors()) {
                    Class<?> type = loader.loadClass(descriptorClass);
                    Object descriptor = type.getConstructor().newInstance();
                    String module = (String) call(descriptor, "modulePrefix");
                    Method accessor;
                    try {
                        accessor = type.getMethod("quarkusProperties");
                    } catch (NoSuchMethodException e) {
                        accessor = null;
                    }
                    Object bean = optional(descriptor, "quarkusBean");
                    Object reason = optional(descriptor, "quarkusUnsupportedReason");
                    checkQuarkusDeclarations(descriptorClass, accessor != null, bean != null, reason != null);
                    if (accessor == null && bean == null) {
                        // no Quarkus export for this module
                        if (reason instanceof String text) {
                            quarkusUnsupported.put(module, text);
                        }
                        continue;
                    }
                    if (bean != null) {
                        quarkusBeans.put(module, quarkusBean(components, descriptorClass, module, bean));
                        checkBeanKeys(
                                descriptorClass,
                                quarkusBeans.get(module),
                                list(descriptor, "quarkusIgnoredProperties"),
                                list(descriptor, "quarkusHandledProperties"));
                    }
                    for (Object property : accessor == null ? List.of() : (List<?>) accessor.invoke(descriptor)) {
                        String forageKey = (String) call(property, "forageKey");
                        String name = "forage." + module + "."
                                + (forageKey.endsWith(".")
                                        ? forageKey.substring(0, forageKey.length() - 1)
                                        : forageKey);
                        String unit = (String) call(property, "unit");
                        for (ConfigEntry entry : entries(components, descriptorClass + ".quarkusProperties()", name)) {
                            entry.setQuarkusProperty((String) call(property, "quarkusKey"));
                            entry.setQuarkusUnit(unit.isEmpty() ? null : unit);
                        }
                    }
                    for (Object forageKey : list(descriptor, "quarkusIgnoredProperties")) {
                        String name = "forage." + module + "." + forageKey;
                        for (ConfigEntry entry :
                                entries(components, descriptorClass + ".quarkusIgnoredProperties()", name)) {
                            if (entry.getQuarkusProperty() != null) {
                                throw new IllegalStateException(descriptorClass + " lists " + name
                                        + " in both quarkusProperties() and quarkusIgnoredProperties()");
                            }
                            entry.setQuarkusIgnored(true);
                        }
                    }
                    for (Object forageKey : list(descriptor, "quarkusHandledProperties")) {
                        String name = "forage." + module + "." + forageKey;
                        entries(components, descriptorClass + ".quarkusHandledProperties()", name)
                                .forEach(entry -> entry.setQuarkusHandled(true));
                    }
                    for (Object forageKey : list(descriptor, "quarkusRequiredProperties")) {
                        String name = "forage." + module + "." + forageKey;
                        entries(components, descriptorClass + ".quarkusRequiredProperties()", name)
                                .forEach(entry -> entry.setQuarkusRequired(true));
                    }
                    Object selector = optional(descriptor, "quarkusSelector");
                    if (selector != null) {
                        String name = "forage." + module + "." + call(selector, "forageKey");
                        Map<String, Map<String, String>> kinds = null;
                        if (call(selector, "kinds") instanceof Map<?, ?> map) {
                            kinds = new TreeMap<>(); // sorted: a stable catalog
                            for (var kind : map.entrySet()) {
                                Map<String, String> keys = new TreeMap<>();
                                ((Map<?, ?>) kind.getValue()).forEach((k, v) -> keys.put((String) k, (String) v));
                                kinds.put((String) kind.getKey(), keys);
                            }
                        }
                        boolean defaultOnly = (Boolean) call(selector, "defaultOnly");
                        for (ConfigEntry entry : entries(components, descriptorClass + ".quarkusSelector()", name)) {
                            entry.setQuarkusSelector(new QuarkusSelector(kinds, defaultOnly));
                        }
                    }
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read the Quarkus properties of the module descriptors", e);
        }
    }

    /**
     * Reads a descriptor's {@code quarkusBean()}: the Forage keys it names must be config entries of the module, and
     * {@code requires} names the bean ({@code ""}) or one of its nested beans, a nested bean is a {@code #class:}
     * value and an index dependency a {@code groupId:artifactId}.
     */
    static QuarkusBean quarkusBean(List<ForageComponent> components, String descriptorClass, String module, Object bean)
            throws ReflectiveOperationException {
        List<String> create = strings(call(bean, "create"));
        Map<String, List<String>> properties = stringLists(call(bean, "properties"));
        Map<String, String> nested = new TreeMap<>();
        ((Map<?, ?>) call(bean, "nested")).forEach((k, v) -> nested.put((String) k, (String) v));
        List<String> reflection = strings(call(bean, "reflection"));
        List<String> indexDependencies = strings(call(bean, "indexDependencies"));
        List<String> resources = strings(call(bean, "resources"));
        Map<String, List<String>> requires = stringLists(call(bean, "requires"));
        Map<String, List<String>> values = stringLists(call(bean, "values"));
        List<String> nativeBuildArgs = strings(call(bean, "nativeBuildArgs"));
        String source = descriptorClass + ".quarkusBean()";
        Set<String> keys = new TreeSet<>(properties.keySet());
        keys.addAll(resources);
        keys.addAll(values.keySet());
        requires.values().forEach(keys::addAll);
        create.forEach(alternative -> keys.addAll(QuarkusBean.keys(alternative)));
        for (String key : keys) {
            entries(components, source, "forage." + module + "." + key);
        }
        if (create.isEmpty()) {
            throw new IllegalStateException(source + " has no create alternative");
        }
        for (String path : requires.keySet()) {
            if (!path.isEmpty() && !nested.containsKey(path)) {
                throw new IllegalStateException(source + " requires keys for " + path + ", not a nested bean");
            }
        }
        // the export writes these as they are
        for (var entry : nested.entrySet()) {
            if (!entry.getValue().startsWith("#class:")) {
                throw new IllegalStateException(source + " creates " + entry.getKey() + " without #class:");
            }
        }
        for (String dependency : indexDependencies) {
            if (!dependency.matches("[^:]+:[^:]+")) {
                throw new IllegalStateException(source + " lists " + dependency + ", not groupId:artifactId");
            }
        }
        return new QuarkusBean(
                create,
                properties,
                nested,
                reflection,
                indexDependencies,
                resources,
                requires,
                values,
                nativeBuildArgs);
    }

    /** Rejects a key the bean writes that is also ignored or handled: the export would still write it. */
    static void checkBeanKeys(String descriptorClass, QuarkusBean bean, List<?> ignored, List<?> handled) {
        Set<String> keys = new TreeSet<>(bean.getProperties().keySet());
        bean.getCreate().forEach(alternative -> keys.addAll(QuarkusBean.keys(alternative)));
        for (Object key : Stream.concat(ignored.stream(), handled.stream()).toList()) {
            if (keys.contains(key)) {
                throw new IllegalStateException(descriptorClass + " lists " + key
                        + " in quarkusBean() and in quarkusIgnoredProperties() or quarkusHandledProperties()");
            }
        }
    }

    private static List<String> strings(Object list) {
        return ((List<?>) list).stream().map(String.class::cast).toList();
    }

    /** A map of string lists, sorted: a stable catalog. */
    private static Map<String, List<String>> stringLists(Object map) {
        Map<String, List<String>> result = new TreeMap<>();
        ((Map<?, ?>) map).forEach((k, v) -> result.put((String) k, strings(v)));
        return result;
    }

    /** The config entries named {@code name}; fails when there is none. */
    private static List<ConfigEntry> entries(List<ForageComponent> components, String source, String name) {
        List<ConfigEntry> entries = components.stream()
                .filter(c -> c.getConfigurationProperties() != null)
                .flatMap(c -> c.getConfigurationProperties().stream())
                .filter(e -> name.equals(e.getName()))
                .toList();
        if (entries.isEmpty()) {
            throw new IllegalStateException(source + " lists " + name + ", not a config entry");
        }
        return entries;
    }

    private static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }

    /** The result of {@code method}, or {@code null} when the descriptor has no such method. */
    private static Object optional(Object target, String method) throws ReflectiveOperationException {
        try {
            return call(target, method);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static List<?> list(Object target, String method) throws ReflectiveOperationException {
        Object list = optional(target, method);
        return list == null ? List.of() : (List<?>) list;
    }

    /**
     * Generates the catalog files from already scanned components. Nothing is written when validation fails.
     */
    CatalogResult generateCatalog(List<ForageComponent> components, Properties projectProperties, File outputDirectory)
            throws IOException, CatalogValidationException {
        List<ForageFactory> factories = transformToSimplifiedCatalog(components, projectProperties);

        log.info("Generated " + factories.size() + " factories in simplified catalog");

        ForageCatalog catalog = new ForageCatalog();
        catalog.setVersion("2.1");
        catalog.setFactories(factories);
        catalog.setQuarkusUnsupported(quarkusUnsupported.isEmpty() ? null : quarkusUnsupported);
        catalog.setQuarkusBeans(quarkusBeans.isEmpty() ? null : quarkusBeans);
        catalog.setRuntimeVersions(collectRuntimeVersions(projectProperties));
        catalog.setGeneratedBy("forage-maven-catalog-plugin");
        catalog.setTimestamp(System.currentTimeMillis());

        List<File> generatedFiles = new ArrayList<>();

        switch (format.toLowerCase()) {
            case "json" -> generatedFiles.add(generateJsonCatalog(catalog, outputDirectory));
            case "yaml" -> generatedFiles.add(generateYamlCatalog(catalog, outputDirectory));
            default -> {
                generatedFiles.add(generateJsonCatalog(catalog, outputDirectory));
                generatedFiles.add(generateYamlCatalog(catalog, outputDirectory));
            }
        }

        // Generate the configuration catalog with ALL configs across all modules
        generatedFiles.addAll(generateConfigurationCatalog(components, outputDirectory));

        return new CatalogResult(factories.size(), generatedFiles);
    }

    /**
     * Resolves a GAV string that may be missing a version by looking up "{artifactId}.version"
     * in the Maven project properties. GAVs already containing a version are returned as-is.
     *
     * @param gav the GAV string (e.g., "mvn:io.quarkiverse.artemis:quarkus-artemis-jms")
     * @param projectProperties the Maven project properties
     * @return the GAV with version resolved, or the original GAV if no version found
     */
    private String resolveGavVersion(String gav, Properties projectProperties) {
        if (gav == null || projectProperties == null) {
            return gav;
        }

        // Strip "mvn:" prefix for parsing
        String rawGav = gav.startsWith("mvn:") ? gav.substring(4) : gav;
        String[] parts = rawGav.split(":");

        // Already has a version (groupId:artifactId:version)
        if (parts.length >= 3) {
            return gav;
        }

        // Only groupId:artifactId — try to resolve version from properties
        if (parts.length == 2) {
            String artifactId = parts[1];
            String versionProp = artifactId + ".version";
            String version = projectProperties.getProperty(versionProp);
            if (version != null && !version.isEmpty()) {
                log.debug("Resolved version for " + artifactId + " -> " + version + " (from property " + versionProp
                        + ")");
                String prefix = gav.startsWith("mvn:") ? "mvn:" : "";
                return prefix + rawGav + ":" + version;
            } else {
                log.warn("No version found for dependency " + gav + " (looked up property: " + versionProp + ")");
            }
        }

        return gav;
    }

    /**
     * Resolves versions in a list of GAV strings.
     */
    private List<String> resolveGavVersions(List<String> gavs, Properties projectProperties) {
        if (gavs == null || gavs.isEmpty()) {
            return gavs;
        }
        return gavs.stream().map(g -> resolveGavVersion(g, projectProperties)).toList();
    }

    /**
     * Resolves versions in a variant-keyed dependency map.
     */
    private Map<String, List<String>> resolveVariantDependencyVersions(
            Map<String, List<String>> deps, Properties projectProperties) {
        if (deps == null || deps.isEmpty()) {
            return deps;
        }
        Map<String, List<String>> resolved = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : deps.entrySet()) {
            resolved.put(entry.getKey(), resolveGavVersions(entry.getValue(), projectProperties));
        }
        return resolved;
    }

    /**
     * Transform component-based structure to simplified factory-centric catalog.
     */
    private List<ForageFactory> transformToSimplifiedCatalog(
            List<ForageComponent> components, Properties projectProperties) throws CatalogValidationException {
        ConfigMappings configMappings = collectConfigMappings(components);
        log.info("Found " + configMappings.classToConfigName.size() + " Config classes total");

        CollectedData data = collectDataFromComponents(components, configMappings, projectProperties);

        associateBeansWithFactories(data, configMappings.classToConfigName);
        associateConfigEntriesWithFactories(data, configMappings.classToArtifactId);
        new FactoryUiMetadata(log).enrich(components, data.factoryMap.values());

        List<String> problems = validateCompleteness(data);
        if (!problems.isEmpty()) {
            throw new CatalogValidationException(problems);
        }

        return new ArrayList<>(data.factoryMap.values());
    }

    /**
     * A bean is only listed under the factories that share one of its components, and a factory variant slot holds
     * a single class. Anything that does not fit would silently disappear from the catalog, so it is reported
     * instead, unless the bean is listed in {@code <excludedBeans>}.
     */
    private List<String> validateCompleteness(CollectedData data) {
        List<String> problems = new ArrayList<>(data.problems);
        Map<String, ExcludedBean> exclusions = collectExclusions(problems);

        List<BeanWithGav> orphans = new ArrayList<>();
        for (BeanWithGav beanWithGav : data.beansByClassName.values()) {
            String className = beanWithGav.bean.getClassName();
            String factoryName = data.factoryByAttachedBeanClass.get(className);
            ExcludedBean exclusion = exclusions.get(className);
            if (factoryName == null && exclusion == null) {
                orphans.add(beanWithGav);
            } else if (factoryName != null && exclusion != null) {
                problems.add(("Stale <excludedBean> %s: the bean is now listed under factory '%s'. "
                                + "Remove it from <excludedBeans>.")
                        .formatted(className, factoryName));
            } else if (exclusion != null) {
                log.info("Excluded from the catalog: " + describe(beanWithGav) + " - " + exclusion.getReason());
            }
        }

        exclusions.keySet().stream()
                .filter(className -> !data.beansByClassName.containsKey(className))
                .forEach(className -> problems.add(("<excludedBean> %s does not match any scanned @ForageBean: "
                                + "the class was renamed or removed, or its module is not a dependency of this project. "
                                + "Fix or remove the entry.")
                        .formatted(className)));

        if (!orphans.isEmpty()) {
            StringBuilder message = new StringBuilder(
                    "@ForageBean classes not attached to any @ForageFactory, so they would be missing from the catalog:");
            orphans.forEach(orphan -> message.append("\n  - ").append(describe(orphan)));
            message.append("\nA bean is listed under every factory that declares one of its components. Give the bean ")
                    .append("a component that a factory declares, add the missing @ForageFactory, or, if the bean is ")
                    .append("deliberately kept out of the catalog, add its class to <excludedBeans> in the ")
                    .append("forage-maven-catalog-plugin configuration with a <reason>.");
            problems.add(message.toString());
        }

        return problems;
    }

    private Map<String, ExcludedBean> collectExclusions(List<String> problems) {
        Map<String, ExcludedBean> exclusions = new LinkedHashMap<>();
        for (ExcludedBean exclusion : excludedBeans) {
            String className = exclusion.getClassName() == null
                    ? ""
                    : exclusion.getClassName().trim();
            if (className.isEmpty()) {
                problems.add("An <excludedBean> entry has no <className>.");
            } else if (exclusion.getReason() == null || exclusion.getReason().isBlank()) {
                problems.add(("<excludedBean> %s has no <reason>: explain why the bean is not in the catalog, "
                                + "for example the issue that tracks its factory.")
                        .formatted(className));
            } else if (exclusions.putIfAbsent(className, exclusion) != null) {
                problems.add("<excludedBean> %s is listed more than once.".formatted(className));
            }
        }
        return exclusions;
    }

    private static String describe(BeanWithGav beanWithGav) {
        ScannedBean bean = beanWithGav.bean;
        return "%s: %s (module %s, components %s)"
                .formatted(
                        bean.getName(),
                        bean.getClassName(),
                        beanWithGav.artifactId,
                        bean.getComponents() == null ? List.of() : bean.getComponents());
    }

    /**
     * Builds both config class mappings in a single pass over components.
     */
    private ConfigMappings collectConfigMappings(List<ForageComponent> components) {
        Map<String, String> classToConfigName = new HashMap<>();
        Map<String, String> classToArtifactId = new HashMap<>();

        for (ForageComponent component : components) {
            if (component.getConfigClasses() != null) {
                classToConfigName.putAll(component.getConfigClasses());
                for (String className : component.getConfigClasses().keySet()) {
                    classToArtifactId.put(className, component.getArtifactId());
                }
            }
        }

        return new ConfigMappings(classToConfigName, classToArtifactId);
    }

    /**
     * Collects factories, config entries, and beans from components.
     */
    private CollectedData collectDataFromComponents(
            List<ForageComponent> components, ConfigMappings configMappings, Properties projectProperties) {
        CollectedData data = new CollectedData();

        for (ForageComponent component : components) {
            String artifactId = component.getArtifactId();
            String gav = createGav(component.getGroupId(), artifactId, component.getVersion());

            collectConfigEntries(component, artifactId, data.configsByPrefix);
            collectFactories(component, data, gav, configMappings, projectProperties);
            collectBeans(component, data, gav, projectProperties);
        }

        return data;
    }

    private static String createGav(String groupId, String artifactId, String version) {
        return groupId + ":" + artifactId + ":" + version;
    }

    /**
     * Collects configuration entries from a component.
     */
    private void collectConfigEntries(
            ForageComponent component, String artifactId, Map<String, List<ConfigEntry>> configsByPrefix) {
        if (component.getConfigurationProperties() != null
                && !component.getConfigurationProperties().isEmpty()) {
            configsByPrefix.put(artifactId, new ArrayList<>(component.getConfigurationProperties()));
        }
    }

    /**
     * Collects factories from a component.
     */
    private void collectFactories(
            ForageComponent component,
            CollectedData data,
            String gav,
            ConfigMappings configMappings,
            Properties projectProperties) {

        if (component.getFactories() == null) {
            return;
        }

        for (ScannedFactory scannedFactory : component.getFactories()) {
            String platform = mapVariantToPlatformKey(scannedFactory.getVariant());
            String factoryType = scannedFactory.getFactoryType();

            ForageFactory catalogFactory = data.factoryMap.computeIfAbsent(
                    factoryType, k -> createCatalogFactory(scannedFactory, configMappings.classToConfigName));

            // Track config class for this factory type (used later for config entry association)
            String configClassName = scannedFactory.getConfigClassName();
            if (configClassName != null && !configClassName.equals(Constants.DEFAULT_CONFIG_FQN)) {
                data.factoryTypeToConfigClassName.put(factoryType, configClassName);
            }

            // Add this platform variant
            FactoryVariant variant = new FactoryVariant(scannedFactory.getClassName(), gav);
            if (scannedFactory.getRuntimeDependencies() != null
                    && !scannedFactory.getRuntimeDependencies().isEmpty()) {
                variant.setAdditionalDependencies(
                        resolveGavVersions(scannedFactory.getRuntimeDependencies(), projectProperties));
            }
            FactoryVariant existing = getVariantByPlatform(catalogFactory.getVariants(), platform);
            if (existing != null && !existing.getClassName().equals(variant.getClassName())) {
                data.problems.add(("@ForageFactory classes %s and %s both declare type '%s' with the %s variant, "
                                + "but a factory holds one class per variant: only one of them would be in the catalog.")
                        .formatted(existing.getClassName(), variant.getClassName(), factoryType, platform));
            }
            setVariantByPlatform(catalogFactory.getVariants(), platform, variant);
            mergeDefaultBeanName(catalogFactory, scannedFactory);

            // Copy conditional beans if present, resolving versions in runtimeDependencies
            if (scannedFactory.getConditionalBeans() != null
                    && !scannedFactory.getConditionalBeans().isEmpty()) {
                List<io.kaoto.forage.catalog.model.ConditionalBeanGroup> resolved =
                        scannedFactory.getConditionalBeans().stream()
                                .map(group -> {
                                    if (group.getRuntimeDependencies() != null) {
                                        group.setRuntimeDependencies(resolveVariantDependencyVersions(
                                                group.getRuntimeDependencies(), projectProperties));
                                    }
                                    return group;
                                })
                                .toList();
                catalogFactory.setConditionalBeans(resolved);
            }
        }
    }

    /**
     * The catalog factory is created from whichever variant is scanned first, so take the
     * default bean name from any variant that declares it.
     */
    private static void mergeDefaultBeanName(ForageFactory catalogFactory, ScannedFactory scannedFactory) {
        if (catalogFactory.getDefaultBeanName() == null && scannedFactory.getDefaultBeanName() != null) {
            catalogFactory.setDefaultBeanName(scannedFactory.getDefaultBeanName());
        }
    }

    /**
     * Creates a new ForageFactory for the catalog from a scanned factory.
     */
    private ForageFactory createCatalogFactory(ScannedFactory scannedFactory, Map<String, String> classToConfigName) {
        ForageFactory catalogFactory = new ForageFactory();
        catalogFactory.setName(scannedFactory.getName());
        catalogFactory.setFactoryType(scannedFactory.getFactoryType());
        catalogFactory.setDescription(scannedFactory.getDescription());
        catalogFactory.setComponents(scannedFactory.getComponents());
        catalogFactory.setAutowired(scannedFactory.isAutowired());
        catalogFactory.setVariants(new FactoryVariants());
        catalogFactory.setBeansByFeature(new ArrayList<>());
        catalogFactory.setPropertiesFile(resolvePropertiesFile(scannedFactory.getConfigClassName(), classToConfigName));
        return catalogFactory;
    }

    /**
     * Collects beans from a component.
     */
    private void collectBeans(ForageComponent component, CollectedData data, String gav, Properties projectProperties) {
        if (component.getBeans() == null) {
            return;
        }

        for (ScannedBean bean : component.getBeans()) {
            // Resolve versions in bean runtime dependencies
            if (bean.getRuntimeDependencies() != null) {
                bean.setRuntimeDependencies(
                        resolveVariantDependencyVersions(bean.getRuntimeDependencies(), projectProperties));
            }
            BeanWithGav beanWithGav =
                    new BeanWithGav(bean, gav, component.getArtifactId(), component.getConfigurationProperties());
            data.beansByClassName.putIfAbsent(bean.getClassName(), beanWithGav);
            if (bean.getComponents() != null) {
                for (String comp : bean.getComponents()) {
                    data.beansByComponent
                            .computeIfAbsent(comp, k -> new ArrayList<>())
                            .add(beanWithGav);
                }
            }
        }
    }

    /**
     * Associates beans with their corresponding factories.
     */
    private void associateBeansWithFactories(CollectedData data, Map<String, String> classToConfigName) {
        for (ForageFactory factory : data.factoryMap.values()) {
            if (factory.getComponents() == null) {
                continue;
            }

            // Bean name -> class name per feature: a bean matching several components is added once
            Map<String, Map<String, String>> addedBeansByFeature = new HashMap<>();

            for (String component : factory.getComponents()) {
                List<BeanWithGav> matchingBeans = data.beansByComponent.get(component);
                if (matchingBeans != null) {
                    addBeansToFactory(factory, matchingBeans, addedBeansByFeature, classToConfigName, data);
                }
            }
        }
    }

    /**
     * Adds beans to a factory, avoiding duplicates. Two different classes with the same bean name in the same
     * feature are reported: the catalog (and the runtime lookup by name) can only hold one of them.
     */
    private void addBeansToFactory(
            ForageFactory factory,
            List<BeanWithGav> matchingBeans,
            Map<String, Map<String, String>> addedBeansByFeature,
            Map<String, String> classToConfigName,
            CollectedData data) {

        for (BeanWithGav beanWithGav : matchingBeans) {
            String feature = determineFeature(beanWithGav.bean, factory.getFactoryType());
            String beanName = beanWithGav.bean.getName();
            String className = beanWithGav.bean.getClassName();

            // Skip if already added
            Map<String, String> addedBeans = addedBeansByFeature.computeIfAbsent(feature, k -> new HashMap<>());
            String existingClassName = addedBeans.putIfAbsent(beanName, className);
            if (existingClassName != null) {
                if (!existingClassName.equals(className)) {
                    data.problems.add(("@ForageBean classes %s and %s are both named '%s' in feature '%s' of "
                                    + "factory '%s': only one of them would be in the catalog. Rename one of them.")
                            .formatted(existingClassName, className, beanName, feature, factory.getName()));
                }
                continue;
            }
            data.factoryByAttachedBeanClass.putIfAbsent(className, factory.getName());

            ForageBean catalogBean = createCatalogBean(beanWithGav, classToConfigName);
            getOrCreateFeatureBeans(factory.getBeansByFeature(), feature)
                    .getBeans()
                    .add(catalogBean);
        }
    }

    /**
     * Finds or creates a FeatureBeans entry for the given feature.
     */
    private FeatureBeans getOrCreateFeatureBeans(List<FeatureBeans> beansByFeature, String feature) {
        return beansByFeature.stream()
                .filter(fb -> fb.getFeature().equals(feature))
                .findFirst()
                .orElseGet(() -> {
                    FeatureBeans newFeatureBeans = new FeatureBeans(feature, new ArrayList<>());
                    beansByFeature.add(newFeatureBeans);
                    return newFeatureBeans;
                });
    }

    /**
     * Associates config entries with factories.
     */
    private void associateConfigEntriesWithFactories(CollectedData data, Map<String, String> classToArtifactId) {
        for (ForageFactory factory : data.factoryMap.values()) {
            List<ConfigEntry> factoryConfigs = findConfigsForFactory(
                    factory, data.configsByPrefix, classToArtifactId, data.factoryTypeToConfigClassName);
            addBeanConfigEntries(factoryConfigs, factory);
            if (!factoryConfigs.isEmpty()) {
                factory.setConfigEntries(factoryConfigs);
            }
        }
    }

    /**
     * A provider bean can own configuration independently from its factory. Include those entries
     * on the factory as well so property scanning can resolve the factory and its runtime
     * dependencies. This is used by factories such as Security Policy, whose providers each have
     * a technology-specific configuration class.
     */
    private void addBeanConfigEntries(List<ConfigEntry> factoryConfigs, ForageFactory factory) {
        Set<String> names = factoryConfigs.stream().map(ConfigEntry::getName).collect(Collectors.toSet());
        List<FeatureBeans> features = factory.getBeansByFeature();
        if (features == null) {
            return;
        }

        for (FeatureBeans feature : features) {
            if (feature.getBeans() == null) {
                continue;
            }
            for (ForageBean bean : feature.getBeans()) {
                if (bean.getConfigEntries() == null) {
                    continue;
                }
                for (ConfigEntry entry : bean.getConfigEntries()) {
                    if (names.add(entry.getName())) {
                        factoryConfigs.add(entry);
                    }
                }
            }
        }
    }

    /**
     * Map variant enum value to platform key used in catalog.
     */
    private String mapVariantToPlatformKey(String variant) {
        if (variant == null || variant.isEmpty()) {
            return io.kaoto.forage.core.annotations.FactoryVariant.BASE.getKey();
        }

        try {
            return io.kaoto.forage.core.annotations.FactoryVariant.valueOf(variant)
                    .getKey();
        } catch (IllegalArgumentException e) {
            log.warn("Unknown variant: " + variant + ", using BASE as fallback");
            return io.kaoto.forage.core.annotations.FactoryVariant.BASE.getKey();
        }
    }

    /**
     * Sets the variant on the FactoryVariants object based on platform key.
     */
    private void setVariantByPlatform(FactoryVariants variants, String platform, FactoryVariant variant) {
        switch (platform) {
            case "base" -> variants.setBase(variant);
            case "springboot" -> variants.setSpringboot(variant);
            case "quarkus" -> variants.setQuarkus(variant);
            default -> {
                log.warn("Unknown platform: " + platform + ", setting as base");
                variants.setBase(variant);
            }
        }
    }

    private FactoryVariant getVariantByPlatform(FactoryVariants variants, String platform) {
        return switch (platform) {
            case "springboot" -> variants.getSpringboot();
            case "quarkus" -> variants.getQuarkus();
            default -> variants.getBase();
        };
    }

    /**
     * Resolves the properties file name from a config class name.
     * Returns null for absent or default config classes.
     */
    private String resolvePropertiesFile(String configClassName, Map<String, String> classToConfigName) {
        if (configClassName == null || configClassName.equals(Constants.DEFAULT_CONFIG_FQN)) {
            return null;
        }

        String configName = classToConfigName.get(configClassName);
        if (configName != null) {
            return configName + ".properties";
        }

        log.debug("Config class not found in mappings: " + configClassName);
        return null;
    }

    /**
     * Determine the feature category for a bean based on its info and factory type.
     */
    private String determineFeature(ScannedBean bean, String factoryType) {
        // Use the feature from annotation if available
        if (bean.getFeature() != null && !bean.getFeature().isEmpty()) {
            return bean.getFeature();
        }

        return FactoryType.fromDisplayName(factoryType)
                .map(FactoryType::toString)
                .orElse(factoryType);
    }

    /**
     * Create a ForageBean for the catalog output from the scanned bean with GAV and configs.
     */
    private ForageBean createCatalogBean(BeanWithGav beanWithGav, Map<String, String> classToConfigName) {
        ForageBean catalogBean = beanWithGav.bean.toCatalogBean(beanWithGav.gav);

        // Add config entries if available
        if (beanWithGav.configs != null && !beanWithGav.configs.isEmpty()) {
            catalogBean.setConfigEntries(new ArrayList<>(beanWithGav.configs));
        }

        // Set properties file based on bean's Config class
        catalogBean.setPropertiesFile(resolvePropertiesFile(beanWithGav.bean.getConfigClassName(), classToConfigName));

        return catalogBean;
    }

    /**
     * Finds config entries for a factory by merging entries from the FactoryType enum's
     * configArtifactId and from the factory's own configClass module.
     */
    private List<ConfigEntry> findConfigsForFactory(
            ForageFactory factory,
            Map<String, List<ConfigEntry>> configsByPrefix,
            Map<String, String> classToArtifactId,
            Map<String, String> factoryTypeToConfigClassName) {
        List<ConfigEntry> result = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();

        String factoryType = factory.getFactoryType();
        if (factoryType == null || factoryType.isEmpty()) {
            return result;
        }

        // 1. Configs from the FactoryType enum's configArtifactId
        String configPrefix = FactoryType.fromDisplayName(factoryType)
                .map(FactoryType::getConfigArtifactId)
                .orElse(null);

        if (configPrefix != null && configsByPrefix.containsKey(configPrefix)) {
            for (ConfigEntry entry : configsByPrefix.get(configPrefix)) {
                if (seenNames.add(entry.getName())) {
                    result.add(entry);
                }
            }
        }

        // 2. Configs from the factory's configClass module (may be in a different artifact)
        String configClassName = factoryTypeToConfigClassName.get(factoryType);
        if (configClassName != null) {
            String configArtifactId = classToArtifactId.get(configClassName);
            if (configArtifactId != null && configsByPrefix.containsKey(configArtifactId)) {
                for (ConfigEntry configEntry : configsByPrefix.get(configArtifactId)) {
                    if (seenNames.add(configEntry.getName())) {
                        result.add(configEntry);
                    }
                }
            }
        }

        return result;
    }

    /**
     * Generates a configuration catalog containing ALL configuration entries across all modules,
     * regardless of whether they are associated with a factory.
     */
    List<File> generateConfigurationCatalog(List<ForageComponent> components, File outputDirectory) throws IOException {
        List<ConfigurationModule> modules = new ArrayList<>();

        for (ForageComponent component : components) {
            if (component.getConfigurationProperties() == null
                    || component.getConfigurationProperties().isEmpty()) {
                continue;
            }

            ConfigurationModule module = new ConfigurationModule();
            module.setArtifactId(component.getArtifactId());
            module.setGroupId(component.getGroupId());
            module.setPropertiesFile(resolvePropertiesFileForComponent(component));
            module.setConfigEntries(new ArrayList<>(component.getConfigurationProperties()));
            modules.add(module);
        }

        log.info("Generated configuration catalog with " + modules.size() + " modules");

        ForageConfigurationCatalog configCatalog = new ForageConfigurationCatalog();
        configCatalog.setVersion("1.1");
        configCatalog.setGeneratedBy("forage-maven-catalog-plugin");
        configCatalog.setTimestamp(System.currentTimeMillis());
        configCatalog.setModules(modules);

        List<File> generatedFiles = new ArrayList<>();

        switch (format.toLowerCase()) {
            case "json" -> generatedFiles.add(generateJsonConfigurationCatalog(configCatalog, outputDirectory));
            case "yaml" -> generatedFiles.add(generateYamlConfigurationCatalog(configCatalog, outputDirectory));
            default -> {
                generatedFiles.add(generateJsonConfigurationCatalog(configCatalog, outputDirectory));
                generatedFiles.add(generateYamlConfigurationCatalog(configCatalog, outputDirectory));
            }
        }

        return generatedFiles;
    }

    /**
     * Resolves the properties file name for a component by looking at its config classes.
     */
    private String resolvePropertiesFileForComponent(ForageComponent component) {
        if (component.getConfigClasses() == null || component.getConfigClasses().isEmpty()) {
            return null;
        }

        // Use the first config class that resolves to a properties file
        for (Map.Entry<String, String> entry : component.getConfigClasses().entrySet()) {
            String configName = entry.getValue();
            if (configName != null && !configName.isEmpty()) {
                return configName + ".properties";
            }
        }

        return null;
    }

    private File generateJsonConfigurationCatalog(ForageConfigurationCatalog catalog, File outputDirectory)
            throws IOException {
        File outputFile = new File(outputDirectory, "forage-configuration-catalog.json");
        objectMapper.writeValue(outputFile, catalog);
        return outputFile;
    }

    private File generateYamlConfigurationCatalog(ForageConfigurationCatalog catalog, File outputDirectory)
            throws IOException {
        File outputFile = new File(outputDirectory, "forage-configuration-catalog.yaml");
        yamlObjectMapper.writeValue(outputFile, catalog);
        return outputFile;
    }

    private List<ForageComponent> discoverComponents(MavenProject project, File rootDir) {
        List<ForageComponent> components = new ArrayList<>();

        Set<Artifact> artifacts = project.getArtifacts();

        if (artifacts == null) {
            log.warn("No artifacts found in project");
            return components;
        }

        CodeScanner codeScanner = new CodeScanner(log);
        Path rootPath = rootDir.toPath();

        for (Artifact artifact : artifacts) {
            if (isForageComponent(artifact)) {
                log.debug("Processing Forage component: " + artifact.getArtifactId());
                ForageComponent component = createComponentFromArtifact(artifact, rootPath, codeScanner);
                components.add(component);
            }
        }

        return components;
    }

    private boolean isForageComponent(Artifact artifact) {
        String groupId = artifact.getGroupId();
        return groupId.equals(Constants.FORAGE_GROUP_ID) || groupId.startsWith(Constants.FORAGE_GROUP_ID + ".");
    }

    private ForageComponent createComponentFromArtifact(Artifact artifact, Path rootDir, CodeScanner codeScanner) {
        ForageComponent component = new ForageComponent();
        component.setArtifactId(artifact.getArtifactId());
        component.setGroupId(artifact.getGroupId());
        component.setVersion(artifact.getVersion());

        ScanResult scanResult = codeScanner.scanAllInOnePass(artifact, rootDir);

        component.setBeans(scanResult.getBeans());
        component.setFactories(scanResult.getFactories());
        component.setConfigurationProperties(scanResult.getConfigProperties());
        component.setConfigClasses(scanResult.getConfigClasses());
        component.setModuleDescriptors(scanResult.getModuleDescriptors());

        return component;
    }

    private File generateJsonCatalog(ForageCatalog catalog, File outputDirectory) throws IOException {
        File outputFile = new File(outputDirectory, "forage-catalog.json");
        objectMapper.writeValue(outputFile, catalog);
        return outputFile;
    }

    private File generateYamlCatalog(ForageCatalog catalog, File outputDirectory) throws IOException {
        File outputFile = new File(outputDirectory, "forage-catalog.yaml");
        yamlObjectMapper.writeValue(outputFile, catalog);
        return outputFile;
    }

    private Map<String, String> collectRuntimeVersions(Properties projectProperties) {
        Map<String, String> versions = new LinkedHashMap<>();
        addVersionIfPresent(versions, projectProperties, "org.apache.camel", "camel.version");
        addVersionIfPresent(versions, projectProperties, "org.apache.camel.springboot", "camel-spring-boot.version");
        addVersionIfPresent(
                versions, projectProperties, "org.apache.camel.extensions.quarkus", "camel-quarkus.version");
        return versions;
    }

    private void addVersionIfPresent(
            Map<String, String> versions, Properties properties, String key, String propertyName) {
        String value = properties.getProperty(propertyName);
        if (value != null && !value.isEmpty()) {
            versions.put(key, value);
        }
    }

    // Setters for configuration
    public void setFormat(String format) {
        this.format = format;
    }

    /**
     * Beans that are allowed to be attached to no factory, see {@link ExcludedBean}.
     */
    public void setExcludedBeans(List<ExcludedBean> excludedBeans) {
        this.excludedBeans = excludedBeans == null ? List.of() : List.copyOf(excludedBeans);
    }

    /**
     * Holds both config class mappings built from a single pass over components.
     */
    private static class ConfigMappings {
        /** Maps config class FQN to Config.name() return value. */
        final Map<String, String> classToConfigName;

        /** Maps config class FQN to the artifact ID of the containing module. */
        final Map<String, String> classToArtifactId;

        ConfigMappings(Map<String, String> classToConfigName, Map<String, String> classToArtifactId) {
            this.classToConfigName = classToConfigName;
            this.classToArtifactId = classToArtifactId;
        }
    }

    /**
     * Holds collected data from component scanning.
     */
    private static class CollectedData {
        final Map<String, ForageFactory> factoryMap = new LinkedHashMap<>();
        final Map<String, List<ConfigEntry>> configsByPrefix = new HashMap<>();
        final Map<String, List<BeanWithGav>> beansByComponent = new HashMap<>();

        /** Maps factory type to the config class name from the factory's @ForageFactory annotation. */
        final Map<String, String> factoryTypeToConfigClassName = new HashMap<>();

        /** Every scanned bean, by class name, whether or not a factory picks it up. */
        final Map<String, BeanWithGav> beansByClassName = new LinkedHashMap<>();

        /** Maps the class name of each bean listed in the catalog to the first factory that lists it. */
        final Map<String, String> factoryByAttachedBeanClass = new HashMap<>();

        /** Entries that could not be placed in the catalog. */
        final List<String> problems = new ArrayList<>();
    }

    /**
     * Helper class to track bean with its GAV, module and configs.
     */
    private static class BeanWithGav {
        final ScannedBean bean;
        final String gav;
        final String artifactId;
        final List<ConfigEntry> configs;

        BeanWithGav(ScannedBean bean, String gav, String artifactId, List<ConfigEntry> configs) {
            this.bean = bean;
            this.gav = gav;
            this.artifactId = artifactId;
            this.configs = configs;
        }
    }
}
