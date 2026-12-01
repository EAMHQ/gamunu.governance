// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;

@Component
public class GuidedSetupSigningKey {

    private final SecretKey key;

    public GuidedSetupSigningKey() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        this.key = new SecretKeySpec(secret, "HmacSHA256");
    }

    public SecretKey key() {
        return key;
    }
}
