package com.productsearch.product_service.config;

import java.net.URI;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.util.Timeout;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

@Configuration
public class OpenSearchConfig {

    @Value("${opensearch.host:http://localhost:9200}")
    private String opensearchHost;

    @Value("${opensearch.client.max-conn-total:128}")
    private int maxConnTotal;

    @Value("${opensearch.client.max-conn-per-route:64}")
    private int maxConnPerRoute;

    @Value("${opensearch.client.connect-timeout-ms:2000}")
    private long connectTimeoutMs;

    @Value("${opensearch.client.response-timeout-ms:10000}")
    private long responseTimeoutMs;

    @Bean(destroyMethod = "close")
    public OpenSearchTransport openSearchTransport(ObjectMapper mapper) {
        ObjectMapper configuredMapper = mapper.copy()
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        URI uri = URI.create(opensearchHost);
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
        HttpHost host = new HttpHost(uri.getScheme(), uri.getHost(), port);

        PoolingAsyncClientConnectionManager connectionManager = PoolingAsyncClientConnectionManagerBuilder.create()
                .setMaxConnTotal(maxConnTotal)
                .setMaxConnPerRoute(maxConnPerRoute)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                        .setSocketTimeout(Timeout.ofMilliseconds(responseTimeoutMs))
                        .build())
                .build();

        return ApacheHttpClient5TransportBuilder.builder(host)
                .setMapper(new JacksonJsonpMapper(configuredMapper))
                .setHttpClientConfigCallback(httpClientBuilder ->
                        httpClientBuilder.setConnectionManager(connectionManager))
                .setRequestConfigCallback(requestConfigBuilder ->
                        requestConfigBuilder
                                .setConnectionRequestTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                                .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                                .setResponseTimeout(Timeout.ofMilliseconds(responseTimeoutMs)))
                .build();
    }

    @Bean
    public OpenSearchClient openSearchClient(OpenSearchTransport transport) {
        return new OpenSearchClient(transport);
    }
}
