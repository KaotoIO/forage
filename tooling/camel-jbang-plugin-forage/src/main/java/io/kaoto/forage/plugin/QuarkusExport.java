package io.kaoto.forage.plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.camel.util.StringHelper;
import io.kaoto.forage.catalog.model.ConfigEntry;
import io.kaoto.forage.catalog.model.ForageBean;
import io.kaoto.forage.catalog.model.QuarkusBean;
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
 * {@code quarkusUnsupported} gets a note with the reason. A module whose bean no Quarkus extension creates may instead
 * declare in the catalog ({@code quarkusBeans}) how plain Camel {@code camel.beans.*} keys create it; the export then
 * writes those keys and the native build keys for their classes.
 */
final class QuarkusExport {

    private static final String APPLICATION = "application.properties";

    /**
     * A Quarkus key ({@code {name}}: the quoted configuration name; ending with {@code .}: a map), and a unit; or none,
     * {@code ignored}: the Forage key has no effect on Quarkus; {@code selector}: the key selects the bean.
     */
    private record To(String key, String unit, boolean ignored, QuarkusSelector selector) {}

    private static final To IGNORED = new To(null, "", true, null);
    /** A key of a {@code quarkusBeans} module: {@code bean(...)} writes it and adds it to the keys read. */
    private static final To BEAN_KEY = new To(null, "", false, null);

    /** Comma-separated lists: the values of all modules and of the exported application.properties are joined. */
    private static final String REFLECTION = "quarkus.camel.native.reflection.include-patterns";

    private static final String RESOURCES = "quarkus.native.resources.includes";

    private static final String BUILD_ARGS = "quarkus.native.additional-build-args";

    private static final Set<String> LISTS = Set.of(REFLECTION, RESOURCES, BUILD_ARGS);

    /** A name {@code camel.beans.<name>} binds as it is. */
    private static final Pattern BEAN_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

    private static final Pattern CLASS = Pattern.compile("#class:([A-Za-z0-9_$.]+)");

    /**
     * Before a factory argument: Camel passes the rest as a String. Without it, Camel reads {@code '123'},
     * {@code 'true'} or {@code 'null'} as a number, boolean or null and finds no {@code (String, ...)} method.
     */
    static final String STRING_ARGUMENT = "#valueAs(java.lang.String):";

    /** A factory argument Camel unquotes ({@code StringHelper.removeLeadingAndEndingQuotes}). */
    private static final Pattern QUOTED_ARGUMENT = Pattern.compile("\\s*\".*\"\\s*");

    /**
     * A bean property value Camel may resolve: also a plain {@code #name}, which Camel replaces by the bean of that name
     * when one exists ({@code PropertyBindingSupport}, reflection).
     */
    private static final String PROPERTY_REFERENCE = "\\s*#.*";

    /**
     * A resource path Camel reads from the classpath: {@code classpath:} (leading {@code /} dropped, as Camel does), or no
     * scheme and not absolute.
     */
    private static final Pattern CLASSPATH_PATH = Pattern.compile("(classpath:/*)?[^/:][^:]*");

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
            QuarkusBean bean = catalog.getQuarkusBeans().get(module);
            if (bean != null) {
                // set by the camel.beans.* keys of the bean
                bean.getProperties().keySet().forEach(key -> keys.put(key, BEAN_KEY));
                bean.getCreate().forEach(create -> QuarkusBean.keys(create).forEach(key -> keys.put(key, BEAN_KEY)));
            }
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
            if (bean != null || keys.values().stream().anyMatch(to -> to.key() != null)) {
                table.put(module, keys);
            }
        }
        return table;
    }

    /**
     * The added Quarkus properties, the translated modules (their Forage artifacts are not needed), their files (not
     * read at runtime), the Forage keys the Quarkus properties read, the selector and handled keys with the value the
     * export applied (a different runtime value is not applied), and per Forage key the pattern of the runtime values
     * the {@code camel.beans.*} keys cannot use, in any image ({@code unusable}) or in a native one
     * ({@code nativeUnusable}).
     */
    record Result(
            Map<String, String> properties,
            Set<String> modules,
            Set<String> files,
            Set<String> keys,
            Map<String, String> fixed,
            Map<String, String> unusable,
            Map<String, String> nativeUnusable,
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
        Properties existing = read(application, StandardCharsets.UTF_8);
        Result result = translate(resources, existing, allowed);
        Properties added = new Properties();
        Map<String, String> lists = new TreeMap<>();
        result.properties().forEach((key, value) -> {
            if (LISTS.contains(key)) {
                lists.put(key, value);
                // an indexed <key>[i] wins over <key>
                if (!existing.containsKey(key)
                        && existing.stringPropertyNames().stream().noneMatch(k -> k.startsWith(key + "["))) {
                    added.setProperty(key, value);
                }
            } else if (!existing.containsKey(key)) {
                // a user quarkus.* key wins, as before; written also as quoted here, else Quarkus misses the datasource
                String user = existing.stringPropertyNames().stream()
                        .filter(k -> unquoted(k).equals(unquoted(key)))
                        .findFirst()
                        .orElse(null);
                added.setProperty(key, user == null ? value : existing.getProperty(user));
            }
        });
        joinLists(application, existing, lists, added);
        append(application, added);
        // a profile file setting a list replaces the list of application.properties
        try (Stream<Path> files = Files.list(resources)) {
            for (Path file : files.filter(f -> f.getFileName().toString().matches("application-.+\\.properties"))
                    .toList()) {
                Properties indexed = new Properties();
                joinLists(file, read(file, StandardCharsets.ISO_8859_1), lists, indexed);
                append(file, indexed);
            }
        }
        return result;
    }

    /**
     * Joins the generated {@code lists} into the entries of the same key the file sets, also of a profile
     * ({@code %prod.<key>} wins over {@code <key>}), on their own line: a second line of a key makes Quarkus log a
     * duplicate value. An indexed {@code <key>[i]} wins over {@code <key>}: the generated items missing there go to
     * {@code indexed} as the next indexes.
     */
    private static void joinLists(Path file, Properties existing, Map<String, String> lists, Properties indexed)
            throws IOException {
        Map<String, String> joined = new TreeMap<>();
        lists.forEach((key, value) -> {
            Pattern index = Pattern.compile("(%[^.]+\\.)?" + Pattern.quote(key) + "\\[(\\d+)]");
            Map<String, Integer> last = new TreeMap<>(); // per profile prefix: the highest index
            Map<String, Set<String>> items = new TreeMap<>();
            for (String user : existing.stringPropertyNames()) {
                if (user.equals(key) || (user.startsWith("%") && user.endsWith("." + key))) {
                    joined.put(user, join(existing.getProperty(user), value));
                }
                Matcher m = index.matcher(user);
                if (m.matches()) {
                    String profile = m.group(1) == null ? "" : m.group(1);
                    last.merge(profile, Integer.parseInt(m.group(2)), Math::max);
                    items.computeIfAbsent(profile, p -> new TreeSet<>()).add(existing.getProperty(user));
                }
            }
            last.forEach((profile, i) -> {
                int next = i;
                for (String item : items(value)) {
                    String unescaped = unescape(item);
                    if (!items.get(profile).contains(unescaped)) {
                        indexed.setProperty(profile + key + "[" + ++next + "]", unescaped);
                    }
                }
            });
        });
        if (!joined.isEmpty()) {
            Files.writeString(
                    file, replaceLines(Files.readString(file, StandardCharsets.UTF_8), joined), StandardCharsets.UTF_8);
        }
    }

    /** Appends the properties to the file, under a comment. */
    private static void append(Path file, Properties properties) throws IOException {
        if (!properties.isEmpty()) {
            Files.writeString(
                    file,
                    "\n# Forage configuration as Quarkus configuration\n" + lines(properties),
                    StandardCharsets.US_ASCII,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
    }

    /** The properties as lines, escaped as ASCII, without the date comment. */
    private static String lines(Properties properties) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        properties.store(out, null);
        String lines = out.toString(StandardCharsets.ISO_8859_1).replace(System.lineSeparator(), "\n");
        return lines.substring(lines.indexOf('\n') + 1);
    }

    /** Replaces in a properties text the line (with its continuation lines) of each key of {@code values}. */
    static String replaceLines(String text, Map<String, String> values) throws IOException {
        StringBuilder out = new StringBuilder();
        StringBuilder entry = new StringBuilder();
        for (String line : text.split("(?<=\n)")) {
            boolean first = entry.isEmpty();
            entry.append(line);
            String content = line.replaceFirst("\r?\n$", "");
            int backslashes =
                    content.length() - content.replaceFirst("\\\\+$", "").length();
            if (line.endsWith("\n")
                    && backslashes % 2 == 1
                    && !(first && content.stripLeading().matches("[#!].*"))) {
                continue; // continued on the next line
            }
            Properties parsed = new Properties();
            parsed.load(new StringReader(entry.toString()));
            String key = parsed.stringPropertyNames().stream().findFirst().orElse(null);
            if (key != null && values.containsKey(key)) {
                Properties replaced = new Properties();
                replaced.setProperty(key, values.get(key));
                String written = lines(replaced);
                out.append(
                        line.endsWith("\n")
                                ? written.replace("\n", line.endsWith("\r\n") ? "\r\n" : "\n")
                                : written.stripTrailing());
            } else {
                out.append(entry);
            }
            entry.setLength(0);
        }
        return out.append(entry).toString();
    }

    static Result translate(Path resources, Properties application) throws IOException {
        return translate(resources, application, null);
    }

    /** Reads {@code application.properties} of {@code dir} and returns the modules it translates. */
    static Set<String> modules(Path dir) throws IOException {
        return translate(dir, read(dir.resolve("application.properties"), StandardCharsets.ISO_8859_1))
                .modules();
    }

    private static Result translate(Path resources, Properties application, Set<String> allowed) throws IOException {
        ForageCatalogReader catalog = ForageCatalogReader.getInstance();
        Result result = new Result(
                new TreeMap<>(),
                new TreeSet<>(),
                new TreeSet<>(),
                new TreeSet<>(),
                new TreeMap<>(),
                new TreeMap<>(),
                new TreeMap<>(),
                new ArrayList<>());
        Map<String, Map<String, To>> table = table(catalog);
        // per module: why it stays forage.*, or how it adds its translation to the result; its camel.beans.* names
        Map<String, String> stays = new TreeMap<>();
        Map<String, Runnable> exports = new TreeMap<>();
        Map<String, Set<String>> beanNames = new TreeMap<>();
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
                            module, file, read(resources.resolve(file), StandardCharsets.ISO_8859_1), configs, origins);
                }
            }
            if (reason == null) {
                reason = collect(module, APPLICATION, application, configs, origins);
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
            Map<String, String> unusable = new TreeMap<>();
            Map<String, String> nativeUnusable = new TreeMap<>();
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
                            unusable,
                            nativeUnusable,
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
                stays.put(module, reason);
                continue;
            }
            beanNames.put(module, beanNames(translated.keySet()));
            exports.put(module, () -> {
                translated.forEach((key, value) ->
                        result.properties().merge(key, value, (a, b) -> LISTS.contains(key) ? join(a, b) : b));
                result.keys().addAll(keys);
                result.fixed().putAll(fixed);
                result.unusable().putAll(unusable);
                result.nativeUnusable().putAll(nativeUnusable);
                result.modules().add(module);
                result.files().addAll(files);
                result.notes()
                        .add("Forage " + module + " exported as "
                                + (catalog.getQuarkusBeans().containsKey(module) ? "camel.beans.*" : "quarkus.*")
                                + " configuration: " + String.join(", ", files)
                                + " not read at runtime, a copy mounted later is ignored; override with FORAGE_*,"
                                + " -Dforage.* or forage.* keys in config/application.properties, or keep forage.* with"
                                + " FORAGE_QUARKUS_TRANSLATION_SKIP=true.");
                if (!ignored.isEmpty()) {
                    result.notes()
                            .add("Forage " + module + ": " + String.join(", ", ignored)
                                    + " not translated, no effect on Quarkus.");
                }
            });
        }
        // Camel would merge the keys of one camel.beans.<name> into one bean; Forage registers each bean by its type
        Map<String, String> userBeans = userBeans(resources, application);
        beanNames.forEach((module, names) -> {
            for (String name : names) {
                String other = beanNames.keySet().stream()
                        .filter(m -> !m.equals(module) && beanNames.get(m).contains(name))
                        .findFirst()
                        .orElse(null);
                if (other != null || userBeans.containsKey(name)) {
                    stays.putIfAbsent(
                            module,
                            "camel.beans." + name + " is also "
                                    + (other != null
                                            ? "written for Forage " + other
                                            : "set in " + userBeans.get(name)));
                }
            }
        });
        for (String module : table.keySet()) {
            if (stays.containsKey(module)) {
                result.notes().add("Forage " + module + " stays as forage.* configuration: " + stays.get(module) + ".");
            } else if (exports.containsKey(module)) {
                exports.get(module).run();
            }
        }
        // a classpath resource the export included, also for another configuration, is in the native image
        String included = result.properties().get(RESOURCES);
        if (included != null) {
            String paths = String.join(
                    "|",
                    items(included).stream()
                            .map(item -> Pattern.quote(unescape(item)))
                            .toList());
            result.nativeUnusable().replaceAll((key, pattern) -> "(?!(classpath:/*)?(" + paths + ")$)" + pattern);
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
            Map<String, String> origins) {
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
     * handled keys with the exported value to {@code fixed}, the runtime values a bean cannot use to {@code unusable}
     * and {@code nativeUnusable}, and its keys without effect on Quarkus to {@code ignored}, or returns why the module
     * stays forage.*.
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
            Map<String, String> unusable,
            Map<String, String> nativeUnusable,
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
        QuarkusBean bean = catalog.getQuarkusBeans().get(module);
        if (bean != null) {
            String reason = bean(
                    bean,
                    name.isEmpty() ? metadata.defaultBeanName() : name,
                    prefix,
                    values,
                    defaults,
                    translated,
                    keys,
                    unusable,
                    nativeUnusable);
            if (reason != null) {
                return reason;
            }
        }
        String quarkusName = "\"" + (name.isEmpty() ? metadata.defaultBeanName() : name) + "\"";
        for (var entry : table.entrySet()) {
            To to = entry.getValue();
            if (to.key() == null) {
                // identity: a bean key is a ${FORAGE_*:...} expression, a runtime value is applied
                if (!to.ignored() && to != BEAN_KEY) {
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

    /**
     * Adds the {@code camel.beans.<bean>} keys of one configuration and the keys the native build needs for them, or
     * returns why the module stays forage.*. A key not set (or blank) and without a default writes nothing; a nested bean is
     * created only when a key below it is set, and one of the keys it requires. The Forage keys of the written values go
     * to {@code keys}, the patterns of the runtime values Camel cannot use to {@code unusable} and
     * {@code nativeUnusable}: the export checks only the exported values.
     */
    private static String bean(
            QuarkusBean bean,
            String beanName,
            String prefix,
            Map<String, String> configured,
            Map<String, String> defaults,
            Map<String, String> translated,
            Set<String> keys,
            Map<String, String> unusable,
            Map<String, String> nativeUnusable) {
        if (!BEAN_NAME.matcher(beanName).matches()) {
            return "the bean name " + beanName + " cannot be a camel.beans.* name";
        }
        // a blank value as unset: Camel Quarkus drops an empty camel.beans.* value
        Map<String, String> values = new TreeMap<>(configured);
        values.values().removeIf(String::isBlank);
        Predicate<String> isSet = key -> values.containsKey(prefix + key) || defaults.containsKey(prefix + key);
        List<String> required = bean.getRequires().get("");
        if (required != null && required.stream().noneMatch(isSet)) {
            return "Forage creates no bean without one of "
                    + String.join(
                            ", ", required.stream().map(key -> prefix + key).toList());
        }
        for (var accepted : bean.getValues().entrySet()) {
            String key = prefix + accepted.getKey();
            String v = values.getOrDefault(key, defaults.get(key));
            if (v != null && accepted.getValue().stream().noneMatch(v::equalsIgnoreCase)) {
                // Forage would use its default
                return key + " is not one of " + String.join(", ", accepted.getValue());
            }
        }
        String create = bean.getCreate().stream()
                .filter(alternative -> QuarkusBean.keys(alternative).stream().allMatch(isSet))
                .findFirst()
                .orElse(null);
        if (create == null) {
            return "the keys set do not create the bean";
        }
        Set<String> used = QuarkusBean.keys(create);
        // a key set but left out by the alternative (e.g. a username without a password) would be dropped
        for (String key : allCreateKeys(bean)) {
            if (!used.contains(key) && !bean.getProperties().containsKey(key) && values.containsKey(prefix + key)) {
                return prefix + key + " is not used by the bean";
            }
        }
        Map<String, String> lines = new TreeMap<>();
        Map<String, String> sources = new TreeMap<>(); // bean property path -> its Forage key
        Set<String> set = new TreeSet<>(); // bean properties of keys set, not defaulted
        Matcher m = QuarkusBean.KEY.matcher(create);
        StringBuilder value = new StringBuilder();
        while (m.find()) {
            String key = prefix + m.group(1);
            String v = values.getOrDefault(key, defaults.get(key));
            // a ' ends the argument; Camel drops the quotes of a "..." argument; after STRING_ARGUMENT, a #bean:,
            // #type:, ... value stays text
            if (v.contains("'") || QUOTED_ARGUMENT.matcher(v).matches()) {
                return key + " cannot be written as a Camel argument";
            }
            m.appendReplacement(value, Matcher.quoteReplacement(STRING_ARGUMENT + expression(key, literal(v))));
            keys.add(key);
            unusable.merge(key, ".*'.*|" + QUOTED_ARGUMENT.pattern(), QuarkusExport::either);
        }
        m.appendTail(value);
        for (var property : bean.getProperties().entrySet()) {
            String key = prefix + property.getKey();
            String v = values.getOrDefault(key, defaults.get(key));
            if (v == null) {
                continue;
            }
            if (Pattern.compile(PROPERTY_REFERENCE, Pattern.DOTALL).matcher(v).matches()) {
                return key + " cannot be written as a Camel bean property";
            }
            for (String path : property.getValue()) {
                lines.put(path, expression(key, literal(v)));
                sources.put(path, key);
                if (values.containsKey(key)) {
                    set.add(path);
                }
            }
        }
        Set<String> nested = new TreeSet<>();
        bean.getNested().keySet().stream()
                .filter(path -> set.stream().anyMatch(p -> p.startsWith(path + ".")))
                // the keys it and the nested beans above it require
                .filter(path -> bean.getRequires().entrySet().stream()
                        .filter(r -> path.equals(r.getKey()) || path.startsWith(r.getKey() + "."))
                        .allMatch(r -> r.getValue().stream().anyMatch(isSet)))
                .forEach(nested::add);
        lines.keySet().removeIf(path -> bean.getNested().keySet().stream()
                .anyMatch(n -> path.startsWith(n + ".") && !nested.contains(n)));
        String base = "camel.beans." + beanName;
        translated.put(base, value.toString());
        nested.forEach(
                path -> translated.put(base + "." + path, bean.getNested().get(path)));
        lines.forEach((path, v) -> {
            translated.put(base + "." + path, v);
            keys.add(sources.get(path));
            // Camel may resolve it (#bean:, #type:, #name, ...)
            unusable.merge(sources.get(path), PROPERTY_REFERENCE, QuarkusExport::either);
        });
        for (var accepted : bean.getValues().entrySet()) {
            String key = prefix + accepted.getKey();
            if (keys.contains(key)) {
                String known = String.join(
                        "|", accepted.getValue().stream().map(Pattern::quote).toList());
                unusable.merge(key, "(?!(?i:" + known + ")$).*", QuarkusExport::either);
            }
        }
        // the native build reflects on the #class: types; they must be in the Jandex index
        Set<String> classes = new TreeSet<>(bean.getReflection());
        Stream.concat(Stream.of(create), nested.stream().map(bean.getNested()::get))
                .forEach(v -> {
                    Matcher c = CLASS.matcher(v);
                    while (c.find()) {
                        classes.add(c.group(1));
                    }
                });
        if (!classes.isEmpty()) {
            translated.merge(REFLECTION, String.join(",", classes), QuarkusExport::join);
        }
        // a classpath resource (a path without a scheme other than classpath:) goes into the native image
        for (String key : bean.getResources()) {
            if (!keys.contains(prefix + key)) {
                continue;
            }
            String v = values.getOrDefault(prefix + key, "");
            // Camel reads a path without a scheme first from the classpath, also with a leading /
            String path = (v.startsWith("classpath:") ? v.substring("classpath:".length()) : v).replaceFirst("^/+", "");
            if (!path.isBlank() && CLASSPATH_PATH.matcher(path).matches()) {
                // one list item, also with a comma
                translated.merge(RESOURCES, path.replace(",", "\\,"), QuarkusExport::join);
            }
            // a classpath resource at runtime not in the image: translate(...) excludes the included ones
            nativeUnusable.put(prefix + key, CLASSPATH_PATH.pattern());
        }
        if (!bean.getNativeBuildArgs().isEmpty()) {
            translated.merge(BUILD_ARGS, String.join(",", bean.getNativeBuildArgs()), QuarkusExport::join);
        }
        for (String dependency : bean.getIndexDependencies()) {
            String[] ga = dependency.split(":");
            translated.put("quarkus.index-dependency." + ga[1] + ".group-id", ga[0]);
            translated.put("quarkus.index-dependency." + ga[1] + ".artifact-id", ga[1]);
        }
        return null;
    }

    /**
     * The names of the {@code camel.beans.*} keys of {@code application.properties} and the
     * {@code application-<profile>.properties} files (also as {@code %<profile>.}), as Camel reads them
     * ({@code my-bean} as {@code myBean}), and the file of each.
     */
    private static Map<String, String> userBeans(Path resources, Properties application) throws IOException {
        Map<String, Properties> files = new TreeMap<>();
        files.put(APPLICATION, application);
        try (Stream<Path> list = Files.list(resources)) {
            for (Path file : list.filter(f -> f.getFileName().toString().matches("application-.+\\.properties"))
                    .toList()) {
                files.put(file.getFileName().toString(), read(file, StandardCharsets.ISO_8859_1));
            }
        }
        Map<String, String> names = new TreeMap<>();
        files.forEach((file, properties) -> beanNames(properties.stringPropertyNames().stream()
                        .map(key -> key.startsWith("%") ? key.substring(key.indexOf('.') + 1) : key)
                        .toList())
                .forEach(name -> names.putIfAbsent(StringHelper.dashToCamelCase(name), file)));
        return names;
    }

    /** The names {@code <name>} of the {@code camel.beans.<name>[.<property>]} keys. */
    private static Set<String> beanNames(Collection<String> keys) {
        Set<String> names = new TreeSet<>();
        keys.stream()
                .filter(key -> key.startsWith("camel.beans."))
                .map(key -> key.substring("camel.beans.".length()).split("[.\\[]", 2)[0])
                .forEach(names::add);
        return names;
    }

    /** Either pattern. */
    private static String either(String a, String b) {
        return a + "|" + b;
    }

    private static Set<String> allCreateKeys(QuarkusBean bean) {
        Set<String> keys = new TreeSet<>();
        bean.getCreate().forEach(alternative -> keys.addAll(QuarkusBean.keys(alternative)));
        return keys;
    }

    /** Joins two comma-separated lists without duplicates. */
    private static String join(String a, String b) {
        return String.join(",", items(a + "," + b));
    }

    /** The items of a comma-separated list, as written; an escaped {@code \,} does not separate, {@code \\,} does. */
    private static Set<String> items(String list) {
        Set<String> items = new LinkedHashSet<>();
        StringBuilder item = new StringBuilder();
        for (int i = 0; i <= list.length(); i++) {
            char c = i < list.length() ? list.charAt(i) : ',';
            if (c == '\\' && i + 1 < list.length()) {
                item.append(c).append(list.charAt(++i));
            } else if (c == ',') {
                if (!item.toString().isBlank()) {
                    items.add(item.toString().trim());
                }
                item.setLength(0);
            } else {
                item.append(c);
            }
        }
        return items;
    }

    /** A list item as Quarkus reads it: {@code \,} is {@code ,}, {@code \\} is {@code \}. */
    private static String unescape(String item) {
        return item.replaceAll("\\\\(.)", "$1");
    }

    /** Why other files keep the module forage.*, or {@code null}. */
    private static String otherFiles(Path resources, String module, List<String> moduleFiles) throws IOException {
        try (Stream<Path> files = Files.list(resources)) {
            for (Path profileFile : files.filter(f -> f.getFileName().toString().startsWith("application-"))
                    .toList()) {
                Map<String, Map<String, String>> configs = new TreeMap<>();
                collect(module, "", read(profileFile, StandardCharsets.ISO_8859_1), configs, new TreeMap<>());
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
     * The value with each {@code $} escaped: Quarkus expands {@code $$} and {@code \$} to {@code $}, so a bean gets the
     * exact value Forage reads from its properties file.
     */
    private static String literal(String value) {
        return value.replace("$", "\\$");
    }

    /**
     * {@code FORAGE_<KEY>}, then {@code forage.<key>}, then the exported value: the order Forage reads them. Quarkus
     * expands the value as it expands the value the Forage Quarkus runtime translates ({@code $$} is a {@code $}).
     */
    private static String expression(String forageKey, String value) {
        return "${" + forageKey.replace('.', '_').toUpperCase(Locale.ROOT) + ":${" + forageKey + ":" + value + "}}";
    }

    /**
     * Writes into {@code javaRoot} a bean that logs at startup one warning when one of the {@code files} of the result is
     * in a directory Forage reads it from, and one when a {@code FORAGE_*} variable or {@code -Dforage.*} property of a
     * translated module is not one of its {@code keys}: the exported app does not read them; and one when a selector or
     * handled key is set at runtime to another value than the exported one, and one when a key is set at runtime to a
     * value the {@code camel.beans.*} keys cannot use (named, never its value). It observes Camel Quarkus
     * {@code BeforeConfigure}: with {@code quarkus.camel.event-bridge.enabled=false} it does not run.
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
                import java.util.HashMap;
                import java.util.List;
                import java.util.Locale;
                import java.util.Map;
                import java.util.Set;
                import java.util.TreeSet;
                import java.util.regex.Pattern;

                import io.quarkus.runtime.ImageMode;
                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.enterprise.event.Observes;
                import org.apache.camel.quarkus.main.events.BeforeConfigure;
                import org.eclipse.microprofile.config.Config;
                import org.eclipse.microprofile.config.ConfigProvider;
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

                    /** Per key: the pattern of the runtime values the camel.beans.* keys cannot use. */
                    private static final Map<String, String> UNUSABLE = Map.ofEntries(%s);

                    /** As UNUSABLE, in a native image: a classpath resource not in the image. */
                    private static final Map<String, String> NATIVE_UNUSABLE = Map.ofEntries(%s);

                    /**
                     * Before Camel binds the camel.beans.* keys: a value they cannot use may fail the startup there or be
                     * ignored. Needs quarkus.camel.event-bridge.enabled=true (the default); with it off, nothing is logged.
                     */
                    void onStart(@Observes BeforeConfigure event) {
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
                            String value = runtimeValue(key);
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
                        Set<String> unusable = new TreeSet<>();
                        Map<String, String> checks = new HashMap<>(UNUSABLE);
                        if (ImageMode.current().isNativeImage()) {
                            NATIVE_UNUSABLE.forEach((key, pattern) -> checks.merge(key, pattern, (a, b) -> a + "|" + b));
                        }
                        checks.forEach((key, pattern) -> {
                            String value = runtimeValue(key);
                            if (value != null && Pattern.compile(pattern, Pattern.DOTALL).matcher(value).matches()) {
                                unusable.add(key);
                            }
                        });
                        if (!unusable.isEmpty()) {
                            Logger.getLogger(%s.class).warnf(
                                    "Forage key(s) %%s set to a value the exported camel.beans.* keys cannot use: a ' or \\"...\\" in a"
                                            + " factory argument, a leading # in a bean property (Camel may resolve it), a value Forage would replace"
                                            + " by its default, or in a native image a classpath resource the export did not"
                                            + " include. Set them before the export, or export with"
                                            + " FORAGE_QUARKUS_TRANSLATION_SKIP=true",
                                    String.join(", ", unusable));
                        }
                    }

                    /**
                     * The FORAGE_* variable, else the -Dforage.* property of a key, or null; expanded as the camel.beans.*
                     * expression ${FORAGE_<KEY>:${forage.<key>:...}} reads it.
                     */
                    private static String runtimeValue(String key) {
                        String value = System.getProperty(key);
                        for (var env : System.getenv().entrySet()) {
                            if (envName(env.getKey()).equals(envName(key))) {
                                value = env.getValue();
                            }
                        }
                        if (value == null) {
                            return null;
                        }
                        try {
                            Config config = ConfigProvider.getConfig();
                            return config.getOptionalValue(key.replace('.', '_').toUpperCase(Locale.ROOT), String.class)
                                    .or(() -> config.getOptionalValue(key, String.class))
                                    .orElse(value);
                        } catch (RuntimeException e) {
                            return value; // an expression Quarkus cannot expand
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
                        entries(result.fixed()),
                        entries(result.unusable()),
                        entries(result.nativeUnusable()),
                        WARNING_CLASS,
                        WARNING_CLASS,
                        WARNING_CLASS,
                        WARNING_CLASS);
    }

    /** The entries as Java {@code Map.entry(...)} arguments, comma-separated. */
    private static String entries(Map<String, String> map) {
        return String.join(
                ", ",
                map.entrySet().stream()
                        .map(e -> "Map.entry(" + quoted(Set.of(e.getKey())) + ", " + quoted(Set.of(e.getValue())) + ")")
                        .toList());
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
            try (Reader reader = Files.newBufferedReader(file, charset)) {
                properties.load(reader);
            }
        }
        return properties;
    }
}
