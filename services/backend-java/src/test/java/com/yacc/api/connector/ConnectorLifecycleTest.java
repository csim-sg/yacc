package com.yacc.api.connector;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SHIP-001 connector startup lifecycle: configured platforms connect;
 * missing credentials skip without throwing.
 */
class ConnectorLifecycleTest {

    private TelegramConnector telegram;
    private IrcConnector irc;
    private TelegramCredentialsResolver telegramCredentials;
    private IrcConnectionConfigResolver ircConfig;
    private ConnectorLifecycle lifecycle;

    @BeforeEach
    void setUp() {
        telegram = mock(TelegramConnector.class);
        irc = mock(IrcConnector.class);
        telegramCredentials = mock(TelegramCredentialsResolver.class);
        ircConfig = mock(IrcConnectionConfigResolver.class);
        lifecycle = new ConnectorLifecycle(telegram, irc, telegramCredentials, ircConfig);
    }

    @Test
    void connectOnApplicationReadySkipsWhenNeitherPlatformIsConfigured() {
        when(telegramCredentials.resolve()).thenReturn(Optional.empty());
        when(ircConfig.resolve()).thenReturn(Optional.empty());

        lifecycle.connectOnApplicationReady();

        verify(telegram, never()).connect();
        verify(irc, never()).connect();
    }

    @Test
    void connectOnApplicationReadyInvokesConnectWhenCredentialsExist() {
        when(telegramCredentials.resolve()).thenReturn(Optional.of(
                new TelegramCredentials("123456789:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "bot")));
        when(ircConfig.resolve()).thenReturn(Optional.of(
                new IrcConnectionConfig("irc.example", 6667, "nick", null,
                        java.util.List.of("#chan"), null)));

        lifecycle.connectOnApplicationReady();

        verify(telegram).connect();
        verify(irc).connect();
    }

    @Test
    void connectOnApplicationReadySurvivesConnectorFailure() {
        when(telegramCredentials.resolve()).thenReturn(Optional.empty());
        when(ircConfig.resolve()).thenReturn(Optional.of(
                new IrcConnectionConfig("irc.example", 6667, "nick", null,
                        java.util.List.of("#chan"), null)));
        ConnectorAdapterError error = new ConnectorAdapterError("irc", "connect",
                ConnectorErrorCode.NETWORK_ERROR, "down", true, LocalDateTime.now());
        org.mockito.Mockito.doThrow(new ConnectorException(error)).when(irc).connect();

        lifecycle.connectOnApplicationReady();

        verify(irc).connect();
    }
}