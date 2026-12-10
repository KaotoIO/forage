package io.kaoto.forage.cxf.soap;

import javax.net.ssl.SSLContext;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.camel.Consumer;
import org.apache.camel.Processor;
import org.apache.camel.component.cxf.jaxws.CxfEndpoint;
import org.apache.camel.support.jsse.SSLContextParameters;
import org.apache.cxf.Bus;
import org.apache.cxf.configuration.jsse.TLSClientParameters;
import org.apache.cxf.transport.http.HTTPConduitConfigurer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.kaoto.forage.core.common.RuntimeType;

public class ForageCxfEndpoint extends CxfEndpoint {

    private static final Logger LOG = LoggerFactory.getLogger(ForageCxfEndpoint.class);
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "0.0.0.0");
    // the transport of camel-cxf-platform-http, which serves the cxf consumers of camel run on the platform-http server
    static final String PLATFORM_HTTP_TRANSPORT = "camelCxfPlatformHttpTransport";
    static final String PLATFORM_HTTP_PATH_PROPERTY = "camel.cxf.path";
    static final String PLATFORM_HTTP_DEFAULT_PATH = "/services";
    private String sslContextParametersBeanName;
    private final AtomicBoolean sslConfigured = new AtomicBoolean(false);
    private String cxfServletPath;
    private RuntimeType runtimeType;

    public void setServletContainerCxfPath(String path, RuntimeType runtimeType) {
        this.cxfServletPath = path;
        this.runtimeType = runtimeType;
    }

    public void setSslContextParametersBeanName(String beanName) {
        this.sslContextParametersBeanName = beanName;
    }

    public String getSslContextParametersBeanName() {
        return sslContextParametersBeanName;
    }

    @Override
    public Consumer createConsumer(Processor processor) throws Exception {
        adaptAddressForServer();
        return super.createConsumer(processor);
    }

    /**
     * Turns an absolute local address of a consumer into a path, when the consumer is served on the server of the
     * runtime: the servlet of Spring Boot and Quarkus, or the platform-http server of {@code camel run}.
     */
    void adaptAddressForServer() {
        if (cxfServletPath == null && servedOnPlatformHttp()) {
            setServletContainerCxfPath(
                    getCamelContext()
                            .getPropertiesComponent()
                            .resolveProperty(PLATFORM_HTTP_PATH_PROPERTY)
                            // as the transport normalizes it: a blank path is the root
                            .map(path -> path.isBlank() ? "" : path.trim())
                            .orElse(PLATFORM_HTTP_DEFAULT_PATH),
                    RuntimeType.MAIN);
        }
        adaptAddressForServletContainer();
    }

    /**
     * Whether the consumers are served on the platform-http server, under {@code camel.cxf.path}: since Camel 4.24,
     * {@code camel run} binds the transport of camel-cxf-platform-http, which takes only a path as the address.
     */
    private boolean servedOnPlatformHttp() {
        return getCamelContext() != null
                && getCamelContext().getRegistry().lookupByName(PLATFORM_HTTP_TRANSPORT) != null;
    }

    private void adaptAddressForServletContainer() {
        if (cxfServletPath == null) {
            return;
        }

        String address = getAddress();
        if (address == null || address.startsWith("/")) {
            return;
        }

        URI uri;
        try {
            uri = new URI(address);
        } catch (URISyntaxException e) {
            return;
        }

        String host = uri.getHost();
        if (host == null || !LOCAL_HOSTS.contains(host.toLowerCase())) {
            return;
        }

        String servletPath = cxfServletPath;
        if (!servletPath.startsWith("/")) {
            servletPath = "/" + servletPath;
        }
        while (servletPath.endsWith("/")) {
            servletPath = servletPath.substring(0, servletPath.length() - 1);
        }

        String path = uri.getPath();
        String relativePath;
        if (path != null && (path.equals(servletPath) || path.startsWith(servletPath + "/"))) {
            relativePath = path.substring(servletPath.length());
            if (relativePath.isEmpty()) {
                relativePath = "/";
            }
        } else {
            relativePath = path != null && !path.isEmpty() ? path : "/";
        }

        LOG.warn(
                "Absolute CXF address '{}' detected on {} server endpoint; "
                        + "adapting to relative path '{}' (CXF servlet root: '{}')",
                address,
                runtimeType.displayName(),
                relativePath,
                servletPath);

        setAddress(relativePath);
    }

    @Override
    public Bus getBus() {
        Bus bus = super.getBus();

        if (sslContextParametersBeanName != null && sslConfigured.compareAndSet(false, true)) {
            applySsl(bus);
        }

        return bus;
    }

    private void applySsl(Bus bus) {
        SSLContextParameters sslCtx = getCamelContext()
                .getRegistry()
                .lookupByNameAndType(sslContextParametersBeanName, SSLContextParameters.class);
        if (sslCtx == null) {
            LOG.warn("SSL context parameters bean '{}' not found in registry", sslContextParametersBeanName);
            return;
        }

        try {
            SSLContext sslContext = sslCtx.createSSLContext(getCamelContext());
            TLSClientParameters tlsParams = new TLSClientParameters();
            tlsParams.setSSLSocketFactory(sslContext.getSocketFactory());

            setSslContextParameters(sslCtx);

            HTTPConduitConfigurer existing = bus.getExtension(HTTPConduitConfigurer.class);
            HTTPConduitConfigurer tlsConfigurer = (name, address, conduit) -> conduit.setTlsClientParameters(tlsParams);
            HTTPConduitConfigurer chained = existing == null
                    ? tlsConfigurer
                    : (name, address, conduit) -> {
                        existing.configure(name, address, conduit);
                        tlsConfigurer.configure(name, address, conduit);
                    };
            bus.setExtension(chained, HTTPConduitConfigurer.class);
        } catch (Exception e) {
            LOG.warn("Could not configure CXF Bus with SSL context: {}", e.getMessage(), e);
        }
    }
}
