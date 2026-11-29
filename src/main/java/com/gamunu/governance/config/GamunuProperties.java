package com.gamunu.governance.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gamunu")
public record GamunuProperties(
        DeploymentMode deploymentMode,
        SetupConfig setup,
        UpstreamConfig upstream
) {
    public enum DeploymentMode { GATEWAY, SIDECAR }

    public record SetupConfig(
            boolean guidedMode
    ) {}

    public record UpstreamConfig(
            String baseUrl,
            String fallbackBaseUrl,
            String defaultApiKey,
            int connectTimeoutMs,
            int readTimeoutMs
    ) {}
}