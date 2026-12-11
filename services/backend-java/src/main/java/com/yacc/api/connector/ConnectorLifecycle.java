package com.yacc.api.connector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Best-effort connector startup (SPEC-004 SHIP-001; POC
 * {@code integrations-runtime.service.ts} connect-on-start parity). Runs
 * after the context (and Flyway) is ready: invokes {@link PlatformConnector#connect()}
 * for Telegram and IRC when DB-first credentials resolve; isolated failures
 * never block JVM boot.
 */
@Component
public class ConnectorLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ConnectorLifecycle.class);

    private final TelegramConnector telegram;
    private final IrcConnector irc;
    private final TelegramCredentialsResolver telegramCredentials;
    private final IrcConnectionConfigResolver ircConfig;

    public ConnectorLifecycle(TelegramConnector telegram, IrcConnector irc,
            TelegramCredentialsResolver telegramCredentials,
            IrcConnectionConfigResolver ircConfig) {
        this.telegram = telegram;
        this.irc = irc;
        this.telegramCredentials = telegramCredentials;
        this.ircConfig = ircConfig;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void connectOnApplicationReady() {
        log.info("Connector lifecycle: startup connect pass beginning");
        attemptStartupConnect(TelegramConnector.PLATFORM, telegram,
                telegramCredentials.resolve().isPresent());
        attemptStartupConnect(IrcConnector.PLATFORM, irc, ircConfig.resolve().isPresent());
        log.info("Connector lifecycle: startup connect pass complete");
    }

    private void attemptStartupConnect(String platform, PlatformConnector connector,
            boolean configured) {
        if (!configured) {
            log.info("Connector startup skipped (platform={}, reason=not_configured)", platform);
            return;
        }
        try {
            connector.connect();
            log.info("Connector startup connect invoked (platform={})", platform);
        } catch (ConnectorException failure) {
            log.warn("Connector startup connect failed (platform={}, will not block boot): {}",
                    platform, failure.getError().message());
        } catch (RuntimeException failure) {
            log.error("Connector startup connect failed unexpectedly (platform={}): {}", platform,
                    failure.toString());
        }
    }
}