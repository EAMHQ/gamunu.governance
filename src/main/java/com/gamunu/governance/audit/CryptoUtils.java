// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

public final class CryptoUtils {

    private CryptoUtils() {}

    public static String sha256Hex(String input) {
        return sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", e);
        }
    }

    public static String signEd25519(String data, PrivateKey privateKey) {
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(privateKey);
            sig.update(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(sig.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 signing failed", e);
        }
    }

    public static boolean verifyEd25519(String data, String base64Signature, PublicKey publicKey) {
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(publicKey);
            sig.update(data.getBytes(StandardCharsets.UTF_8));
            byte[] decodedSignature;
            try {
                decodedSignature = Base64.getDecoder().decode(base64Signature);
            } catch (IllegalArgumentException standardEncodingFailure) {
                decodedSignature = Base64.getUrlDecoder().decode(base64Signature);
            }
            return sig.verify(decodedSignature);
        } catch (Exception e) {
            return false;
        }
    }

    public static KeyPair generateEd25519KeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Ed25519 unavailable in JVM", e);
        }
    }

    public static PublicKey decodeEd25519PublicKey(String base64Der) throws GeneralSecurityException {
        byte[] bytes = Base64.getDecoder().decode(base64Der);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(bytes));
    }

    public static PrivateKey decodeEd25519PrivateKey(String base64Der) throws GeneralSecurityException {
        byte[] bytes = Base64.getDecoder().decode(base64Der);
        return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(bytes));
    }
}