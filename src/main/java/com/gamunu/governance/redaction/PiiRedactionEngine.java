// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.redaction;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class PiiRedactionEngine {

    // High-precision patterns for enterprise secrets & regulated PII
    private static final Pattern AWS_ACCESS_KEY = Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b");
    private static final Pattern API_SECRET_TOKEN = Pattern.compile("\\b(sk-[a-zA-Z0-9_-]{20,}|ghp_[a-zA-Z0-9]{30,})\\b");
    private static final Pattern US_SSN = Pattern.compile("\\b(?!000|666|9\\d{2})\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}\\b");
    private static final Pattern EMAIL_ADDRESS = Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");
    private static final Pattern CARD_CANDIDATE = Pattern.compile("\\b(?:\\d[ -]*?){13,19}\\b");

    public record InspectionResult(
            String sanitizedText,
            Set<String> detectedCategories,
            boolean containsCriticalSecret
    ) {}

    /**
     * Scans supported sensitive-data patterns using precompiled regular expressions and Luhn verification.
     */
    public InspectionResult inspectAndRedact(String input) {
        if (input == null || input.isEmpty()) {
            return new InspectionResult(input, Set.of(), false);
        }

        Set<String> categories = new LinkedHashSet<>();
        boolean criticalSecret = false;
        String text = input;

        // 1. Cloud & LLM API Keys (Critical Secret)
        Matcher awsMatcher = AWS_ACCESS_KEY.matcher(text);
        if (awsMatcher.find()) {
            categories.add("CREDENTIAL_AWS_KEY");
            criticalSecret = true;
            text = awsMatcher.replaceAll("[REDACTED:AWS_KEY]");
        }

        Matcher apiMatcher = API_SECRET_TOKEN.matcher(text);
        if (apiMatcher.find()) {
            categories.add("CREDENTIAL_API_TOKEN");
            criticalSecret = true;
            text = apiMatcher.replaceAll("[REDACTED:API_TOKEN]");
        }

        // 2. Government National IDs (US SSN)
        Matcher ssnMatcher = US_SSN.matcher(text);
        if (ssnMatcher.find()) {
            categories.add("PII_SSN");
            text = ssnMatcher.replaceAll("[REDACTED:SSN]");
        }

        // 3. Payment Cards (Verified with ISO/IEC 7812 Luhn Checksum to prevent false positives)
        Matcher cardMatcher = CARD_CANDIDATE.matcher(text);
        StringBuilder cardSb = new StringBuilder();
        boolean cardFound = false;
        while (cardMatcher.find()) {
            String rawMatch = cardMatcher.group();
            String digitsOnly = rawMatch.replaceAll("[^0-9]", "");
            if (digitsOnly.length() >= 13 && digitsOnly.length() <= 19 && passesLuhnCheck(digitsOnly)) {
                cardFound = true;
                cardMatcher.appendReplacement(cardSb, "[REDACTED:PAYMENT_CARD]");
            } else {
                cardMatcher.appendReplacement(cardSb, Matcher.quoteReplacement(rawMatch));
            }
        }
        if (cardFound) {
            categories.add("FINANCIAL_PCI_CARD");
            cardMatcher.appendTail(cardSb);
            text = cardSb.toString();
        }

        // 4. Personal Email Addresses
        Matcher emailMatcher = EMAIL_ADDRESS.matcher(text);
        if (emailMatcher.find()) {
            categories.add("PII_EMAIL");
            text = emailMatcher.replaceAll("[REDACTED:EMAIL]");
        }

        return new InspectionResult(text, Set.copyOf(categories), criticalSecret);
    }

    /**
     * ISO/IEC 7812 Luhn checksum: distinguishes real Visa/Mastercard/Amex numbers from random 16-digit IDs.
     */
    public static boolean passesLuhnCheck(String digits) {
        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alternate = !alternate;
        }
        return (sum % 10 == 0);
    }
}