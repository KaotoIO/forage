package io.kaoto.forage.jdbc.common;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.agroal.api.AgroalDataSource;
import io.kaoto.forage.core.common.AuxiliaryBeanDescriptor;
import io.kaoto.forage.core.common.ForageModuleDescriptor;
import io.kaoto.forage.core.common.ServiceLoaderHelper;
import io.kaoto.forage.core.jdbc.DataSourceProvider;
import io.kaoto.forage.core.jta.store.ObjectStoreSettings;
import io.kaoto.forage.core.jta.store.ObjectStoreType;
import io.kaoto.forage.core.util.config.MissingConfigException;
import io.kaoto.forage.jdbc.common.aggregation.ForageAggregationRepository;
import io.kaoto.forage.jdbc.common.idempotent.ForageIdRepository;
import io.kaoto.forage.jdbc.common.idempotent.ForageJdbcMessageIdRepository;

/**
 * Module descriptor for Forage JDBC. Captures all JDBC-specific knowledge:
 * prefix discovery, provider resolution, Quarkus property translation, and auxiliary bean creation.
 *
 * @since 1.1
 */
public class JdbcModuleDescriptor implements ForageModuleDescriptor<DataSourceFactoryConfig, DataSourceProvider> {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcModuleDescriptor.class);

    /**
     * Quarkus database kinds whose XA datasource takes the JDBC URL and the driver properties as they are configured
     * without XA. The MariaDB and H2 XA datasources have almost no setters, so XA would drop their driver properties
     * (for example MariaDB's {@code sslMode}); DB2 and Oracle need the special handling of their Forage providers.
     */
    private static final Set<String> QUARKUS_XA_DB_KINDS = Set.of("postgresql", "mysql", "mssql");

    @Override
    public String modulePrefix() {
        return "jdbc";
    }

    @Override
    public DataSourceFactoryConfig createConfig(String prefix) {
        return prefix == null ? new DataSourceFactoryConfig() : new DataSourceFactoryConfig(prefix);
    }

    @Override
    public Class<DataSourceProvider> providerClass() {
        return DataSourceProvider.class;
    }

    @Override
    public String resolveProviderClassName(DataSourceFactoryConfig config) {
        return DataSourceCommonExportHelper.transformDbKindIntoProviderClass(config.dbKind());
    }

    @Override
    public String defaultBeanName() {
        return "dataSource";
    }

    @Override
    public Class<?> primaryBeanClass() {
        return AgroalDataSource.class;
    }

    @Override
    public boolean transactionEnabled(DataSourceFactoryConfig config) {
        return config.transactionEnabled();
    }

    /**
     * A Forage key (after {@code forage.[<name>.]jdbc.}; ending with {@code .}: a map) written as a Quarkus key
     * ({@code {name}}: the quoted configuration name) with the value of {@code value} and a unit ({@code S},
     * {@code M} or empty).
     */
    public record QuarkusProperty(
            String forageKey, String quarkusKey, String unit, Function<DataSourceFactoryConfig, Object> value) {}

    private static final List<QuarkusProperty> QUARKUS_PROPERTIES = List.of(
            new QuarkusProperty("db.kind", "quarkus.datasource.{name}.db-kind", "", DataSourceFactoryConfig::dbKind),
            new QuarkusProperty(
                    "password", "quarkus.datasource.{name}.password", "", DataSourceFactoryConfig::password),
            new QuarkusProperty(
                    "username", "quarkus.datasource.{name}.username", "", DataSourceFactoryConfig::username),
            new QuarkusProperty("url", "quarkus.datasource.{name}.jdbc.url", "", DataSourceFactoryConfig::jdbcUrl),
            new QuarkusProperty(
                    "pool.initial.size",
                    "quarkus.datasource.{name}.jdbc.initial-size",
                    "",
                    DataSourceFactoryConfig::initialSize),
            new QuarkusProperty(
                    "pool.min.size", "quarkus.datasource.{name}.jdbc.min-size", "", DataSourceFactoryConfig::minSize),
            new QuarkusProperty(
                    "pool.max.size", "quarkus.datasource.{name}.jdbc.max-size", "", DataSourceFactoryConfig::maxSize),
            new QuarkusProperty(
                    "pool.acquisition.timeout.seconds",
                    "quarkus.datasource.{name}.jdbc.acquisition-timeout",
                    "S",
                    DataSourceFactoryConfig::acquisitionTimeoutSeconds),
            new QuarkusProperty(
                    "pool.validation.timeout.seconds",
                    "quarkus.datasource.{name}.jdbc.validation-query-timeout",
                    "S",
                    DataSourceFactoryConfig::validationTimeoutSeconds),
            new QuarkusProperty(
                    "pool.leak.timeout.minutes",
                    "quarkus.datasource.{name}.jdbc.leak-detection-interval",
                    "M",
                    DataSourceFactoryConfig::leakTimeoutMinutes),
            new QuarkusProperty(
                    "properties.",
                    "quarkus.datasource.{name}.jdbc.additional-jdbc-properties.",
                    "",
                    DataSourceFactoryConfig::driverProperties));

    /**
     * The Forage keys {@link #translateProperties} writes as one Quarkus key each (the transaction keys are not
     * listed). Read by the catalog build.
     */
    public List<QuarkusProperty> quarkusProperties() {
        return QUARKUS_PROPERTIES;
    }

    /**
     * Forage keys (after {@code forage.[<name>.]jdbc.}) the export needs non-blank: blank, the export keeps the module
     * on {@code forage.*} (an empty Quarkus {@code jdbc.url} would start Dev Services or fail without naming the key).
     * Read by the catalog build.
     */
    public List<String> quarkusRequiredProperties() {
        return List.of("url");
    }

    /**
     * The Forage key (after {@code forage.[<name>.]jdbc.}) selecting the bean, the kinds the export translates with the
     * Quarkus keys each adds ({@code null}: any kind with a Quarkus driver in the catalog), and whether only the default
     * configuration is translated.
     */
    public record QuarkusSelector(String forageKey, Map<String, Map<String, String>> kinds, boolean defaultOnly) {}

    /** The selector of the Quarkus export. Read by the catalog build. */
    public QuarkusSelector quarkusSelector() {
        return new QuarkusSelector("db.kind", null, false);
    }

    @Override
    public Map<String, String> translateProperties(String prefix, DataSourceFactoryConfig config) {
        Map<String, String> props = new HashMap<>();

        String quarkusPrefix = "quarkus.datasource.";
        String effectivePrefix = prefix != null ? prefix : defaultBeanName();
        quarkusPrefix += "\"" + effectivePrefix + "\".";

        String quotedName = "\"" + effectivePrefix + "\"";
        for (QuarkusProperty property : QUARKUS_PROPERTIES) {
            String key = property.quarkusKey().replace("{name}", quotedName);
            Object value = property.value().apply(config);
            if (value instanceof Map<?, ?> map) {
                // Quote the key: driver property names can contain dots (e.g. oracle.jdbc.ReadTimeout)
                map.forEach((k, v) -> props.put(key + "\"" + k + "\"", String.valueOf(v)));
            } else if (value != null && !String.valueOf(value).isEmpty()) {
                props.put(key, value + property.unit());
            }
        }

        if (config.transactionEnabled()) {
            putQuarkusTransactionMode(props, quarkusPrefix, effectivePrefix, config.dbKind());
            props.put(quarkusPrefix + "jdbc.transaction-isolation-level", "READ_COMMITTED");
            props.put(
                    "quarkus.transaction-manager.default-transaction-timeout",
                    config.transactionTimeoutSeconds() + "S");
            putIfNotEmpty(props, "quarkus.transaction-manager.node-name", config.transactionNodeId());
            props.put(
                    "quarkus.transaction-manager.enable-recovery", String.valueOf(config.transactionEnableRecovery()));
            putIfNotEmpty(props, "quarkus.transaction-manager.recovery-modules", config.transactionRecoveryModules());
            putIfNotEmpty(
                    props,
                    "quarkus.transaction-manager.xa-resource-orphan-filters",
                    config.transactionXaResourceOrphanFilters());
            putIfNotEmpty(
                    props,
                    "quarkus.transaction-manager.object-store.directory",
                    config.transactionObjectStoreDirectory());
            putIfNotEmpty(props, "quarkus.transaction-manager.object-store.type", config.transactionObjectStoreType());
            putIfNotEmpty(
                    props,
                    "quarkus.transaction-manager.object-store.datasource",
                    config.transactionObjectStoreDataSource());
            props.put(
                    "quarkus.transaction-manager.object-store.create-table",
                    String.valueOf(config.transactionObjectStoreCreateTable()));
            props.put(
                    "quarkus.transaction-manager.object-store.drop-table",
                    String.valueOf(config.transactionObjectStoreDropTable()));
            putIfNotEmpty(
                    props,
                    "quarkus.transaction-manager.object-store.table-prefix",
                    config.transactionObjectStoreTablePrefix());
            props.putAll(jdbcObjectStoreDataSourceProperties(config.transactionObjectStoreSettings()));
        }

        return props;
    }

    /**
     * Uses XA, as on plain Camel and Spring Boot: by default Quarkus enlists a non-XA connection, and the database
     * takes part in the JTA transaction without a two-phase commit. Only for {@link #QUARKUS_XA_DB_KINDS}.
     */
    private static void putQuarkusTransactionMode(
            Map<String, String> props, String quarkusPrefix, String name, String dbKind) {
        if (QUARKUS_XA_DB_KINDS.contains(quarkusDbKind(dbKind))) {
            props.put(quarkusPrefix + "jdbc.transactions", "xa");
        } else {
            LOG.warn(
                    "Datasource '{}' ({}) has transactions enabled, but Forage does not switch it to XA on Quarkus:"
                            + " unless quarkus.datasource.\"{}\".jdbc.transactions is set, it joins JTA transactions"
                            + " without a two-phase commit",
                    name,
                    dbKind,
                    name);
        }
    }

    /** Normalizes a database kind the way Quarkus does ({@code DatabaseKind.normalize}). */
    private static String quarkusDbKind(String dbKind) {
        String kind = dbKind.toLowerCase(Locale.ROOT).trim();
        return "pg".equals(kind) || "pgsql".equals(kind) ? "postgresql" : kind;
    }

    /**
     * For the {@code jdbc} object store, quarkus-narayana-jta requires the referenced datasource to
     * have its transaction integration disabled (it rejects the store datasource otherwise): returns
     * {@code quarkus.datasource."<name>".jdbc.transactions=disabled}. Applies the same rules as the
     * other runtimes: the datasource must be configured and must not be a transactional Forage
     * datasource. Empty for the other store types. (The JMS module descriptor emits the same
     * property without the Forage-datasource check, as it has no JDBC dependency.)
     */
    static Map<String, String> jdbcObjectStoreDataSourceProperties(ObjectStoreSettings settings) {
        if (settings.storeType() != ObjectStoreType.JDBC) {
            return Map.of();
        }
        String name = settings.dataSource();
        if (name == null) {
            throw new MissingConfigException("The transaction object store type is 'jdbc' ("
                    + settings.typeProperty() + ") but " + settings.dataSourceProperty() + " is not set. Set it to"
                    + " the name of a non-XA Forage datasource (forage.<name>.jdbc.*) that holds the transaction"
                    + " log table.");
        }
        DataSourceFactoryConfig referenced = new DataSourceFactoryConfig(name);
        if (referenced.transactionEnabled()) {
            throw new IllegalStateException("The JDBC transaction object store datasource '" + name
                    + "' (" + settings.dataSourceProperty() + ") has transactions enabled (forage." + name
                    + ".jdbc.transaction.enabled=true). The object store needs a non-XA datasource: configure a"
                    + " separate forage.<name>.jdbc.* datasource without transaction.enabled and reference it.");
        }
        return Map.of("quarkus.datasource.\"" + name + "\".jdbc.transactions", "disabled");
    }

    /**
     * Puts the value only when it is non-null and non-empty, so unset optional configuration
     * never leaks into the translated Quarkus properties as {@code null} or empty values.
     */
    private static void putIfNotEmpty(Map<String, String> props, String key, String value) {
        if (value != null && !value.isEmpty()) {
            props.put(key, value);
        }
    }

    @Override
    public List<AuxiliaryBeanDescriptor> auxiliaryBeans(String prefix) {
        return auxiliaryBeans(prefix, name -> {
            DataSourceFactoryConfig c = createConfig(prefix);
            // Pass the original prefix (null for the default config) so the provider reads
            // forage.jdbc.* rather than forage.dataSource.jdbc.* for the default configuration.
            ForageDataSource ds = createDataSource(c, prefix);
            return ds != null ? ds.dataSource() : null;
        });
    }

    @Override
    public List<AuxiliaryBeanDescriptor> auxiliaryBeans(String prefix, Function<String, Object> primaryLookup) {
        DataSourceFactoryConfig config = createConfig(prefix);
        List<AuxiliaryBeanDescriptor> beans = new ArrayList<>();
        String lookupName = prefix != null ? prefix : defaultBeanName();

        if (config.transactionEnabled() && config.aggregationRepositoryName() != null) {
            String repoName = config.aggregationRepositoryName();
            beans.add(new AuxiliaryBeanDescriptor(repoName, ForageAggregationRepository.class, () -> {
                DataSourceFactoryConfig c = createConfig(prefix);
                AgroalDataSource ds = lookupAgroalDataSource(primaryLookup, lookupName, repoName);
                if (ds != null) {
                    return new ForageAggregationRepository(
                            ds, com.arjuna.ats.jta.TransactionManager.transactionManager(), c);
                }
                return null;
            }));
        }

        if (config.enableIdempotentRepository()) {
            String tableName = config.idempotentRepositoryTableName();
            beans.add(new AuxiliaryBeanDescriptor(tableName, ForageJdbcMessageIdRepository.class, () -> {
                DataSourceFactoryConfig c = createConfig(prefix);
                AgroalDataSource ds = lookupAgroalDataSource(primaryLookup, lookupName, tableName);
                if (ds != null) {
                    ForageIdRepository idRepo = resolveIdRepository(c);
                    return new ForageJdbcMessageIdRepository(c, ds, idRepo);
                }
                return null;
            }));
        }

        return beans;
    }

    private static AgroalDataSource lookupAgroalDataSource(
            Function<String, Object> primaryLookup, String lookupName, String auxiliaryBeanName) {
        Object primary = primaryLookup.apply(lookupName);
        if (primary == null) {
            return null;
        }
        if (!(primary instanceof AgroalDataSource agroalDataSource)) {
            throw new IllegalStateException("Forage auxiliary repository '" + auxiliaryBeanName
                    + "' requires the Forage-managed AgroalDataSource bean '" + lookupName + "', but the resolved bean"
                    + " is of type " + primary.getClass().getName()
                    + ". Auxiliary JDBC repositories (aggregation/idempotent) can only be attached to a Forage"
                    + " AgroalDataSource.");
        }
        return agroalDataSource;
    }

    /**
     * Resolves the ForageIdRepository from the provider without creating a DataSource pool.
     * Used when the primary DataSource is already available (e.g., as a Spring bean).
     */
    ForageIdRepository resolveIdRepository(DataSourceFactoryConfig config) {
        String providerClass = resolveProviderClassName(config);
        List<ServiceLoader.Provider<DataSourceProvider>> providers =
                ServiceLoader.load(DataSourceProvider.class).stream().toList();

        ServiceLoader.Provider<DataSourceProvider> provider;
        if (providers.size() == 1) {
            provider = providers.get(0);
        } else {
            provider = ServiceLoaderHelper.findProviderByClassName(providers, providerClass);
        }

        if (provider == null) {
            return null;
        }

        DataSourceProvider dsProvider = provider.get();
        if (dsProvider instanceof ForageIdRepository forageIdRepo) {
            return forageIdRepo;
        }
        return null;
    }

    /**
     * Creates a DataSource using ServiceLoader to find the appropriate provider.
     */
    ForageDataSource createDataSource(DataSourceFactoryConfig config, String name) {
        String providerClass = resolveProviderClassName(config);
        List<ServiceLoader.Provider<DataSourceProvider>> providers =
                ServiceLoader.load(DataSourceProvider.class).stream().toList();

        ServiceLoader.Provider<DataSourceProvider> provider;
        if (providers.size() == 1) {
            provider = providers.get(0);
        } else {
            provider = ServiceLoaderHelper.findProviderByClassName(providers, providerClass);
        }

        if (provider == null) {
            return null;
        }

        DataSourceProvider dsProvider = provider.get();
        AgroalDataSource dataSource = (AgroalDataSource) dsProvider.create(name);

        ForageIdRepository forageIdRepository = null;
        if (dsProvider instanceof ForageIdRepository forageIdRepo) {
            forageIdRepository = forageIdRepo;
        }

        return new ForageDataSource(dataSource, forageIdRepository);
    }
}
