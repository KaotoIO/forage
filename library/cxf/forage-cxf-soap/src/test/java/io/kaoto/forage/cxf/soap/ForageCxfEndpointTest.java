package io.kaoto.forage.cxf.soap;

import org.apache.camel.impl.DefaultCamelContext;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ForageCxfEndpointTest {

    @Test
    void absoluteAddressBecomesAPathOnThePlatformHttpServer() throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext()) {
            context.getRegistry().bind(ForageCxfEndpoint.PLATFORM_HTTP_TRANSPORT, new Object());

            assertThat(adaptedAddress(context, "http://localhost:8080/services/hello"))
                    .isEqualTo("/hello");
            assertThat(adaptedAddress(context, "http://0.0.0.0:9000/hello")).isEqualTo("/hello");
            assertThat(adaptedAddress(context, "http://localhost:8080")).isEqualTo("/");
            assertThat(adaptedAddress(context, "http://localhost:8080/services"))
                    .isEqualTo("/");
            assertThat(adaptedAddress(context, "/hello")).isEqualTo("/hello");
            // a remote host is not served here: the transport reports it
            assertThat(adaptedAddress(context, "http://example.com/services/hello"))
                    .isEqualTo("http://example.com/services/hello");
        }
    }

    @Test
    void pathOfThePlatformHttpServerComesFromCamelCxfPath() throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext()) {
            context.getRegistry().bind(ForageCxfEndpoint.PLATFORM_HTTP_TRANSPORT, new Object());
            context.getPropertiesComponent()
                    .addInitialProperty(ForageCxfEndpoint.PLATFORM_HTTP_PATH_PROPERTY, "/soap//");

            assertThat(adaptedAddress(context, "http://localhost:8080/soap/hello"))
                    .isEqualTo("/hello");
        }
    }

    @Test
    void camelCxfPathIsTrimmedAsTheTransportDoes() throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext()) {
            context.getRegistry().bind(ForageCxfEndpoint.PLATFORM_HTTP_TRANSPORT, new Object());
            context.getPropertiesComponent()
                    .addInitialProperty(ForageCxfEndpoint.PLATFORM_HTTP_PATH_PROPERTY, " /soap/ ");

            assertThat(adaptedAddress(context, "http://localhost:8080/soap/hello"))
                    .isEqualTo("/hello");
        }
    }

    @Test
    void blankCamelCxfPathIsTheRoot() throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext()) {
            context.getRegistry().bind(ForageCxfEndpoint.PLATFORM_HTTP_TRANSPORT, new Object());
            context.getPropertiesComponent()
                    .addInitialProperty(ForageCxfEndpoint.PLATFORM_HTTP_PATH_PROPERTY, " \u2003 ");

            assertThat(adaptedAddress(context, "http://localhost:8080/%E2%80%83/hello"))
                    .isEqualTo("/\u2003/hello");
        }
    }

    @Test
    void absoluteAddressIsKeptWithoutThePlatformHttpServer() throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext()) {
            assertThat(adaptedAddress(context, "http://localhost:8080/services/hello"))
                    .isEqualTo("http://localhost:8080/services/hello");
        }
    }

    private static String adaptedAddress(DefaultCamelContext context, String address) {
        ForageCxfEndpoint endpoint = new ForageCxfEndpoint();
        endpoint.setCamelContext(context);
        endpoint.setAddress(address);
        endpoint.adaptAddressForServer();
        return endpoint.getAddress();
    }
}
