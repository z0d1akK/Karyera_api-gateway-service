package com.zodiakk.apigateway.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CorsConfigTest {

    private Environment environment;

    private CorsConfig corsConfig;

    @BeforeEach
    void setUp() {
        environment = mock(Environment.class);
        corsConfig = new CorsConfig(environment);
        ReflectionTestUtils.setField(corsConfig, "allowedOrigins",
                new String[]{"http://localhost:5173", "https://karyera.example"});
    }

    @Test
    @DisplayName("configures CORS for every path")
    void configuresCorsForEveryPath() {
        when(environment.acceptsProfiles(Profiles.of("local"))).thenReturn(true);

        CorsConfiguration configuration = corsConfiguration();

        assertThat(configuration).isNotNull();
        assertThat(configuration.getAllowedOrigins())
                .containsExactly("http://localhost:5173", "https://karyera.example");
        assertThat(configuration.getAllowedOriginPatterns())
                .contains("http://localhost:[*]", "http://127.0.0.1:[*]");
        assertThat(configuration.getAllowedMethods())
                .containsExactly("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
        assertThat(configuration.getAllowedHeaders())
                .containsExactly("Authorization", "Content-Type", "Accept");
        assertThat(configuration.getAllowCredentials()).isTrue();
        assertThat(configuration.getMaxAge()).isEqualTo(3600L);
    }

    @Test
    @DisplayName("allows localhost origin patterns only on the local profile")
    void allowsLocalhostPatternsOnlyOnLocalProfile() {
        when(environment.acceptsProfiles(Profiles.of("local"))).thenReturn(true);

        assertThat(corsConfiguration().getAllowedOriginPatterns())
                .containsExactly("http://localhost:[*]", "http://127.0.0.1:[*]");
    }

    @Test
    @DisplayName("uses only explicit allowed origins outside the local profile")
    void usesOnlyExplicitOriginsOutsideLocalProfile() {
        when(environment.acceptsProfiles(Profiles.of("local"))).thenReturn(false);

        CorsConfiguration configuration = corsConfiguration();

        assertThat(configuration.getAllowedOrigins())
                .containsExactly("http://localhost:5173", "https://karyera.example");
        assertThat(configuration.getAllowedOriginPatterns()).isNullOrEmpty();
    }

    private CorsConfiguration corsConfiguration() {
        CorsConfigurationSource source = corsConfig.corsConfigurationSource();

        return source.getCorsConfiguration(
                MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/employees").build())
        );
    }
}
