// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GuidedSetupValidatorTest {

    @Test
    void rejectsGuidedModeOutsideDevelopmentProfile() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("server.address", "127.0.0.1");
        GuidedSetupValidator validator = new GuidedSetupValidator(properties(true), environment);

        assertThrows(IllegalStateException.class,
                () -> validator.run(new DefaultApplicationArguments(new String[0])));
    }

    @Test
    void rejectsGuidedModeWhenBoundToNonLoopbackAddress() {
        MockEnvironment environment = new MockEnvironment().withProperty("server.address", "0.0.0.0");
        environment.setActiveProfiles("dev");
        GuidedSetupValidator validator = new GuidedSetupValidator(properties(true), environment);

        assertThrows(IllegalStateException.class,
                () -> validator.run(new DefaultApplicationArguments(new String[0])));
    }

    @Test
    void permitsGuidedModeForLoopbackDevelopmentProfile() {
        MockEnvironment environment = new MockEnvironment().withProperty("server.address", "127.0.0.1");
        environment.setActiveProfiles("dev");
        GuidedSetupValidator validator = new GuidedSetupValidator(properties(true), environment);

        assertDoesNotThrow(() -> validator.run(new DefaultApplicationArguments(new String[0])));
    }

    private GamunuProperties properties(boolean guidedMode) {
        return new GamunuProperties(
                GamunuProperties.DeploymentMode.GATEWAY,
                new GamunuProperties.SetupConfig(guidedMode),
                new GamunuProperties.UpstreamConfig("https://api.example.com", "", "", 3_000, 60_000),
                new GamunuProperties.McpConfig(java.util.Map.of(), 3_000, 30_000));
    }
}
