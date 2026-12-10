package io.kaoto.forage.plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import io.kaoto.forage.catalog.model.ConfigEntry;
import io.kaoto.forage.catalog.model.ForageBean;
import io.kaoto.forage.catalog.model.QuarkusSelector;
import io.kaoto.forage.catalog.reader.ForageCatalogReader;
import io.kaoto.forage.core.util.config.ConfigHelper;
import io.kaoto.forage.core.util.config.PropertyFileLocator;
import io.kaoto.forage.core.util.config.PropertyFileSource;

/**
 * Adds, on {@code camel export --runtime=quarkus}, native {@code quarkus.*} keys for the Forage modules the catalog maps
 * (today the JDBC datasources and the default Artemis JMS connection factory) to the exported
 * {@code application.properties}, so the exported app needs no Forage runtime for them. The {@code forage.*} keys
 * stay; each Quarkus key reads its Forage key as {@code ${FORAGE_<KEY>:${forage.<key>:<value>}}}, so {@code FORAGE_*}
 * and then {@code -Dforage.*} still win, as in Forage. The module files are not read at runtime. A module with anything
 * the catalog does not map stays {@code forage.*} as before; a configured module the catalog lists in
 * {@code quarkusUnsupported} gets a note with the reason.
 */
final class QuarkusExport {

    private static final String APPLICATION = "application.properties";

    /**
     * A Quarkus key ({@code {name}}: the quoted configuration name; ending with {@code .}: a map), and a unit; or none,
     * {@code ignored}: the Forage key has no effect on Quarkus; {@code selector}: the key selects the bean.
     */
    private record To(String key, String unit, boolean ignored, QuarkusSelector selector) {}

    private static final To IGNORED = new To(null, "", true, null);

    /**
     * Per module: the Forage keys (after {@code forage.[<name>.]<module>.}; ending with {@code .}: a map) with a
     * Quarkus equivalent, from the catalog ({@code quarkusProperty} / {@code quarkusUnit}, {@code quarkusIgnored},
     * {@code quarkusHandled}, {@code quarkusSelector}, written from the module descriptor).
     */
    static Map<String, Map<String, To>> table(ForageCatalogReader catalog) {
        Map<String, Map<String, To>> table = new TreeMap<>();
        for (var factory : catalog.getAllFactories()) {
            String module = factory.factoryTypeKey();
            Map<String, To> keys = new TreeMap<>();
            for (ConfigEntry entry : factory.configEntries()) {
                String to = entry.getQuarkusProperty();
                String key = entry.getName().substring(("forage." + module + ".").length());
                QuarkusSelector selector = entry.getQuarkusSelector();
                if (to != null) {
                    keys.put(
                            to.endsWith(".") ? key + "." : key,
                            new To(to, entry.getQuarkusUnit() == null ? "" : entry.getQuarkusUnit(), false, selector));
                } else if (entry.isQuarkusIgnored()) {
                    keys.put(key, IGNORED);
                } else if (selector != null || entry.isQuarkusHandled()) {
                    keys.put(key, new To(null, "", false, selector));
                }
            }
            if (keys.values().stream().anyMatch(to -> to.key() != null)) {
                table.put(module, keys);
            }
        }
        return table;
    }

    /**
     * The added Quarkus properties, the translated modules (their Forage artifacts are not needed), their files (not
     * read at runtime), the Forage keys the Quarkus properties read, and the selector and handled keys with the value
     * the export applied (a different runtime value is not applied).
     */
    record Result(
            Map<String, String> properties,
            Set<String> modules,
            Set<String> files,
            Set<String> keys,
            Map<String, String> fixed,
            List<String> notes) {}

    /** The class the export adds to warn at startup about module files and Forage keys the app does not read. */
    static final String WARNING_CLASS = "ForageConfigFileWarning";

    private QuarkusExport() {}

    /** Translates the exported resources and appends the Quarkus properties to their application.properties. */
    static Result export(Path resources) throws IOException {
        return export(resources, null);
    }

    /** As {@link #export(Path)}, translating only the {@code allowed} modules ({@code null}: all). */
    static Result export(Path resources, Set<String> allowed) throws IOException {
        Path application = resources.resolve("application.properties");
        // read as Quarkus reads it: UTF-8, a malformed byte replaced. Camel 4.24 writes it as ISO-8859-1, keeping the
        // bytes of the project file, and writes as one byte a character up to 0xff that the project file escaped
        Properties existing = read(application, StandardCharsets.UTF_8);
        // the Forage Quarkus runtime reads it as ISO-8859-1: a key it reads otherwise keeps its module on Forage
        Properties forage = read(application, StandardCharsets.ISO_8859_1);
        Set<String> misread = new TreeSet<>();
        forage.stringPropertyNames().stream()
                .filter(key -> !forage.getProperty(key).equals(existing.getProperty(key)))
                .forEach(misread::add);
        existing.stringPropertyNames().stream()
                .filter(key -> !existing.getProperty(key).equals(forage.getProperty(key)))
                .forEach(misread::add);
        Result result = translate(resources, existing, allowed, misread);
        Properties added = new Properties();
        result.properties().forEach((key, value) -> {
            if (!existing.containsKey(key)) {
                // a user quarkus.* key wins, as before; written also as quoted here, else Quarkus misses the datasource
                String user = existing.stringPropertyNames().stream()
                        .filter(k -> unquoted(k).equals(unquoted(key)))
                        .findFirst()
                        .orElse(null);
                added.setProperty(key, user == null ? value : existing.getProperty(user));
            }
        });
        if (!added.isEmpty()) {
            // escaped as ASCII; drop the date comment
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            added.store(out, null);
            String lines = out.toString(StandardCharsets.ISO_8859_1);
            Files.writeString(
                    application,
                    "\n# Forage configuration as Quarkus configuration\n" + lines.substring(lines.indexOf('\n') + 1),
                    StandardCharsets.US_ASCII,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
        return result;
    }

    static Result translate(Path resources, Properties application) throws IOException {
        return translate(resources, application, null, Set.of());
    }

    /** Reads {@code application.properties} of {@code dir} and returns the modules it translates. */
    static Set<String> modules(Path dir) throws IOException {
        return translate(dir, read(dir.resolve("application.properties"), StandardCharsets.ISO_8859_1))
                .modules();
    }

    private static Result translate(Path resources, Properties application, Set<String> allowed, Set<String> misread)
            throws IOException {
        ForageCatalogReader catalog = ForageCatalogReader.getInstance();
        Result result = new Result(
                new TreeMap<>(), new TreeSet<>(), new TreeSet<>(), new TreeSet<>(), new TreeMap<>(), new ArrayList<>());
        Map<String, Map<String, To>> table = table(catalog);
        for (String module : table.keySet()) {
            // the factory file and the files of its beans (e.g. forage-jms-artemis.properties)
            List<String> files = new ArrayList<>(
                    List.of(catalog.getPropertiesFileName(module).orElseThrow()));
            catalog.getAllBeansForFactory(module).stream()
                    .map(ForageBean::getPropertiesFile)
                    .filter(file -> file != null && !file.isEmpty() && !files.contains(file))
                    .forEach(files::add);
            // per configuration name ("" for the default one): the Forage keys, and the file of each key; a key set
            // differently in two files keeps the module forage.*
            Map<String, Map<String, String>> configs = new TreeMap<>();
            Map<String, String> origins = new TreeMap<>();
            String reason = null;
            for (String file : files) {
                if (reason == null) {
                    reason = collect(
                            module,
                            file,
                            read(resources.resolve(file), StandardCharsets.ISO_8859_1),
                            configs,
                            origins,
                            Set.of());
                }
            }
            if (reason == null) {
                reason = collect(module, APPLICATION, application, configs, origins, misread);
            }
            if (configs.isEmpty()) {
                continue;
            }
            if (reason == null && configs.containsKey("") && configs.size() > 1) {
                reason = "default and named configurations together";
            }
            Map<String, String> translated = new TreeMap<>();
            Set<String> keys = new TreeSet<>();
            Map<String, String> fixed = new TreeMap<>();
            List<String> ignored = new ArrayList<>();
            for (var config : configs.entrySet()) {
                if (reason == null) {
                    reason = translate(
                            catalog,
                            module,
                            table.get(module),
                            config.getKey(),
                            config.getValue(),
                            translated,
                            keys,
                            fixed,
                            ignored);
                }
            }
            if (reason == null) {
                reason = otherFiles(resources, module, files);
            }
            if (reason == null && allowed != null && !allowed.contains(module)) {
                // the run data of the export holds its Forage artifacts
                reason = "the run of the export kept it";
            }
            if (reason != null) {
                result.notes().add("Forage " + module + " stays as forage.* configuration: " + reason + ".");
                continue;
            }
            result.properties().putAll(translated);
            result.keys().addAll(keys);
            result.fixed().putAll(fixed);
            result.modules().add(module);
            result.files().addAll(files);
            result.notes()
                    .add("Forage " + module + " exported as quarkus.* configuration: " + String.join(", ", files)
                            + " not read at runtime, a copy mounted later is ignored; override with FORAGE_*,"
                            + " -Dforage.* or forage.* keys in config/application.properties, or keep forage.* with"
                            + " FORAGE_QUARKUS_TRANSLATION_SKIP=true.");
            if (!ignored.isEmpty()) {
                result.notes()
                        .add("Forage " + module + ": " + String.join(", ", ignored)
                                + " not translated, no effect on Quarkus.");
            }
        }
        for (var unsupported : catalog.getQuarkusUnsupported().entrySet()) {
            if (configured(resources, application, unsupported.getKey())) {
                result.notes()
                        .add("Forage " + unsupported.getKey() + " stays as forage.* configuration: "
                                + unsupported.getValue() + ".");
            }
        }
        return result;
    }

    /**
     * Adds the module's keys of {@code file} to {@code configs} and their file to {@code origins}, or returns why the
     * module stays forage.*.
     */
    private static String collect(
            String module,
            String file,
            Properties source,
            Map<String, Map<String, String>> configs,
            Map<String, String> origins,
            Set<String> misread) {
        Pattern named = Pattern.compile(ConfigHelper.getNamedPropertyRegexp(module));
        Pattern unnamed = Pattern.compile(ConfigHelper.getDefaultPropertyRegexp(module));
        for (String key : source.stringPropertyNames()) {
            String plain = key.startsWith("%") ? key.substring(key.indexOf('.') + 1) : key;
            Matcher m = named.matcher(plain);
            String name = m.matches() ? m.group(1) : unnamed.matcher(plain).matches() ? "" : null;
            if (name == null) {
                continue;
            }
            if (!plain.equals(key)) {
                return "profile-specific values";
            }
            if (misread.contains(key)) {
                return key + " is read otherwise by Quarkus (UTF-8) and Forage (ISO-8859-1) in " + file;
            }
            String earlier = configs.computeIfAbsent(name, n -> new TreeMap<>()).put(key, source.getProperty(key));
            if (earlier != null && !earlier.equals(source.getProperty(key))) {
                return key + " differs between " + origins.get(key) + " and " + file;
            }
            origins.put(key, file);
        }
        return null;
    }

    /** Whether application.properties or another properties file of the resources sets a key of the module. */
    private static boolean configured(Path resources, Properties application, String module) throws IOException {
        List<Properties> sources = new ArrayList<>(List.of(application));
        if (Files.isDirectory(resources)) {
            try (Stream<Path> files = Files.list(resources)) {
                for (Path file : files.filter(f -> f.getFileName().toString().endsWith(".properties"))
                        .toList()) {
                    sources.add(read(file, StandardCharsets.ISO_8859_1));
                }
            }
        }
        Pattern named = Pattern.compile(ConfigHelper.getNamedPropertyRegexp(module));
        Pattern unnamed = Pattern.compile(ConfigHelper.getDefaultPropertyRegexp(module));
        return sources.stream()
                .flatMap(source -> source.stringPropertyNames().stream())
                .map(key -> key.startsWith("%") ? key.substring(key.indexOf('.') + 1) : key)
                .anyMatch(key ->
                        named.matcher(key).matches() || unnamed.matcher(key).matches());
    }

    /**
     * Adds the Quarkus properties of one configuration, the Forage keys they read to {@code keys}, its selector and
     * handled keys with the exported value to {@code fixed} and its keys without effect on Quarkus to {@code ignored},
     * or returns why the module stays forage.*.
     */
    private static String translate(
            ForageCatalogReader catalog,
            String module,
            Map<String, To> table,
            String name,
            Map<String, String> values,
            Map<String, String> translated,
            Set<String> keys,
            Map<String, String> fixed,
            List<String> ignored) {
        String prefix = "forage." + (name.isEmpty() ? "" : name + ".") + module + ".";
        for (var entry : values.entrySet()) {
            String suffix = entry.getKey().substring(prefix.length());
            if (!table.containsKey(suffix) && !(table.containsKey("properties.") && suffix.startsWith("properties."))) {
                return entry.getKey() + " has no Quarkus equivalent";
            }
            if (table.containsKey(suffix) && table.get(suffix).ignored()) {
                ignored.add(entry.getKey());
            }
            // Quarkus cannot escape { or } inside ${...:<value>}, reads ${...::<value>} as a secret handler; Forage
            // expands ${...} and {{...}} itself
            if ((entry.getKey() + entry.getValue()).matches("(?s).*[{}].*")
                    || entry.getKey().contains(":")
                    // Quarkus 4 takes a backslash in the key of an expression as an escape
                    || entry.getKey().contains("\\")
                    || entry.getValue().startsWith(":")) {
                return entry.getKey() + " cannot be written as a Quarkus expression";
            }
        }
        var metadata = catalog.getFactoryMetadata(module).orElseThrow();
        Map<String, String> defaults = new TreeMap<>();
        for (ConfigEntry entry : metadata.configEntries()) {
            String key = prefix + entry.getName().substring(("forage." + module + ".").length());
            if (entry.getDefaultValue() != null) {
                defaults.put(key, entry.getDefaultValue());
            } else if ((entry.isRequired() && !values.containsKey(key))
                    // blank as unset: Forage writes no Quarkus key for it
                    || (entry.isQuarkusRequired()
                            && values.getOrDefault(key, "").isBlank())) {
                return key + " is not set";
            }
        }
        for (var entry : table.entrySet()) {
            QuarkusSelector selector = entry.getValue().selector();
            if (selector == null) {
                continue;
            }
            if (selector.isDefaultOnly() && !name.isEmpty()) {
                return "named configurations have no Quarkus equivalent";
            }
            String kind = values.get(prefix + entry.getKey());
            if (catalog.getBeanRuntimeDependencies(kind, "quarkus").isEmpty()
                    || (selector.getKinds() != null && !selector.getKinds().containsKey(kind))) {
                return "the kind of " + prefix + "* has no Quarkus equivalent in the Forage catalog";
            }
            if (selector.getKinds() != null) {
                translated.putAll(selector.getKinds().get(kind));
            }
        }
        String quarkusName = "\"" + (name.isEmpty() ? metadata.defaultBeanName() : name) + "\"";
        for (var entry : table.entrySet()) {
            To to = entry.getValue();
            if (to.key() == null) {
                if (!to.ignored()) {
                    // a selector or handled key: read by the export, a different runtime value is not applied
                    String forageKey = prefix + entry.getKey();
                    keys.add(forageKey);
                    fixed.put(forageKey, values.getOrDefault(forageKey, defaults.getOrDefault(forageKey, "")));
                }
                continue;
            }
            String key = to.key().replace("{name}", quarkusName);
            String forageKey = prefix + entry.getKey();
            if (key.endsWith(".")) {
                values.forEach((k, v) -> {
                    if (k.startsWith(forageKey)) {
                        translated.put(key + "\"" + k.substring(forageKey.length()) + "\"", expression(k, v));
                        keys.add(k);
                    }
                });
            } else {
                String value = values.getOrDefault(forageKey, defaults.getOrDefault(forageKey, ""));
                translated.put(key, expression(forageKey, value) + to.unit());
                keys.add(forageKey);
            }
        }
        return null;
    }

    /** Why other files keep the module forage.*, or {@code null}. */
    private static String otherFiles(Path resources, String module, List<String> moduleFiles) throws IOException {
        try (Stream<Path> files = Files.list(resources)) {
            for (Path profileFile : files.filter(f -> f.getFileName().toString().startsWith("application-"))
                    .toList()) {
                Map<String, Map<String, String>> configs = new TreeMap<>();
                collect(module, "", read(profileFile, StandardCharsets.ISO_8859_1), configs, new TreeMap<>(), Set.of());
                if (!configs.isEmpty()) {
                    return "profile-specific values in " + profileFile.getFileName();
                }
            }
        }
        // read by Forage at runtime from outside the project
        for (String file : moduleFiles) {
            String configDir = System.getenv("FORAGE_CONFIG_DIR");
            if (configDir != null && Files.isRegularFile(Path.of(configDir, file))) {
                return file + " is read from FORAGE_CONFIG_DIR";
            }
            for (PropertyFileSource source : PropertyFileLocator.getBuiltInSources()) {
                if (source.name().equals("HomeDirectoryPropertyFileSource")) {
                    try (InputStream in = source.locate(file)) {
                        if (in != null) {
                            return file + " is read from the Forage home directory";
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * {@code FORAGE_<KEY>}, then {@code forage.<key>}, then the exported value: the order Forage reads them. The value
     * the Forage Quarkus runtime translates has no expression (a value with { or } stays on Forage), so Quarkus 4 reads
     * it as is; in an expression it takes a backslash as an escape, so the exported value escapes \ and $.
     */
    private static String expression(String forageKey, String value) {
        String literal = value.replace("\\", "\\\\").replace("$", "\\$");
        return "${" + forageKey.replace('.', '_').toUpperCase(Locale.ROOT) + ":${" + forageKey + ":" + literal + "}}";
    }

    /**
     * Writes into {@code javaRoot} a bean that logs at startup one warning when one of the {@code files} of the result is
     * in a directory Forage reads it from, and one when a {@code FORAGE_*} variable or {@code -Dforage.*} property of a
     * translated module is not one of its {@code keys}: the exported app does not read them; and one when a selector or
     * handled key is set at runtime to another value than the exported one (named, never its value).
     */
    static Path writeWarning(Path javaRoot, String packageName, Result result) throws IOException {
        Path dir = javaRoot.resolve(packageName.replace('.', '/'));
        Files.createDirectories(dir);
        return Files.writeString(dir.resolve(WARNING_CLASS + ".java"), warningSource(packageName, result));
    }

    static String warningSource(String packageName, Result result) {
        return """
                package %s;

                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Locale;
                import java.util.Map;
                import java.util.Set;
                import java.util.TreeSet;
                import java.util.regex.Pattern;

                import io.quarkus.runtime.StartupEvent;
                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.enterprise.event.Observes;
                import org.jboss.logging.Logger;

                /**
                 * Added by the Forage export: the Forage files below and Forage keys other than KEYS of the MODULES are not read,
                 * the exported values are in application.properties.
                 */
                @ApplicationScoped
                public class %s {

                    private static final List<String> FILES = List.of(%s);

                    private static final List<String> MODULES = List.of(%s);

                    private static final Set<String> KEYS = Set.of(%s);

                    /** Selector and handled keys with the exported value: a different runtime value is not applied. */
                    private static final Map<String, String> FIXED = Map.ofEntries(%s);

                    void onStart(@Observes StartupEvent event) {
                        List<Path> dirs = new ArrayList<>(List.of(Path.of("")));
                        String configDir = System.getProperty("forage.config.dir", System.getenv("FORAGE_CONFIG_DIR"));
                        if (configDir != null) {
                            dirs.add(Path.of(configDir));
                        }
                        String homeDir = System.getProperty("forage.home.dir", System.getenv("FORAGE_HOME_DIR"));
                        dirs.add(homeDir != null ? Path.of(homeDir) : Path.of(System.getProperty("user.home"), ".forage"));
                        List<String> found = new ArrayList<>();
                        for (Path dir : dirs) {
                            for (String file : FILES) {
                                if (Files.isRegularFile(dir.resolve(file))) {
                                    found.add(dir.resolve(file).toAbsolutePath().normalize().toString());
                                }
                            }
                        }
                        if (!found.isEmpty()) {
                            Logger.getLogger(%s.class).warnf(
                                    "Forage file(s) %%s not read: the export wrote their values as quarkus.* configuration."
                                            + " Set the keys as FORAGE_*, -Dforage.* or in config/application.properties instead,"
                                            + " or export with FORAGE_QUARKUS_TRANSLATION_SKIP=true to keep reading Forage files",
                                    String.join(", ", found));
                        }
                        Set<String> unread = new TreeSet<>();
                        Set<String> envKeys = new TreeSet<>();
                        KEYS.forEach(key -> envKeys.add(envName(key)));
                        for (String module : MODULES) {
                            Pattern property = Pattern.compile("forage\\\\.([^.]+\\\\.)*" + Pattern.quote(module) + "\\\\..+");
                            Pattern env = Pattern.compile("FORAGE_(.+_)?" + Pattern.quote(envName(module)) + "_.+");
                            System.getProperties().stringPropertyNames().stream()
                                    .filter(key -> property.matcher(key).matches() && !KEYS.contains(key))
                                    .forEach(unread::add);
                            System.getenv().keySet().stream()
                                    .filter(key -> env.matcher(key).matches() && !envKeys.contains(envName(key)))
                                    .forEach(unread::add);
                        }
                        if (!unread.isEmpty()) {
                            Logger.getLogger(%s.class).warnf(
                                    "Forage key(s) %%s not read: not in the configuration the export wrote as quarkus.* keys."
                                            + " Set them before the export, or export with FORAGE_QUARKUS_TRANSLATION_SKIP=true",
                                    String.join(", ", unread));
                        }
                        Set<String> changed = new TreeSet<>();
                        FIXED.forEach((key, exported) -> {
                            String value = System.getProperty(key);
                            for (var env : System.getenv().entrySet()) {
                                if (envName(env.getKey()).equals(envName(key))) {
                                    value = env.getValue();
                                }
                            }
                            if (value != null && !value.equals(exported)) {
                                changed.add(key);
                            }
                        });
                        if (!changed.isEmpty()) {
                            Logger.getLogger(%s.class).warnf(
                                    "Forage key(s) %%s not applied: the export fixed their value."
                                            + " Set them before the export, or export with FORAGE_QUARKUS_TRANSLATION_SKIP=true",
                                    String.join(", ", changed));
                        }
                    }

                    /** The environment name Quarkus reads for a key: other than letters and digits as {@code _}, upper case. */
                    private static String envName(String key) {
                        return key.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
                    }
                }
                """
                .formatted(
                        packageName,
                        WARNING_CLASS,
                        quoted(result.files()),
                        quoted(result.modules()),
                        quoted(result.keys()),
                        String.join(
                                ", ",
                                result.fixed().entrySet().stream()
                                        .map(e -> "Map.entry(" + quoted(Set.of(e.getKey())) + ", "
                                                + quoted(Set.of(e.getValue())) + ")")
                                        .toList()),
                        WARNING_CLASS,
                        WARNING_CLASS,
                        WARNING_CLASS);
    }

    /** The values as Java string literals, comma-separated. */
    private static String quoted(Set<String> values) {
        return String.join(
                ", ",
                values.stream()
                        .map(v -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                        .toList());
    }

    private static String unquoted(String key) {
        return key.replace("\"", "");
    }

    private static Properties read(Path file, Charset charset) throws IOException {
        Properties properties = new Properties();
        if (Files.isRegularFile(file)) {
            // InputStreamReader replaces a malformed byte, as Quarkus reads the file
            try (Reader reader = new InputStreamReader(Files.newInputStream(file), charset)) {
                properties.load(reader);
            }
        }
        return properties;
    }
}
