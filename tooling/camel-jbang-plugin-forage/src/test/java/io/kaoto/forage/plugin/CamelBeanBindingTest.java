package io.kaoto.forage.plugin;

import javax.net.ssl.SSLContext;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.camel.main.Main;
import org.apache.camel.spi.Registry;
import org.apache.camel.support.jsse.SSLContextParameters;
import org.influxdb.InfluxDB;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Camel binds the exported {@code camel.beans.*} keys, as Camel Quarkus does: SmallRye Config expands the exported
 * {@code application.properties}, then Camel Main creates the beans. The beans get the values Forage would use.
 */
class CamelBeanBindingTest {

    @TempDir
    Path resources;

    private Main main;

    @AfterEach
    void stop() {
        if (main != null) {
            main.stop();
        }
    }

    /**
     * Credentials Camel would read as a number, a boolean, null or a bean reference, and credentials with a backslash or
     * {@code $$}, reach the InfluxDB client as the text Forage passes; the client sends them to the server.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "123",
                "007",
                "true",
                "FALSE",
                "null",
                "#bean:x",
                "#type:x",
                "p@ss,w0rd:)",
                "a\\b",
                "pa$$word",
                "a\\$b"
            })
    void influxDbClientGetsTheCredentialsAsText(String credential) throws Exception {
        try (InfluxDbStub server = new InfluxDbStub()) {
            store(
                    "forage-influxdb.properties",
                    Map.of(
                            "forage.influxdb.url", server.url(),
                            "forage.influxdb.username", credential,
                            "forage.influxdb.password", credential));

            bind(Map.of()).lookupByNameAndType("influxdb", InfluxDB.class).ping();

            assertThat(server.authorization()).isEqualTo(basic(credential, credential));
        }
    }

    /** A FORAGE_* password set at runtime is passed as text too. */
    @Test
    void influxDbClientGetsANumericRuntimePassword() throws Exception {
        try (InfluxDbStub server = new InfluxDbStub()) {
            Files.writeString(
                    resources.resolve("forage-influxdb.properties"),
                    "forage.influxdb.url=" + server.url() + "\nforage.influxdb.username=admin\n"
                            + "forage.influxdb.password=secret\n");

            bind(Map.of("FORAGE_INFLUXDB_PASSWORD", "456"))
                    .lookupByNameAndType("influxdb", InfluxDB.class)
                    .ping();

            assertThat(server.authorization()).isEqualTo(basic("admin", "456"));
        }
    }

    /**
     * The RabbitMQ client keys on the client factory, the cache keys on the Spring one; a lower case enum value; a
     * quoted bean property keeps its quotes (a quoted factory argument keeps the module on forage.*).
     */
    @Test
    void rabbitMqConnectionFactoryGetsTheForageValues() throws Exception {
        Files.writeString(
                resources.resolve("forage-spring-rabbitmq.properties"),
                """
                forage.rabbitmq.host=broker
                forage.rabbitmq.port=5673
                forage.rabbitmq.username=123
                forage.rabbitmq.password="pw"
                forage.rabbitmq.virtual.host=orders
                forage.rabbitmq.cache.mode=connection
                forage.rabbitmq.connection.cache.size=3
                """);

        CachingConnectionFactory factory =
                bind(Map.of()).lookupByNameAndType("rabbitConnectionFactory", CachingConnectionFactory.class);

        assertThat(factory.getHost()).isEqualTo("broker");
        assertThat(factory.getPort()).isEqualTo(5673);
        assertThat(factory.getUsername()).isEqualTo("123");
        assertThat(factory.getRabbitConnectionFactory().getPassword()).isEqualTo("\"pw\"");
        assertThat(factory.getVirtualHost()).isEqualTo("orders");
        assertThat(factory.getCacheMode()).isEqualTo(CachingConnectionFactory.CacheMode.CONNECTION);
        assertThat(factory.getConnectionCacheSize()).isEqualTo(3);
        // the Forage default, not the one of the RabbitMQ client (60000)
        assertThat(factory.getRabbitConnectionFactory().getConnectionTimeout()).isEqualTo(30000);
    }

    /** The keystore opens with its numeric password; the nested beans get the stores and the client authentication. */
    @Test
    void tlsParametersOpenTheKeyStore() throws Exception {
        Path store = resources.resolve("server.p12");
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        try (var out = Files.newOutputStream(store)) {
            keyStore.store(out, "123456".toCharArray());
        }
        Files.writeString(
                resources.resolve("forage-security-tls.properties"),
                "forage.orders.tls.keystore.path=" + store.toUri() + "\n"
                        + "forage.orders.tls.keystore.password=123456\n"
                        + "forage.orders.tls.truststore.path=" + store.toUri() + "\n"
                        + "forage.orders.tls.truststore.password=123456\n"
                        + "forage.orders.tls.truststore.type=PKCS12\n"
                        + "forage.orders.tls.client.authentication=REQUIRE\n"
                        + "forage.orders.tls.secure.socket.protocol=TLSv1.3\n");

        var registry = bind(Map.of());
        SSLContextParameters parameters = registry.lookupByNameAndType("orders", SSLContextParameters.class);

        assertThat(parameters.getKeyManagers().getKeyStore().getPassword()).isEqualTo("123456");
        assertThat(parameters.getKeyManagers().getKeyPassword()).isEqualTo("123456");
        assertThat(parameters.getTrustManagers().getKeyStore().getType()).isEqualTo("PKCS12");
        assertThat(parameters.getServerParameters().getClientAuthentication()).isEqualTo("REQUIRE");
        SSLContext context = parameters.createSSLContext(main.getCamelContext());
        assertThat(context.getProtocol()).isEqualTo("TLSv1.3");
    }

    /** Writes the exact values into a properties file of the resources. */
    private void store(String file, Map<String, String> values) throws IOException {
        Properties properties = new Properties();
        properties.putAll(values);
        try (var out = Files.newOutputStream(resources.resolve(file))) {
            properties.store(out, null);
        }
    }

    /** Exports the resources, expands the exported keys with this environment and lets Camel bind the beans. */
    private Registry bind(Map<String, String> env) throws Exception {
        QuarkusExport.Result result = QuarkusExport.export(resources);
        assertThat(result.modules()).as(String.join("\n", result.notes())).hasSize(1);
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withSources(new PropertiesConfigSource(
                        QuarkusExportTest.read(resources.resolve("application.properties")), "app", 250))
                .withSources(new EnvConfigSource(env, 300))
                .build();
        Properties beans = new Properties();
        for (String name : config.getPropertyNames()) {
            if (name.startsWith("camel.beans.")) {
                config.getOptionalValue(name, String.class).ifPresent(value -> beans.setProperty(name, value));
            }
        }
        main = new Main();
        main.setOverrideProperties(beans);
        main.start();
        return main.getCamelContext().getRegistry();
    }

    private static String basic(String username, String password) {
        return "Basic "
                + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.ISO_8859_1));
    }

    /** Answers the InfluxDB ping and keeps the Authorization header it got. */
    private static final class InfluxDbStub implements AutoCloseable {

        private final HttpServer server;
        private final AtomicReference<String> authorization = new AtomicReference<>();

        InfluxDbStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/ping", exchange -> {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getResponseHeaders().put("X-Influxdb-Version", List.of("1.8.10"));
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.start();
        }

        String url() {
            return "http://localhost:" + server.getAddress().getPort();
        }

        String authorization() {
            return authorization.get();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
