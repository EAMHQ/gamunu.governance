// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import com.gamunu.governance.config.GamunuProperties;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            GamunuProperties props,
            Environment environment
    ) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable) // Stateless Bearer JWT API
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(
                            "/swagger-ui/**",
                            "/v3/api-docs/**",
                            "/actuator/health/**"
                    ).permitAll();
                    if (isGuidedDevelopmentMode(props, environment)) {
                        auth.requestMatchers("/api/v1/dev/**").permitAll();
                    }
                    auth.anyRequest().authenticated();
                })
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()));

        return http.build();
    }

    /**
     * Guided tokens are accepted only in the isolated development profile.
     * Production validates JWTs against the configured OIDC issuer.
     */
    @Bean
    public JwtDecoder jwtDecoder(
            GamunuProperties props,
            Environment environment,
            GuidedSetupSigningKey guidedSetupSigningKey
    ) {
        if (props.setup() != null && props.setup().guidedMode()) {
            if (!environment.acceptsProfiles(Profiles.of("dev"))) {
                throw new IllegalStateException(
                        "Guided authentication is available only with the isolated 'dev' profile.");
            }
            return NimbusJwtDecoder.withSecretKey(guidedSetupSigningKey.key())
                    .macAlgorithm(MacAlgorithm.HS256)
                    .build();
        }
        String issuerUri = environment.getProperty(
                "spring.security.oauth2.resourceserver.jwt.issuer-uri", "");
        if (issuerUri == null || issuerUri.isBlank()) {
            throw new IllegalStateException("""
                    
                    [GAMUNU CONFIGURATION ERROR] Missing 'spring.security.oauth2.resourceserver.jwt.issuer-uri'
                    -> Why this matters : Production mode requires an enterprise OIDC provider (Okta, Entra ID, Keycloak).
                    -> How to fix it    : Set SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI.
                    """);
        }
        return NimbusJwtDecoder.withIssuerLocation(issuerUri).build();
    }

    private boolean isGuidedDevelopmentMode(GamunuProperties props, Environment environment) {
        String bindAddress = environment.getProperty("server.address", "");
        return props.setup() != null
                && props.setup().guidedMode()
                && environment.acceptsProfiles(Profiles.of("dev"))
                && ("127.0.0.1".equals(bindAddress)
                    || "::1".equals(bindAddress)
                    || "localhost".equalsIgnoreCase(bindAddress));
    }
}