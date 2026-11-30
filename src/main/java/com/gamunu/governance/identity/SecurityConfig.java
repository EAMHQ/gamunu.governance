package com.gamunu.governance.identity;

import com.gamunu.governance.config.GamunuProperties;
import org.springframework.beans.factory.annotation.Value;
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

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    // Deterministic 256-bit local evaluation secret used ONLY when gamunu.setup.guided-mode=true
    public static final String LOCAL_DEV_HMAC_SECRET = "gamunu-local-guided-setup-signing-key-256bit!";

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable) // Stateless Bearer JWT API
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/swagger-ui/**",
                                "/v3/api-docs/**",
                                "/actuator/health/**",
                                "/api/v1/dev/**"
                        ).permitAll()
                        .anyRequest().authenticated()
                )
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()));

        return http.build();
    }

    /**
     * In Guided Setup Mode, validates locally signed HMAC JWTs so developers can test
     * immediately without setting up Okta/Entra ID first. In Production Mode, fetches
     * public JWKS keys from your enterprise OIDC issuer URI.
     */
    @Bean
    public JwtDecoder jwtDecoder(
            GamunuProperties props,
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String issuerUri
    ) {
        if (props.setup() != null && props.setup().guidedMode()) {
            SecretKey key = new SecretKeySpec(LOCAL_DEV_HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            return NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        }
        if (issuerUri == null || issuerUri.isBlank()) {
            throw new IllegalStateException("""
                    
                    [GAMUNU CONFIGURATION ERROR] Missing 'spring.security.oauth2.resourceserver.jwt.issuer-uri'
                    -> Why this matters : Production mode requires an enterprise OIDC provider (Okta, Entra ID, Keycloak).
                    -> How to fix it    : Set SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI or enable guided-mode=true.
                    """);
        }
        return NimbusJwtDecoder.withIssuerLocation(issuerUri).build();
    }
}