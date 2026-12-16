package io.kaoto.forage.plugin;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import io.kaoto.forage.core.common.RuntimeType;
import io.kaoto.forage.core.util.config.ConfigStore;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

/** Modules whose bean the export creates with plain Camel {@code camel.beans.*} keys. */
class QuarkusBeanExportTest {

    private static final String INFLUXDB_FILE = "forage-influxdb.properties";
    private static final String RABBITMQ_FILE = "forage-spring-rabbitmq.properties";
    private static final String TLS_FILE = "forage-security-tls.properties";
    private static final String REFLECTION = "quarkus.camel.native.reflection.include-patterns";
    private static final String BUILD_ARGS = "quarkus.native.additional-build-args";

    @TempDir
    Path project;

    /** The exported resources. */
    @TempDir
    Path resources;

    @BeforeEach
    void setUp() {
        System.setProperty("forage.config.dir", project.toString());
    }

    @AfterEach
    void tearDown() {
        List.of("forage.config.dir", ForagePlugin.FRESH_RUN).forEach(System::clearProperty);
        ConfigStore.getInstance().reload();
    }

    @Test
    void createsANamedInfluxDbClientWithCredentials() throws IOException {
        Files.writeString(
                resources.resolve(INFLUXDB_FILE),
                "forage.metrics.influxdb.url=http://localhost:8086\n"
                        + "forage.metrics.influxdb.username=admin\n"
                        + "forage.metrics.influxdb.password=secret\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.modules()).containsExactly("influxdb");
        assertThat(result.properties())
                .containsOnly(
                        Map.entry(
                                "camel.beans.metrics",
                                "#class:org.influxdb.InfluxDBFactory#connect("
                                        + "'#valueAs(java.lang.String):${FORAGE_METRICS_INFLUXDB_URL:${forage.metrics.influxdb.url:http://localhost:8086}}',"
                                        + "'#valueAs(java.lang.String):${FORAGE_METRICS_INFLUXDB_USERNAME:${forage.metrics.influxdb.username:admin}}',"
                                        + "'#valueAs(java.lang.String):${FORAGE_METRICS_INFLUXDB_PASSWORD:${forage.metrics.influxdb.password:secret}}')"),
                        Map.entry(REFLECTION, "org.influxdb.InfluxDBFactory"),
                        Map.entry("quarkus.index-dependency.influxdb-java.group-id", "org.influxdb"),
                        Map.entry("quarkus.index-dependency.influxdb-java.artifact-id", "influxdb-java"));
        // read at runtime as FORAGE_* / -Dforage.*, so none is fixed
        assertThat(result.keys())
                .containsExactly(
                        "forage.metrics.influxdb.password",
                        "forage.metrics.influxdb.url",
                        "forage.metrics.influxdb.username");
        assertThat(result.fixed()).isEmpty();
        assertThat(result.notes())
                .singleElement()
                .asString()
                .contains("influxdb exported as camel.beans.* configuration", INFLUXDB_FILE + " not read");
    }

    /** The default configuration: the default bean name; the factory method of the keys set. */
    @Test
    void createsTheDefaultInfluxDbClientWithoutCredentials() throws IOException {
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage.influxdb.url=http://localhost:8086\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.properties())
                .containsEntry(
                        "camel.beans.influxdb",
                        "#class:org.influxdb.InfluxDBFactory#connect("
                                + "'#valueAs(java.lang.String):${FORAGE_INFLUXDB_URL:${forage.influxdb.url:http://localhost:8086}}')");
    }

    /**
     * Every key with a default is written, so the bean is the one Forage creates (not the Spring defaults). Not the
     * automatic recovery: the CachingConnectionFactory of Forage turns it off.
     */
    @Test
    void createsTheSpringRabbitMqConnectionFactory() throws IOException {
        Files.writeString(
                resources.resolve(RABBITMQ_FILE),
                "forage.rabbitmq.host=broker\nforage.rabbitmq.cache.mode=CONNECTION\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        String bean = "camel.beans.rabbitConnectionFactory";
        assertThat(result.modules()).containsExactly("rabbitmq");
        assertThat(result.properties())
                .containsEntry(bean, "#class:org.springframework.amqp.rabbit.connection.CachingConnectionFactory")
                .containsEntry(
                        bean + ".rabbitConnectionFactory.host",
                        "${FORAGE_RABBITMQ_HOST:${forage.rabbitmq.host:broker}}")
                .doesNotContainKey(bean + ".rabbitConnectionFactory.automaticRecoveryEnabled")
                .containsEntry(
                        bean + ".channelCacheSize",
                        "${FORAGE_RABBITMQ_CHANNEL_CACHE_SIZE:${forage.rabbitmq.channel.cache.size:25}}")
                .containsEntry(
                        bean + ".cacheMode", "${FORAGE_RABBITMQ_CACHE_MODE:${forage.rabbitmq.cache.mode:CONNECTION}}")
                .doesNotContainKey(bean + ".addresses")
                .containsEntry(
                        REFLECTION,
                        "com.rabbitmq.client.ConnectionFactory,"
                                + "org.springframework.amqp.rabbit.connection.AbstractConnectionFactory,"
                                + "org.springframework.amqp.rabbit.connection.CachingConnectionFactory")
                .containsEntry("quarkus.index-dependency.spring-rabbit.group-id", "org.springframework.amqp")
                .containsEntry("quarkus.index-dependency.amqp-client.group-id", "com.rabbitmq");
        assertThat(result.properties().keySet().stream().filter(k -> k.startsWith(bean + ".")))
                .hasSize(12);
    }

    /** Set, the automatic recovery has no effect, as in Forage; the module is still exported. */
    @Test
    void ignoresTheRabbitMqAutomaticRecovery() throws IOException {
        Files.writeString(
                resources.resolve(RABBITMQ_FILE),
                "forage.rabbitmq.host=broker\nforage.rabbitmq.automatic.recovery.enabled=true\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.modules()).containsExactly("rabbitmq");
        assertThat(result.properties())
                .doesNotContainKey(
                        "camel.beans.rabbitConnectionFactory.rabbitConnectionFactory.automaticRecoveryEnabled");
        assertThat(result.notes()).anySatisfy(note -> assertThat(note)
                .contains("forage.rabbitmq.automatic.recovery.enabled not translated, no effect on Quarkus"));
    }

    /** The cache mode as Forage reads it, case-insensitive. */
    @Test
    void acceptsALowerCaseRabbitMqCacheMode() throws IOException {
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.cache.mode=connection\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.properties())
                .containsEntry(
                        "camel.beans.rabbitConnectionFactory.cacheMode",
                        "${FORAGE_RABBITMQ_CACHE_MODE:${forage.rabbitmq.cache.mode:connection}}");
    }

    /**
     * The native image initializes the Netty frame handler at run time, as Camel Quarkus 4.0.0 does: the reflection on
     * the RabbitMQ ConnectionFactory reaches it. A user argument is kept.
     */
    @Test
    void exportsTheRabbitMqNativeBuildArguments() throws IOException {
        Files.writeString(
                resources.resolve("application.properties"), BUILD_ARGS + "=-H:+UnlockExperimentalVMOptions\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");

        QuarkusExport.export(resources);

        assertThat(quarkus(Map.of(), Map.of()).getValues(BUILD_ARGS, String.class))
                .containsExactly(
                        "-H:+UnlockExperimentalVMOptions",
                        "--initialize-at-run-time=com.rabbitmq.client.impl.NettyFrameHandlerFactory",
                        "--initialize-at-run-time=com.rabbitmq.client.impl.NettyFrameHandlerFactory$NettyFrameHandler");
    }

    /**
     * One nested bean per level, only for the stores set; the keystore password is also the key password. A classpath
     * store goes into the native image.
     */
    @Test
    void createsTheTlsParameters() throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=classpath:server.p12\nforage.tls.keystore.password=pw\n"
                        + "forage.tls.keystore.type=PKCS12\nforage.tls.truststore.path=file:/etc/trust.jks\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        String bean = "camel.beans.sslContextParameters";
        String jsse = "#class:org.apache.camel.support.jsse.";
        assertThat(result.modules()).containsExactly("tls");
        assertThat(result.properties())
                .containsEntry(bean, jsse + "SSLContextParameters")
                .containsEntry(bean + ".keyManagers", jsse + "KeyManagersParameters")
                .containsEntry(bean + ".keyManagers.keyStore", jsse + "KeyStoreParameters")
                .containsEntry(
                        bean + ".keyManagers.keyStore.resource",
                        "${FORAGE_TLS_KEYSTORE_PATH:${forage.tls.keystore.path:classpath:server.p12}}")
                .containsEntry(
                        bean + ".keyManagers.keyPassword",
                        "${FORAGE_TLS_KEYSTORE_PASSWORD:${forage.tls.keystore.password:pw}}")
                .containsEntry(
                        bean + ".keyManagers.keyStore.password",
                        "${FORAGE_TLS_KEYSTORE_PASSWORD:${forage.tls.keystore.password:pw}}")
                .containsEntry(bean + ".trustManagers.keyStore", jsse + "KeyStoreParameters")
                .containsEntry(
                        bean + ".trustManagers.keyStore.type",
                        "${FORAGE_TLS_TRUSTSTORE_TYPE:${forage.tls.truststore.type:JKS}}")
                .containsEntry(
                        bean + ".secureSocketProtocol",
                        "${FORAGE_TLS_SECURE_SOCKET_PROTOCOL:${forage.tls.secure.socket.protocol:TLSv1.3}}")
                .doesNotContainKeys(bean + ".serverParameters", bean + ".serverParameters.clientAuthentication")
                .containsEntry("quarkus.native.resources.includes", "server.p12")
                .containsEntry(
                        REFLECTION,
                        "org.apache.camel.support.jsse.KeyManagersParameters,"
                                + "org.apache.camel.support.jsse.KeyStoreParameters,"
                                + "org.apache.camel.support.jsse.SSLContextParameters,"
                                + "org.apache.camel.support.jsse.TrustManagersParameters");
        // a key of a nested bean not created is not read
        assertThat(result.keys())
                .contains("forage.tls.keystore.path", "forage.tls.secure.socket.protocol")
                .doesNotContain("forage.tls.client.authentication");
        assertThat(result.fixed()).isEmpty();
    }

    /** As Forage: a store without its path is not created, its other keys have no effect. */
    @Test
    void createsNoTlsKeyStoreWithoutItsPath() throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.truststore.path=trust.jks\nforage.tls.keystore.password=pw\nforage.tls.keystore.type=PKCS12\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.modules()).containsExactly("tls");
        assertThat(result.properties().keySet())
                .contains("camel.beans.sslContextParameters.trustManagers.keyStore.resource")
                .noneMatch(key -> key.startsWith("camel.beans.sslContextParameters.keyManagers"));
        assertThat(result.keys()).doesNotContain("forage.tls.keystore.password", "forage.tls.keystore.type");
    }

    /** Client authentication set: the server parameters bean. */
    @Test
    void createsTheTlsServerParameters() throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.truststore.path=trust.jks\nforage.tls.client.authentication=REQUIRE\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.properties())
                .containsEntry(
                        "camel.beans.sslContextParameters.serverParameters",
                        "#class:org.apache.camel.support.jsse.SSLContextServerParameters")
                .containsEntry(
                        "camel.beans.sslContextParameters.serverParameters.clientAuthentication",
                        "${FORAGE_TLS_CLIENT_AUTHENTICATION:${forage.tls.client.authentication:REQUIRE}}")
                .doesNotContainKey("camel.beans.sslContextParameters.keyManagers")
                .containsEntry("quarkus.native.resources.includes", "trust.jks");
    }

    /** The exported app reads the values Forage reads: FORAGE_*, then -Dforage.*, then the exported value. */
    @Test
    void exportedValueIsOverridable() throws IOException {
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage.influxdb.url=http://localhost:8086\n");

        QuarkusExport.export(resources);

        assertThat(quarkus(Map.of(), Map.of()).getValue("camel.beans.influxdb", String.class))
                .isEqualTo(
                        "#class:org.influxdb.InfluxDBFactory#connect('#valueAs(java.lang.String):http://localhost:8086')");
        assertThat(quarkus(Map.of("FORAGE_INFLUXDB_URL", "http://env:8086"), Map.of())
                        .getValue("camel.beans.influxdb", String.class))
                .isEqualTo("#class:org.influxdb.InfluxDBFactory#connect('#valueAs(java.lang.String):http://env:8086')");
        assertThat(quarkus(Map.of(), Map.of("forage.influxdb.url", "http://sys:8086"))
                        .getValue("camel.beans.influxdb", String.class))
                .isEqualTo("#class:org.influxdb.InfluxDBFactory#connect('#valueAs(java.lang.String):http://sys:8086')");
    }

    /**
     * A password with a \, a $, a $$, a \$, a : or a , reaches Quarkus as Forage has it (SmallRye Config 3, as Quarkus
     * 3.40).
     */
    @ParameterizedTest
    @ValueSource(strings = {"a\\\\b", "pa$w:rd,1", "x$", "pa$$word", "a\\\\$b"})
    void exportedValueKeepsEveryOtherCharacter(String file) throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE), "forage.tls.keystore.path=k.p12\nforage.tls.keystore.password=" + file);
        String forage = QuarkusExportTest.read(resources.resolve(TLS_FILE)).getProperty("forage.tls.keystore.password");

        QuarkusExport.export(resources);

        assertThat(quarkus(Map.of(), Map.of())
                        .getConfigValue("camel.beans.sslContextParameters.keyManagers.keyStore.password")
                        .getValue())
                .isEqualTo(forage);
    }

    /**
     * Every prefix Camel resolves keeps the module on forage.* as a bean property; a factory argument is passed as
     * text ({@link CamelBeanBindingTest}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"#bean:x", "#type:x", "#class:x", "#valueAs(x)", "#property:x", "#autowired"})
    void referenceKeepsABeanPropertyOnForageNotAFactoryArgument(String value) throws IOException {
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=" + value + "\n");
        assertThat(QuarkusExport.export(resources).modules()).isEmpty();
        Files.delete(resources.resolve(RABBITMQ_FILE));
        Files.writeString(
                resources.resolve(INFLUXDB_FILE),
                "forage.influxdb.url=u\nforage.influxdb.username=admin\nforage.influxdb.password=" + value + "\n");
        assertThat(QuarkusExport.export(resources).modules()).containsExactly("influxdb");
    }

    /** What the camel.beans.* keys cannot express keeps the module on forage.* (";" = new line). */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                INFLUXDB_FILE + " | forage.influxdb.url=u;forage.influxdb.username=admin"
                        + " | forage.influxdb.username is not used by the bean",
                INFLUXDB_FILE + " | forage.influxdb.username=admin;forage.influxdb.password=p"
                        + " | forage.influxdb.url is not set",
                INFLUXDB_FILE + " | forage.my-db.influxdb.url=u | the bean name my-db cannot be a camel.beans.* name",
                INFLUXDB_FILE
                        + " | forage.influxdb.url=it's | forage.influxdb.url cannot be written as a Camel argument",
                // Camel would drop the quotes ({@link CamelBeanBindingTest})
                INFLUXDB_FILE
                        + " | forage.influxdb.url=u;forage.influxdb.username=admin;forage.influxdb.password=\"pw\""
                        + " | forage.influxdb.password cannot be written as a Camel argument",
                // Quarkus cannot keep a } or a ${ in the exported default ({@link
                // #exportedValueKeepsEveryOtherCharacter})
                INFLUXDB_FILE
                        + " | forage.influxdb.url=u;forage.influxdb.username=admin;forage.influxdb.password=pa}ss"
                        + " | forage.influxdb.password cannot be written as a Quarkus expression",
                TLS_FILE + " | forage.tls.keystore.path=k.p12;forage.tls.keystore.password=a${x}"
                        + " | forage.tls.keystore.password cannot be written as a Quarkus expression",
                // blank as unset: the password is then left out by the alternative
                INFLUXDB_FILE + " | forage.influxdb.url=u;forage.influxdb.username= ;forage.influxdb.password=p"
                        + " | forage.influxdb.password is not used by the bean",
                TLS_FILE + " | forage.tls.keystore.path=;forage.tls.keystore.password=pw"
                        + " | Forage creates no bean without one of",
                RABBITMQ_FILE + " | forage.rabbitmq.host=#bean:x"
                        + " | forage.rabbitmq.host cannot be written as a Camel bean property",
                TLS_FILE + " | forage.tls.keystore.path=k.p12;forage.tls.cipher.suites=TLS_AES_128_GCM_SHA256"
                        + " | forage.tls.cipher.suites has no Quarkus equivalent",
                // as Forage, which creates no bean
                TLS_FILE + " | forage.tls.secure.socket.protocol=TLSv1.2 | Forage creates no bean without one of"
                        + " forage.tls.keystore.path, forage.tls.truststore.path",
                // Forage would warn and use CHANNEL
                RABBITMQ_FILE + " | forage.rabbitmq.cache.mode=FAST"
                        + " | forage.rabbitmq.cache.mode is not one of CHANNEL, CONNECTION",
            })
    void keepsModuleOnForage(String file, String lines, String reason) throws IOException {
        Files.writeString(resources.resolve(file), lines.replace(";", "\n"));

        QuarkusExport.Result result = QuarkusExport.export(resources);

        assertThat(result.modules()).isEmpty();
        assertThat(result.properties()).isEmpty();
        assertThat(result.notes()).singleElement().asString().contains("stays as forage.*", reason);
        assertThat(resources.resolve("application.properties")).doesNotExist();
    }

    /**
     * The export checks the exported values; a runtime value the camel.beans.* keys cannot use is named at startup,
     * never with its value. In a native image, so is a classpath keystore other than the exported one.
     */
    @Test
    void startupWarningNamesAnUnusableRuntimeValue(@TempDir Path src, @TempDir Path classes, @TempDir Path dir)
            throws Exception {
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage.influxdb.url=http://localhost:8086\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");
        Files.writeString(
                resources.resolve(TLS_FILE), "forage.tls.keystore.path=server.p12\nforage.tls.keystore.password=pw\n");
        QuarkusExportTest.compileWarning(src, classes, QuarkusExport.translate(resources, new Properties()));

        Map<String, String> usable = Map.of(
                "FORAGE_INFLUXDB_URL", "http://prod:8086",
                "FORAGE_RABBITMQ_CACHE_MODE", "connection",
                "FORAGE_TLS_KEYSTORE_PATH", "other.p12");
        assertThat(QuarkusExportTest.startWithEnvironment(classes, dir, usable)).isEmpty();

        Map<String, String> unusable = Map.of(
                "FORAGE_INFLUXDB_URL", "http://it's",
                "FORAGE_RABBITMQ_CACHE_MODE", "FAST",
                "FORAGE_TLS_KEYSTORE_PASSWORD", "#secret");
        assertThat(QuarkusExportTest.startWithEnvironment(classes, dir, unusable))
                .contains(
                        "forage.influxdb.url, forage.rabbitmq.cache.mode, forage.tls.keystore.password",
                        "camel.beans.* keys cannot use")
                .doesNotContain("it's", "FAST", "#secret");

        assertThat(QuarkusExportTest.startWithEnvironment(classes, dir, Map.of("FORAGE_INFLUXDB_URL", "\"http://q\"")))
                .contains("forage.influxdb.url", "camel.beans.* keys cannot use")
                .doesNotContain("http://q");

        assertThat(QuarkusExportTest.startWithEnvironment(classes, dir, Map.of("FORAGE_RABBITMQ_HOST", "#type:x")))
                .contains("forage.rabbitmq.host", "camel.beans.* keys cannot use")
                .doesNotContain("#type:x");

        assertThat(startNative(classes, dir, "classpath:server.p12")).isEmpty();
        assertThat(startNative(classes, dir, "classpath:/server.p12")).isEmpty();
        assertThat(startNative(classes, dir, "/etc/tls/other.p12")).isEmpty();
        assertThat(startNative(classes, dir, "other.p12")).contains("forage.tls.keystore.path", "native image");
    }

    /** The startup warning checks a runtime value as Quarkus expands it for the camel.beans.* keys. */
    @Test
    void startupWarningChecksTheExpandedRuntimeValue(@TempDir Path src, @TempDir Path classes, @TempDir Path dir)
            throws Exception {
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");
        QuarkusExportTest.compileWarning(src, classes, QuarkusExport.translate(resources, new Properties()));

        assertThat(QuarkusExportTest.startWithEnvironment(
                        classes,
                        dir,
                        Map.of(
                                "FORAGE_RABBITMQ_CACHE_MODE",
                                "${BROKER_CACHE_MODE}",
                                "BROKER_CACHE_MODE",
                                "CONNECTION")))
                .isEmpty();
        assertThat(QuarkusExportTest.startWithEnvironment(
                        classes,
                        dir,
                        Map.of("FORAGE_RABBITMQ_CACHE_MODE", "${BROKER_CACHE_MODE}", "BROKER_CACHE_MODE", "FAST")))
                .contains("forage.rabbitmq.cache.mode", "camel.beans.* keys cannot use")
                .doesNotContain("FAST");
    }

    /** The startup warning names a runtime value with any prefix Camel resolves, never the value. */
    @ParameterizedTest
    @ValueSource(strings = {"#bean:x", "#type:x", "#class:x", "#valueAs(x)", "#property:x", "#autowired"})
    void startupWarningNamesEveryReference(String value, @TempDir Path src, @TempDir Path classes, @TempDir Path dir)
            throws Exception {
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");
        QuarkusExportTest.compileWarning(src, classes, QuarkusExport.translate(resources, new Properties()));

        assertThat(QuarkusExportTest.startWithEnvironment(
                        classes, dir, Map.of("FORAGE_RABBITMQ_HOST", value + "secret")))
                .contains("forage.rabbitmq.host", "camel.beans.* keys cannot use")
                .doesNotContain("secret");
    }

    /**
     * A plain #s3cret stays text in a factory argument; in a bean property Camel would bind the bean s3cret when one
     * exists, so the module stays on forage.*.
     */
    @Test
    void plainHashValueIsExportedOnlyAsAFactoryArgument() throws IOException {
        Files.writeString(
                resources.resolve(INFLUXDB_FILE),
                "forage.influxdb.url=u\nforage.influxdb.username=admin\nforage.influxdb.password=#s3cret\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=#s3cret\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.modules()).containsExactly("influxdb");
        assertThat(result.properties())
                .hasEntrySatisfying(
                        "camel.beans.influxdb",
                        v -> assertThat(v)
                                .contains(
                                        "'#valueAs(java.lang.String):${FORAGE_INFLUXDB_PASSWORD:${forage.influxdb.password:#s3cret}}'"));
        assertThat(result.notes())
                .contains("Forage rabbitmq stays as forage.* configuration: forage.rabbitmq.host cannot be written as a"
                        + " Camel bean property.");
    }

    /** Starts the compiled startup warning as in a native image, with this keystore path. */
    private static String startNative(Path classes, Path dir, String keystorePath) throws Exception {
        return QuarkusExportTest.startWithEnvironment(
                classes, dir, Map.of("TEST_NATIVE_IMAGE", "true", "FORAGE_TLS_KEYSTORE_PATH", keystorePath));
    }

    /** A classpath:/ store goes into the native image without the leading /, as Camel reads it. */
    @Test
    void includesAClasspathStoreWithALeadingSlash(@TempDir Path src, @TempDir Path classes, @TempDir Path dir)
            throws Exception {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=classpath:/certs/server.p12\nforage.tls.keystore.password=pw\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.properties()).containsEntry("quarkus.native.resources.includes", "certs/server.p12");
        QuarkusExportTest.compileWarning(src, classes, result);
        assertThat(startNative(classes, dir, "classpath:/certs/server.p12")).isEmpty();
        assertThat(startNative(classes, dir, "certs/server.p12")).isEmpty();
        assertThat(startNative(classes, dir, "classpath:/other.p12")).contains("forage.tls.keystore.path");
    }

    /** A store path without a scheme, also with a leading /, is read from the classpath first: it goes into the image. */
    @Test
    void includesAStoreWithoutASchemeWithALeadingSlash() throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=/certs/server.p12\nforage.tls.keystore.password=pw\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.properties()).containsEntry("quarkus.native.resources.includes", "certs/server.p12");
    }

    /** A store name with a comma is one item of the native resources. */
    @Test
    void includesAStoreWithACommaAsOneResource() throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=classpath:certs/server,2026.p12\nforage.tls.keystore.password=pw\n");

        QuarkusExport.export(resources);

        assertThat(quarkus(Map.of(), Map.of()).getValues("quarkus.native.resources.includes", String.class))
                .containsExactly("certs/server,2026.p12");
    }

    /** In a native image, a runtime store of another configuration is in the image too: no warning. */
    @Test
    void startupWarningAcceptsTheStoreOfAnotherConfiguration(
            @TempDir Path src, @TempDir Path classes, @TempDir Path dir) throws Exception {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.blue.tls.keystore.path=blue.p12\nforage.blue.tls.keystore.password=pw\n"
                        + "forage.green.tls.keystore.path=green.p12\nforage.green.tls.keystore.password=pw\n");
        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());
        assertThat(result.modules()).containsExactly("tls");
        QuarkusExportTest.compileWarning(src, classes, result);

        Map<String, String> green = Map.of("TEST_NATIVE_IMAGE", "true", "FORAGE_BLUE_TLS_KEYSTORE_PATH", "green.p12");
        assertThat(QuarkusExportTest.startWithEnvironment(classes, dir, green)).isEmpty();
        Map<String, String> other = Map.of("TEST_NATIVE_IMAGE", "true", "FORAGE_BLUE_TLS_KEYSTORE_PATH", "other.p12");
        assertThat(QuarkusExportTest.startWithEnvironment(classes, dir, other))
                .contains("forage.blue.tls.keystore.path", "native image");
    }

    /** The native lists are also joined with a user profile value, which wins; an escaped comma stays one item. */
    @Test
    void writeJoinsTheUserProfileBuildArguments() throws IOException {
        Files.writeString(
                resources.resolve("application.properties"),
                "%prod." + BUILD_ARGS + "=-H:+UnlockExperimentalVMOptions\n" + BUILD_ARGS + "=-J-Dlist=a\\\\,b\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");

        QuarkusExport.export(resources);

        String netty = "--initialize-at-run-time=com.rabbitmq.client.impl.NettyFrameHandlerFactory";
        assertThat(new SmallRyeConfigBuilder()
                        .addDefaultInterceptors()
                        .withProfile("prod")
                        .withSources(new PropertiesConfigSource(
                                QuarkusExportTest.read(resources.resolve("application.properties")), "app", 250))
                        .build()
                        .getValues(BUILD_ARGS, String.class))
                .containsExactly("-H:+UnlockExperimentalVMOptions", netty, netty + "$NettyFrameHandler");
        assertThat(quarkus(Map.of(), Map.of()).getValues(BUILD_ARGS, String.class))
                .containsExactly("-J-Dlist=a,b", netty, netty + "$NettyFrameHandler");
    }

    /** An escaped backslash before a real comma ends the item: the user list is joined without duplicates. */
    @Test
    void writeSplitsTheUserBuildArgumentsAfterAnEscapedBackslash() throws IOException {
        String netty = "--initialize-at-run-time=com.rabbitmq.client.impl.NettyFrameHandlerFactory";
        // a\\\\, in the file, a\\, in the value: Quarkus reads the item a\ and a separating comma
        Files.writeString(
                resources.resolve("application.properties"), BUILD_ARGS + "=-J-Dpath=a\\\\\\\\," + netty + "\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");

        QuarkusExport.export(resources);

        assertThat(quarkus(Map.of(), Map.of()).getValues(BUILD_ARGS, String.class))
                .containsExactly("-J-Dpath=a\\", netty, netty + "$NettyFrameHandler");
    }

    /** A user list of reflection classes is kept and extended; another user key wins. */
    @Test
    void writeJoinsTheUserReflectionClasses() throws IOException {
        Files.writeString(
                resources.resolve("application.properties"),
                REFLECTION + "=com.acme.Foo\nquarkus.index-dependency.influxdb-java.group-id=com.acme\n");
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage.influxdb.url=http://localhost:8086\n");

        QuarkusExport.export(resources);

        SmallRyeConfig quarkus = quarkus(Map.of(), Map.of());
        assertThat(quarkus.getValue(REFLECTION, String.class)).isEqualTo("com.acme.Foo,org.influxdb.InfluxDBFactory");
        assertThat(quarkus.getValue("quarkus.index-dependency.influxdb-java.group-id", String.class))
                .isEqualTo("com.acme");
    }

    /** A user list key in a file with CRLF line ends is extended on its line, with a CRLF line end. */
    @Test
    void writeKeepsTheCrlfLineEnds() throws IOException {
        Files.writeString(
                resources.resolve("application.properties"),
                "quarkus.native.resources.includes=a.txt,\\\r\n    b.txt\r\ncamel.main.name=app\r\n");
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=classpath:server.p12\nforage.tls.keystore.password=pw\n");

        QuarkusExport.export(resources);

        assertThat(Files.readString(resources.resolve("application.properties")))
                .startsWith("quarkus.native.resources.includes=a.txt,b.txt,server.p12\r\ncamel.main.name=app\r\n");
    }

    /** A user list key is extended on its own line (with its continuation line), not repeated at the end. */
    @Test
    void writeExtendsTheUserResourcesOnTheirLine() throws IOException {
        String user = "quarkus.native.resources.includes=a.txt,\\\n    b.txt\n";
        Files.writeString(resources.resolve("application.properties"), user + "camel.main.name=app\n");
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=classpath:server.p12\nforage.tls.keystore.password=pw\n");

        QuarkusExport.export(resources);

        String written = Files.readString(resources.resolve("application.properties"));
        assertThat(written)
                .startsWith("quarkus.native.resources.includes=a.txt,b.txt,server.p12\ncamel.main.name=app\n")
                .containsOnlyOnce("quarkus.native.resources.includes");
    }

    /** An indexed user list wins over a plain one, also of a profile: the generated items are added as its next indexes. */
    @Test
    void writeExtendsTheUserIndexedBuildArguments() throws IOException {
        Files.writeString(
                resources.resolve("application.properties"),
                BUILD_ARGS + "[0]=-J-Dexample=1\n%prod." + BUILD_ARGS + "[2]=-J-Dexample=2\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.rabbitmq.host=broker\n");

        QuarkusExport.export(resources);

        String netty = "--initialize-at-run-time=com.rabbitmq.client.impl.NettyFrameHandlerFactory";
        assertThat(quarkus(Map.of(), Map.of()).getValues(BUILD_ARGS, String.class))
                .containsExactly("-J-Dexample=1", netty, netty + "$NettyFrameHandler");
        assertThat(new SmallRyeConfigBuilder()
                        .addDefaultInterceptors()
                        .withProfile("prod")
                        .withSources(new PropertiesConfigSource(
                                QuarkusExportTest.read(resources.resolve("application.properties")), "app", 250))
                        .build()
                        .getValues(BUILD_ARGS, String.class))
                // SmallRye overrides the indexes one by one: the profile also gets the indexes it does not set
                .contains("-J-Dexample=2", netty, netty + "$NettyFrameHandler");
        assertThat(Files.readString(resources.resolve("application.properties")))
                .doesNotContain(BUILD_ARGS + "=");
    }

    /** A profile file setting a native list replaces the list of application.properties: it is extended too. */
    @Test
    void writeExtendsTheResourcesOfAProfileFile() throws IOException {
        Files.writeString(
                resources.resolve("application-prod.properties"), "quarkus.native.resources.includes=logo.png\n");
        Files.writeString(resources.resolve("application-dev.properties"), "camel.main.name=dev\n");
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.tls.keystore.path=classpath:server.p12\nforage.tls.keystore.password=pw\n");

        QuarkusExport.export(resources);

        assertThat(new SmallRyeConfigBuilder()
                        .addDefaultInterceptors()
                        .withProfile("prod")
                        .withSources(new PropertiesConfigSource(
                                QuarkusExportTest.read(resources.resolve("application.properties")), "app", 250))
                        .withSources(new PropertiesConfigSource(
                                QuarkusExportTest.read(resources.resolve("application-prod.properties")), "prod", 251))
                        .build()
                        .getValues("quarkus.native.resources.includes", String.class))
                .containsExactly("logo.png", "server.p12");
        assertThat(Files.readString(resources.resolve("application-dev.properties")))
                .isEqualTo("camel.main.name=dev\n");
    }

    /**
     * A camel.beans.<name> of the user in a profile file, also as my-bean (Camel reads it as myBean), keeps the module
     * on forage.*.
     */
    @ParameterizedTest
    @CsvSource({"metrics, camel.beans.metrics.name=x", "myMetrics, %staging.camel.beans.my-metrics.name=x"})
    void keepsModuleOnForageForABeanNameOfAProfileFile(String name, String line) throws IOException {
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage." + name + ".influxdb.url=u\n");
        Files.writeString(resources.resolve("application-staging.properties"), line + "\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, new Properties());

        assertThat(result.modules()).isEmpty();
        assertThat(result.notes())
                .contains("Forage influxdb stays as forage.* configuration: camel.beans." + name + " is also set in"
                        + " application-staging.properties.");
    }

    /** Two modules, or a module and the user, on one camel.beans.<name>: Camel would merge them into one bean. */
    @Test
    void keepsModulesOnForageForOneBeanName() throws IOException {
        Files.writeString(
                resources.resolve(TLS_FILE),
                "forage.orders.tls.keystore.path=k.p12\nforage.orders.tls.keystore.password=pw\n");
        Files.writeString(resources.resolve(RABBITMQ_FILE), "forage.orders.rabbitmq.host=broker\n");
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage.metrics.influxdb.url=u\n");

        QuarkusExport.Result result = QuarkusExport.translate(resources, read("%prod.camel.beans.metrics.name=x\n"));

        assertThat(result.modules()).isEmpty();
        assertThat(result.notes())
                .contains(
                        "Forage influxdb stays as forage.* configuration: camel.beans.metrics is also set in"
                                + " application.properties.",
                        "Forage rabbitmq stays as forage.* configuration: camel.beans.orders is also written for"
                                + " Forage tls.",
                        "Forage tls stays as forage.* configuration: camel.beans.orders is also written for Forage"
                                + " rabbitmq.");
    }

    private static Properties read(String lines) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(lines));
        return properties;
    }

    /** The exported app keeps the non-Forage dependencies of a translated module, not its Forage artifacts. */
    @Test
    void silentRunLeavesOutTheForageArtifacts() throws IOException {
        Files.writeString(project.resolve(INFLUXDB_FILE), "forage.influxdb.url=http://localhost:8086\n");
        Files.writeString(resources.resolve(INFLUXDB_FILE), "forage.influxdb.url=http://localhost:8086\n");

        ForagePlugin.runStarted();
        Set<String> run = ForagePlugin.dependencies(RuntimeType.QUARKUS, resources);
        assertThat(System.getProperty(ForagePlugin.FRESH_RUN)).isEqualTo("influxdb");
        Set<String> exported = ForagePlugin.dependencies(RuntimeType.QUARKUS, resources);

        assertThat(run).isEqualTo(exported).containsExactly("camel:influxdb");
    }

    /** application.properties, environment variables and system properties of the exported app. */
    private SmallRyeConfig quarkus(Map<String, String> env, Map<String, String> sys) throws IOException {
        return new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withSources(new PropertiesConfigSource(
                        QuarkusExportTest.read(resources.resolve("application.properties")), "app", 250))
                .withSources(new EnvConfigSource(env, 300))
                .withSources(new PropertiesConfigSource(sys, "sys", 400))
                .build();
    }
}
