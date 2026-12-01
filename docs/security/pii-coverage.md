# PII and secret coverage

This page documents the current pattern-based checks in `PiiRedactionEngine`,
`InboundPromptSanitizer`, and `SlidingWindowStreamRedactor`. These checks are
not complete DLP and are not a guarantee that every sensitive value is found.

## Detectors implemented

| Category | Pattern or rule | Inbound behavior |
|---|---|---|
| AWS access-key identifiers | `AKIA` or `ASIA` followed by 16 uppercase letters/digits | Critical secret; request is denied with HTTP 422 when found in a supported message field. |
| Selected API tokens | `sk-` followed by at least 20 allowed characters, or `ghp_` followed by at least 30 alphanumeric characters | Critical secret; request is denied with HTTP 422 when found in a supported message field. |
| US Social Security numbers | `NNN-NN-NNNN`, excluding selected invalid area/group/serial values | Replaced with `[REDACTED:SSN]` when policy redaction is enabled. |
| Email addresses | A basic address pattern with a dotted domain | Replaced with `[REDACTED:EMAIL]` when policy redaction is enabled. |
| Payment-card candidates | 13–19 digits, allowing spaces or hyphens, then validated with the Luhn checksum | Replaced with `[REDACTED:PAYMENT_CARD]` when policy redaction is enabled. |

Detected credential categories are replaced with a redaction marker internally,
but the inbound request is denied rather than sent to the AI provider. SSN,
email, and card candidates are only changed in the outbound prompt when the
tenant policy enables redaction; detection tags may still be recorded when
redaction is disabled.

Inbound scanning traverses message `content`, `tool_calls`, and
`function_call` values, including nested maps and lists. It is not a general
recursive scan of every top-level request property.

## Response handling

- **Non-streaming:** successful standard responses inspect `choices[].message`
  and redact text values named `content`, `text`, `refusal`, and `arguments`.
- **Streaming:** supported `choices[].delta` text fields are redacted. A
  48-character lookahead buffer is used to cover patterns split across
  successive SSE chunks.
- **Unknown formats:** a standard JSON response without the expected
  `choices` array is returned unchanged. Provider-specific formats and
  unsupported text fields are not guaranteed to be inspected.
- **Failures:** if a supported standard response cannot be parsed, the gateway
  fails closed rather than returning that response as successful. A malformed
  SSE chunk also raises an inspection failure.

The outbound response filter reuses the same finite detectors. It does not
inspect images, audio, video, embeddings, arbitrary binary data, hidden
metadata, or every provider-specific tool format.

## Not detected or not guaranteed

Examples outside the implemented patterns include arbitrary passwords,
private keys in unrecognized formats, most cloud-provider key families,
unstructured health/financial/identity data, non-US national identifiers,
names and addresses, secrets encoded or obfuscated by the caller, and
sensitive values split across unsupported structural fields. Pattern matches
can also have false positives or false negatives.

Validate the actual request/response format and tenant policy with
representative data before relying on redaction. Do not send real customer
secrets in tests or public issue reports. For the broader product boundaries,
see the root [limitations](../../LIMITATIONS.md).
