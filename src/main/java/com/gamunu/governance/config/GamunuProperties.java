package com.gamunu.governance.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

@ConfigurationProperties(prefix = "gamunu")
public record GamunuProperties(
        DeploymentMode deploymentMode,
        SetupConfig setup,
        UpstreamConfig upstream,
        McpConfig mcp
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

    public record McpConfig(
            Map<String, McpServerConfig> servers,
            int connectTimeoutMs,
            int readTimeoutMs
    ) {}

    public record McpServerConfig(
            String url,
            String bearerToken
    ) {}
}