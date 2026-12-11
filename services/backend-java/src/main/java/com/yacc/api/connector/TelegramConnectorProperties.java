package com.yacc.api.connector;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Telegram connector env-bound policy (ARCH-004 §4; MIG-060). Credentials
 * are deliberately NOT properties — the bot token resolves DB-first through
 * {@link TelegramCredentialsResolver} (encrypted at rest, ADR-027).
 *
 * @param baseUrl Bot API base URL (default {@code https://api.telegram.org}).
 *                Env {@code YACC_CONNECTOR_TELEGRAM_BASE_URL}.
 * @param pollTimeoutSeconds long-poll {@code timeout} for {@code getUpdates}
 *                           (baseline 30). Env
 *                           {@code YACC_CONNECTOR_TELEGRAM_POLL_TIMEOUT_SECONDS}.
 * @param pollIdleDelayMs delay after a successful poll before the next cycle
 *                        (baseline 1000). Env
 *                        {@code YACC_CONNECTOR_TELEGRAM_POLL_IDLE_DELAY_MS}.
 * @param pollErrorBaseDelayMs exponential backoff base on poll errors
 *                             (baseline 1000). Env
 *                             {@code YACC_CONNECTOR_TELEGRAM_POLL_ERROR_BASE_DELAY_MS}.
 * @param pollErrorMaxDelayMs backoff cap on poll errors (baseline 60000).
 *                            Env
 *                            {@code YACC_CONNECTOR_TELEGRAM_POLL_ERROR_MAX_DELAY_MS}.
 * @param pollingEnabled      when {@code false}, skips the getUpdates loop
 *                            (test/parity tooling only). Env
 *                            {@code YACC_CONNECTOR_TELEGRAM_POLLING_ENABLED}.
 */
@ConfigurationProperties(prefix = "yacc.connector.telegram")
public record TelegramConnectorProperties(String baseUrl, Integer pollTimeoutSeconds,
        Long pollIdleDelayMs, Long pollErrorBaseDelayMs, Long pollErrorMaxDelayMs,
        Boolean pollingEnabled) {

    /** Baseline Bot API origin parity. */
    public static final String DEFAULT_BASE_URL = "https://api.telegram.org";

    /** Baseline getUpdates long-poll timeout parity. */
    public static final int DEFAULT_POLL_TIMEOUT_SECONDS = 30;

    /** Baseline inter-poll idle delay parity (Node {@code setTimeout} 1s). */
    public static final long DEFAULT_POLL_IDLE_DELAY_MS = 1_000;

    /** Baseline poll-error backoff base parity. */
    public static final long DEFAULT_POLL_ERROR_BASE_DELAY_MS = 1_000;

    /** Baseline poll-error backoff cap parity. */
    public static final long DEFAULT_POLL_ERROR_MAX_DELAY_MS = 60_000;

    public TelegramConnectorProperties {
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = DEFAULT_BASE_URL;
        }
        if (pollTimeoutSeconds == null || pollTimeoutSeconds <= 0) {
            pollTimeoutSeconds = DEFAULT_POLL_TIMEOUT_SECONDS;
        }
        if (pollIdleDelayMs == null || pollIdleDelayMs < 0) {
            pollIdleDelayMs = DEFAULT_POLL_IDLE_DELAY_MS;
        }
        if (pollErrorBaseDelayMs == null || pollErrorBaseDelayMs <= 0) {
            pollErrorBaseDelayMs = DEFAULT_POLL_ERROR_BASE_DELAY_MS;
        }
        if (pollErrorMaxDelayMs == null || pollErrorMaxDelayMs < pollErrorBaseDelayMs) {
            pollErrorMaxDelayMs = DEFAULT_POLL_ERROR_MAX_DELAY_MS;
        }
        if (pollingEnabled == null) {
            pollingEnabled = true;
        }
    }

    /** Connector tests: default base URL with polling disabled. */
    static TelegramConnectorProperties testDefaults() {
        return new TelegramConnectorProperties(DEFAULT_BASE_URL, null, null, null, null, false);
    }

    /** Fast-poll settings for poller behavior tests (polling enabled). */
    static TelegramConnectorProperties fastPollingTestProperties() {
        return new TelegramConnectorProperties(
                DEFAULT_BASE_URL, DEFAULT_POLL_TIMEOUT_SECONDS, 10L, 10L, 100L, true);
    }
}