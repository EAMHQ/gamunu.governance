// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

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
            int readTimeoutMs,
            String fallbackApiKey
    ) {
        @ConstructorBinding
        public UpstreamConfig {}

        public UpstreamConfig(
                String baseUrl,
                String fallbackBaseUrl,
                String defaultApiKey,
                int connectTimeoutMs,
                int readTimeoutMs
        ) {
            this(baseUrl, fallbackBaseUrl, defaultApiKey, connectTimeoutMs, readTimeoutMs, "");
        }
    }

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