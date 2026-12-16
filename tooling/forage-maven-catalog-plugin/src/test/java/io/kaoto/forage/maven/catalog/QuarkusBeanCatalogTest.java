package io.kaoto.forage.maven.catalog;

import java.util.List;
import java.util.Map;
import io.kaoto.forage.catalog.model.ConfigEntry;
import io.kaoto.forage.core.common.QuarkusBean;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The catalog build reads a module descriptor's {@code quarkusBean()} and rejects one naming what does not exist. */
class QuarkusBeanCatalogTest {

    private static final String DESCRIPTOR = "com.acme.AcmeModuleDescriptor";

    private static final List<String> CREATE = List.of("#class:com.acme.Client#connect('{url}')");

    /** The module "acme" with the keys url, mode and store.path. */
    private static final List<ForageComponent> ACME =
            List.of(component("forage.acme.url", "forage.acme.mode", "forage.acme.store.path"));

    @Test
    void rejectsAReasonWithPropertiesOrBean() {
        assertThatThrownBy(() -> CatalogGenerator.checkQuarkusDeclarations(DESCRIPTOR, false, true, true))
                .hasMessage(
                        DESCRIPTOR + " declares quarkusUnsupportedReason() with quarkusProperties() or quarkusBean()");
        assertThatThrownBy(() -> CatalogGenerator.checkQuarkusDeclarations(DESCRIPTOR, true, false, true))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsPropertiesWithBean() {
        assertThatThrownBy(() -> CatalogGenerator.checkQuarkusDeclarations(DESCRIPTOR, true, true, false))
                .hasMessage(DESCRIPTOR + " declares both quarkusProperties() and quarkusBean()");
    }

    @Test
    void readsAValidBean() throws Exception {
        assertAllFields(CatalogGenerator.quarkusBean(ACME, DESCRIPTOR, "acme", validBean()));
    }

    @Test
    void keepsAllFieldsInTheCatalogJson() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var read = CatalogGenerator.quarkusBean(ACME, DESCRIPTOR, "acme", validBean());

        assertAllFields(
                mapper.readValue(mapper.writeValueAsString(read), io.kaoto.forage.catalog.model.QuarkusBean.class));
    }

    private static QuarkusBean validBean() {
        return new QuarkusBean(
                CREATE,
                Map.of("mode", List.of("mode"), "store.path", List.of("store.resource")),
                Map.of("store", "#class:com.acme.Store"),
                List.of("com.acme.Reflected"),
                List.of("com.acme:acme"),
                List.of("store.path"),
                Map.of("", List.of("url"), "store", List.of("store.path")),
                Map.of("mode", List.of("FAST", "SLOW")),
                List.of("--initialize-at-run-time=com.acme.Netty"));
    }

    private static void assertAllFields(io.kaoto.forage.catalog.model.QuarkusBean read) {
        assertThat(read.getCreate()).isEqualTo(CREATE);
        assertThat(read.getProperties())
                .isEqualTo(Map.of("mode", List.of("mode"), "store.path", List.of("store.resource")));
        assertThat(read.getNested()).isEqualTo(Map.of("store", "#class:com.acme.Store"));
        assertThat(read.getReflection()).containsExactly("com.acme.Reflected");
        assertThat(read.getIndexDependencies()).containsExactly("com.acme:acme");
        assertThat(read.getResources()).containsExactly("store.path");
        assertThat(read.getRequires()).isEqualTo(Map.of("", List.of("url"), "store", List.of("store.path")));
        assertThat(read.getValues()).isEqualTo(Map.of("mode", List.of("FAST", "SLOW")));
        assertThat(read.getNativeBuildArgs()).containsExactly("--initialize-at-run-time=com.acme.Netty");
    }

    @Test
    void rejectsAnUnknownKeyInAnAlternative() {
        QuarkusBean bean = bean(List.of("#class:com.acme.Client#connect('{host}')"), Map.of(), Map.of(), Map.of());

        assertRejected(bean, "lists forage.acme.host, not a config entry");
    }

    @Test
    void rejectsAnUnknownKeyOfAProperty() {
        QuarkusBean bean = bean(CREATE, Map.of("timeout", List.of("timeout")), Map.of(), Map.of());

        assertRejected(bean, "lists forage.acme.timeout, not a config entry");
    }

    @Test
    void rejectsAnUnknownRequiredKey() {
        QuarkusBean bean = bean(CREATE, Map.of(), Map.of("", List.of("host")), Map.of());

        assertRejected(bean, "lists forage.acme.host, not a config entry");
    }

    @Test
    void rejectsRequiredKeysOfNoNestedBean() {
        QuarkusBean bean = bean(CREATE, Map.of(), Map.of("trust", List.of("url")), Map.of());

        assertRejected(bean, "requires keys for trust, not a nested bean");
    }

    @Test
    void rejectsTheValuesOfAnUnknownKey() {
        QuarkusBean bean = bean(CREATE, Map.of(), Map.of(), Map.of("speed", List.of("FAST")));

        assertRejected(bean, "lists forage.acme.speed, not a config entry");
    }

    @Test
    void rejectsABeanWithoutAlternative() {
        QuarkusBean bean = bean(List.of(), Map.of(), Map.of(), Map.of());

        assertRejected(bean, "has no create alternative");
    }

    @Test
    void rejectsANestedBeanWithoutClass() {
        QuarkusBean bean = new QuarkusBean(
                CREATE,
                Map.of(),
                Map.of("trust", "com.acme.Trust"),
                List.of(),
                List.of(),
                List.of(),
                Map.of(),
                Map.of(),
                List.of());

        assertRejected(bean, "creates trust without #class:");
    }

    @Test
    void rejectsAnIndexDependencyWithoutGroupId() {
        QuarkusBean bean = new QuarkusBean(
                CREATE,
                Map.of(),
                Map.of(),
                List.of(),
                List.of("acme-client"),
                List.of(),
                Map.of(),
                Map.of(),
                List.of());

        assertRejected(bean, "lists acme-client, not groupId:artifactId");
    }

    /** A key the bean writes cannot also be ignored or handled: the export would still write it. */
    @Test
    void rejectsABeanKeyAlsoIgnoredOrHandled() throws Exception {
        var read = CatalogGenerator.quarkusBean(
                ACME, DESCRIPTOR, "acme", bean(CREATE, Map.of("mode", List.of("mode")), Map.of(), Map.of()));

        assertThatThrownBy(() -> CatalogGenerator.checkBeanKeys(DESCRIPTOR, read, List.of("url"), List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(DESCRIPTOR + " lists url in quarkusBean() and in quarkusIgnoredProperties() or"
                        + " quarkusHandledProperties()");
        assertThatThrownBy(() -> CatalogGenerator.checkBeanKeys(DESCRIPTOR, read, List.of(), List.of("mode")))
                .hasMessageContaining("lists mode in quarkusBean()");
        CatalogGenerator.checkBeanKeys(DESCRIPTOR, read, List.of("store.path"), List.of());
    }

    /** A bean without nested beans, reflection, index dependencies, resources or native build arguments. */
    private static QuarkusBean bean(
            List<String> create,
            Map<String, List<String>> properties,
            Map<String, List<String>> requires,
            Map<String, List<String>> values) {
        return new QuarkusBean(
                create, properties, Map.of(), List.of(), List.of(), List.of(), requires, values, List.of());
    }

    private static void assertRejected(QuarkusBean bean, String message) {
        assertThatThrownBy(() -> CatalogGenerator.quarkusBean(ACME, DESCRIPTOR, "acme", bean))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(DESCRIPTOR + ".quarkusBean() " + message);
    }

    private static ForageComponent component(String... keys) {
        ForageComponent component = new ForageComponent();
        component.setConfigurationProperties(List.of(keys).stream()
                .map(key -> new ConfigEntry(key, "string", key, false))
                .toList());
        return component;
    }
}
