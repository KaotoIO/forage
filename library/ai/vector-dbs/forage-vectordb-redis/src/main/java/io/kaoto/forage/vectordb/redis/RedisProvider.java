package io.kaoto.forage.vectordb.redis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.kaoto.forage.core.ai.EmbeddingStoreProvider;
import io.kaoto.forage.core.annotations.ForageBean;
import dev.langchain4j.community.store.embedding.redis.RedisEmbeddingStore;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.UnifiedJedis;

/**
 * Provider for creating Redis embedding stores with configurable parameters.
 *
 * <p>This provider creates instances of {@link RedisEmbeddingStore} using configuration
 * values managed by {@link RedisConfig}. The configuration supports environment
 * variables, system properties, and configuration files for flexible deployment.
 *
 * <p><strong>Configuration:</strong>
 * <ul>
 *   <li>Host: Configured via REDIS_HOST environment variable or defaults to "localhost"</li>
 *   <li>Port: Configured via REDIS_PORT environment variable or defaults to 6379</li>
 *   <li>User: Optionally configured via REDIS_USER environment variable</li>
 *   <li>Password: Optionally configured via REDIS_PASSWORD environment variable</li>
 *   <li>Dimension: Required configuration via REDIS_DIMENSION environment variable</li>
 *   <li>Prefix: Configured via REDIS_PREFIX environment variable or defaults to "vector:"</li>
 *   <li>Index Name: Configured via REDIS_INDEX_NAME environment variable or defaults to "vector_index"</li>
 *   <li>Metadata Fields: Optionally configured via REDIS_METADATA_FIELDS environment variable</li>
 *   <li>Distance Metric: Configured via REDIS_DISTANCE_METRIC environment variable or defaults to "COSINE"</li>
 * </ul>
 *
 * <p><strong>Usage:</strong>
 * <pre>{@code
 * // Configuration is automatic through environment variables or defaults
 * RedisProvider provider = new RedisProvider();
 * EmbeddingStore<TextSegment> store = provider.create();
 * }</pre>
 *
 * @see RedisConfig
 * @see EmbeddingStoreProvider
 * @since 1.0
 */
@ForageBean(
        value = "redis",
        components = {"camel-langchain4j-embeddings"},
        description = "Redis with vector search support")
public class RedisProvider implements EmbeddingStoreProvider {
    private static final Logger LOG = LoggerFactory.getLogger(RedisProvider.class);

    /**
     * Creates a new Redis embedding store instance with the configured parameters.
     *
     * <p>This method creates a {@link RedisEmbeddingStore} using the connection details
     * and configuration from the RedisConfig. The store is ready to use for vector
     * operations once created.
     *
     * @param id optional configuration prefix for named instances
     * @return a new configured Redis embedding store instance
     */
    @Override
    public EmbeddingStore<TextSegment> create(String id) {
        final RedisConfig config = new RedisConfig(id);

        String host = config.host();
        int port = config.port();
        String user = config.user();
        String password = config.password();
        int dimension = config.dimension();
        String prefix = config.prefix();
        String indexName = config.indexName();
        String metadataFields = config.metadataFields();
        String distanceMetric = config.distanceMetric();

        LOG.trace(
                "Creating Redis embedding store: {}:{} with configuration: user={}, dimension={}, prefix={}, indexName={}, metadataFields={}, distanceMetric={}",
                host,
                port,
                user,
                dimension,
                prefix,
                indexName,
                metadataFields,
                distanceMetric);

        RedisEmbeddingStore.Builder builder = RedisEmbeddingStore.builder()
                .dimension(dimension)
                .prefix(prefix)
                .indexName(indexName);
        builder.unifiedJedis(createUnifiedJedis(user, password, host, port));

        // Set optional metadata fields if configured
        if (metadataFields != null && !metadataFields.trim().isEmpty()) {
            String[] fields = metadataFields.split(",");
            Collection<String> fieldNames = new ArrayList<>(Arrays.asList(fields));
            builder.metadataKeys(fieldNames);
        }

        // TODO: MetricType is computed but RedisEmbeddingStore.Builder does not expose a metricType() setter.
        //       Once the langchain4j community redis API adds support, apply distanceMetric here.

        return builder.build();
    }

    private static UnifiedJedis createUnifiedJedis(String user, String password, String host, int port) {
        final UnifiedJedis unifiedJedis;
        final DefaultJedisClientConfig.Builder jedisClientConfigBuilder = DefaultJedisClientConfig.builder();

        // Set optional authentication parameters if configured
        if (user != null) {
            jedisClientConfigBuilder.user(user);
        }

        if (password != null) {
            jedisClientConfigBuilder.password(password);
        }

        unifiedJedis = RedisClient.builder()
                .hostAndPort(host, port)
                .clientConfig(jedisClientConfigBuilder.build())
                .build();
        return unifiedJedis;
    }
}
