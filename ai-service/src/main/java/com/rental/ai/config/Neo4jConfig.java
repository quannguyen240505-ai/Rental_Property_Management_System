package com.rental.ai.config;

import java.util.concurrent.TimeUnit;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class Neo4jConfig {
    @Bean(destroyMethod = "close")
    Driver neo4jDriver(@Value("${app.ai.neo4j.uri}") String uri,
            @Value("${app.ai.neo4j.username}") String username,
            @Value("${app.ai.neo4j.password}") String password) {
        var config = Config.builder()
                .withConnectionTimeout(2, TimeUnit.SECONDS)
                .withConnectionAcquisitionTimeout(3, TimeUnit.SECONDS)
                .withMaxConnectionPoolSize(4)
                .build();
        return GraphDatabase.driver(uri, AuthTokens.basic(username, password), config);
    }
}
