package com.zenith.ingestion.provider;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;

import java.time.Duration;

/** Bounded connect/read timeouts for every outbound RestClient (all PacedHttp users), so a hung host cannot hold the PacedHttp lock. */
@Configuration
public class HttpTimeoutConfig {

    static ClientHttpRequestFactory factory(Duration connect, Duration read) {
        return ClientHttpRequestFactoryBuilder.detect()
                .build(ClientHttpRequestFactorySettings.defaults().withConnectTimeout(connect).withReadTimeout(read));
    }

    @Bean
    RestClientCustomizer zenithHttpTimeouts(@Value("${zenith.http.connect-timeout:10s}") Duration connect,
                                            @Value("${zenith.http.read-timeout:30s}") Duration read) {
        return b -> b.requestFactory(factory(connect, read));
    }
}
