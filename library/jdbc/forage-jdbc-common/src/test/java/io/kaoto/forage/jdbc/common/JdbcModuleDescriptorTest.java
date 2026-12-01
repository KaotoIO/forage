package io.kaoto.forage.jdbc.common;

import java.util.Map;
import io.kaoto.forage.core.util.config.ConfigStore;
import io.kaoto.forage.core.util.config.MissingConfigException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcModuleDescriptorTest {

    @BeforeEach
    void setUp() {
        System.setProperty("forage.jdbc.db.kind", "postgresql");
        System.setProperty("forage.jdbc.url", "jdbc:postgresql://localhost/test");
        System.setProperty("forage.jdbc.username", "user");
        System.setProperty("forage.jdbc.password", "pass");
        System.setProperty("forage.jdbc.pool.min.size", "2");
        System.setProperty("forage.jdbc.pool.max.size", "20");
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("forage.jdbc.db.kind");
        System.clearProperty("forage.jdbc.url");
        System.clearProperty("forage.jdbc.username");
        System.clearProperty("forage.jdbc.password");
        System.clearProperty("forage.jdbc.pool.min.size");
        System.clearProperty("forage.jdbc.pool.max.size");
        // Constructing DataSourceFactoryConfig caches the system-property values (including
        // forage.jdbc.transaction.enabled=true from unsetOptionalPropertiesAreNotTranslated)
        // in the singleton ConfigStore; clearing the system properties alone leaves those
        // stale values behind for later tests in the same JVM
        ConfigStore.getInstance().reload();
    }

    @Test
    void maxSizeComesFromMaxSizeNotMinSize() {
        DataSourceFactoryConfig config = new DataSourceFactoryConfig();
        Map<String, String> props = new JdbcModuleDescriptor().translateProperties(null, config);

        assertThat(props.get("quarkus.datasource.\"dataSource\".jdbc.min-size")).isEqualTo("2");
        assertThat(props.get("quarkus.datasource.\"dataSource\".jdbc.max-size")).isEqualTo("20");
    }

    @Test
    void transactionalDataSourceUsesXa() {
        System.setProperty("forage.jdbc.transaction.enabled", "true");
        try {
            Map<String, String> props =
                    new JdbcModuleDescriptor().translateProperties(null, new DataSourceFactoryConfig());

            // As on plain Camel and Spring Boot: the database takes part in a two-phase commit
            assertThat(props).containsEntry("quarkus.datasource.\"dataSource\".jdbc.transactions", "xa");
        } finally {
            System.clearProperty("forage.jdbc.transaction.enabled");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "MSSQL", "pg", " pgsql "})
    void transactionalDataSourceUsesXaForEveryKindTheXaDataSourceSupports(String dbKind) {
        // Database kinds are matched as Quarkus normalizes them: case, spaces and PostgreSQL aliases
        System.setProperty("forage.jdbc.db.kind", dbKind);
        System.setProperty("forage.jdbc.transaction.enabled", "true");
        try {
            Map<String, String> props =
                    new JdbcModuleDescriptor().translateProperties(null, new DataSourceFactoryConfig());

            assertThat(props).containsEntry("quarkus.datasource.\"dataSource\".jdbc.transactions", "xa");
        } finally {
            System.clearProperty("forage.jdbc.transaction.enabled");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mariadb", "h2", "db2", "oracle"})
    void transactionalDataSourceWithoutQuarkusXaSupportKeepsTheQuarkusTransactionMode(String dbKind) {
        // XA would drop the MariaDB and H2 driver properties; DB2 and Oracle need their providers' XA handling
        System.setProperty("forage.jdbc.db.kind", dbKind);
        System.setProperty("forage.jdbc.transaction.enabled", "true");
        try {
            Map<String, String> props =
                    new JdbcModuleDescriptor().translateProperties(null, new DataSourceFactoryConfig());

            assertThat(props.keySet()).noneMatch(key -> key.endsWith(".jdbc.transactions"));
        } finally {
            System.clearProperty("forage.jdbc.transaction.enabled");
        }
    }

    @Test
    void nonTransactionalDataSourceKeepsTheQuarkusTransactionMode() {
        Map<String, String> props = new JdbcModuleDescriptor().translateProperties(null, new DataSourceFactoryConfig());

        assertThat(props.keySet()).noneMatch(key -> key.endsWith(".jdbc.transactions"));
    }

    @Test
    void unsetOptionalPropertiesAreNotTranslated() {
        System.setProperty("forage.jdbc.transaction.enabled", "true");
        try {
            DataSourceFactoryConfig config = new DataSourceFactoryConfig();
            Map<String, String> props = new JdbcModuleDescriptor().translateProperties(null, config);

            // Optional properties without a configured value must be absent from the
            // translated map, not present as null or the literal string "null"
            assertThat(props).doesNotContainKey("quarkus.transaction-manager.node-name");
            assertThat(props).doesNotContainKey("quarkus.transaction-manager.object-store.datasource");
            assertThat(props.values()).noneMatch(v -> v == null || v.isEmpty() || "null".equals(v));
        } finally {
            System.clearProperty("forage.jdbc.transaction.enabled");
        }
    }

    @Test
    void driverPropertiesBecomeQuotedAdditionalJdbcProperties() {
        System.setProperty("forage.jdbc.properties.sslConnection", "true");
        System.setProperty("forage.jdbc.properties.oracle.jdbc.ReadTimeout", "5000");
        try {
            DataSourceFactoryConfig config = new DataSourceFactoryConfig();
            Map<String, String> props = new JdbcModuleDescriptor().translateProperties(null, config);

            assertThat(props)
                    .containsEntry(
                            "quarkus.datasource.\"dataSource\".jdbc.additional-jdbc-properties.\"sslConnection\"",
                            "true")
                    .containsEntry(
                            "quarkus.datasource.\"dataSource\".jdbc.additional-jdbc-properties.\"oracle.jdbc.ReadTimeout\"",
                            "5000");
        } finally {
            System.clearProperty("forage.jdbc.properties.sslConnection");
            System.clearProperty("forage.jdbc.properties.oracle.jdbc.ReadTimeout");
        }
    }

    @Test
    void jdbcObjectStoreIsTranslatedWithANonTransactionalStoreDataSource() {
        Map<String, String> objectStore = Map.of(
                "forage.jdbc.transaction.enabled", "true",
                "forage.jdbc.transaction.object.store.type", "jdbc",
                "forage.jdbc.transaction.object.store.datasource", "txlog",
                "forage.jdbc.transaction.object.store.create.table", "true",
                "forage.txlog.jdbc.db.kind", "postgresql",
                "forage.txlog.jdbc.url", "jdbc:postgresql://localhost/test");
        objectStore.forEach(System::setProperty);
        try {
            Map<String, String> props =
                    new JdbcModuleDescriptor().translateProperties(null, new DataSourceFactoryConfig());

            assertThat(props)
                    .containsEntry("quarkus.transaction-manager.object-store.type", "jdbc")
                    .containsEntry("quarkus.transaction-manager.object-store.datasource", "txlog")
                    .containsEntry("quarkus.transaction-manager.object-store.create-table", "true")
                    .containsEntry("quarkus.transaction-manager.object-store.drop-table", "false")
                    .containsEntry("quarkus.transaction-manager.object-store.table-prefix", "forage_")
                    // quarkus-narayana-jta rejects a store datasource with transaction integration
                    .containsEntry("quarkus.datasource.\"txlog\".jdbc.transactions", "disabled")
                    .containsEntry("quarkus.datasource.\"dataSource\".jdbc.transactions", "xa");
        } finally {
            objectStore.keySet().forEach(System::clearProperty);
        }
    }

    @Test
    void jdbcObjectStoreWithoutDataSourceFailsTranslation() {
        Map<String, String> objectStore = Map.of(
                "forage.jdbc.transaction.enabled", "true",
                "forage.jdbc.transaction.object.store.type", "jdbc");
        objectStore.forEach(System::setProperty);
        try {
            DataSourceFactoryConfig config = new DataSourceFactoryConfig();

            assertThatThrownBy(() -> new JdbcModuleDescriptor().translateProperties(null, config))
                    .isInstanceOf(MissingConfigException.class)
                    .hasMessageContaining("forage.jdbc.transaction.object.store.datasource");
        } finally {
            objectStore.keySet().forEach(System::clearProperty);
        }
    }

    @Test
    void jdbcObjectStoreReferencingATransactionalDataSourceFailsTranslation() {
        Map<String, String> objectStore = Map.of(
                "forage.jdbc.transaction.enabled", "true",
                "forage.jdbc.transaction.object.store.type", "jdbc",
                "forage.jdbc.transaction.object.store.datasource", "xalog",
                "forage.xalog.jdbc.db.kind", "postgresql",
                "forage.xalog.jdbc.transaction.enabled", "true");
        objectStore.forEach(System::setProperty);
        try {
            DataSourceFactoryConfig config = new DataSourceFactoryConfig();

            assertThatThrownBy(() -> new JdbcModuleDescriptor().translateProperties(null, config))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'xalog'")
                    .hasMessageContaining("non-XA");
        } finally {
            objectStore.keySet().forEach(System::clearProperty);
        }
    }

    @Test
    void fileSystemObjectStoreDoesNotTouchOtherDataSources() {
        System.setProperty("forage.jdbc.transaction.enabled", "true");
        try {
            Map<String, String> props =
                    new JdbcModuleDescriptor().translateProperties(null, new DataSourceFactoryConfig());

            assertThat(props).containsEntry("quarkus.transaction-manager.object-store.type", "file-system");
            // Only the transactional datasource itself gets a transaction mode
            assertThat(props.keySet())
                    .filteredOn(key -> key.endsWith(".jdbc.transactions"))
                    .containsExactly("quarkus.datasource.\"dataSource\".jdbc.transactions");
        } finally {
            System.clearProperty("forage.jdbc.transaction.enabled");
        }
    }
}
