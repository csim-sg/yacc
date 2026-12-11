package com.yacc.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yacc.api.connector.ConnectorAdapterError;
import com.yacc.api.connector.ConnectorErrorCode;
import com.yacc.api.connector.ConnectorException;
import com.yacc.api.connector.IrcConnector;
import com.yacc.repository.IntegrationConfigRepository;
import com.yacc.service.EncryptionService;

/**
 * SHIP-001: admin/manual IRC connect invokes {@link IrcConnector#connect()}.
 */
@ExtendWith(MockitoExtension.class)
class IrcConfigServiceConnectTest {

    @Mock
    private IntegrationConfigRepository configs;
    @Mock
    private EncryptionService encryption;
    @Mock
    private IrcConnectionState connectionState;
    @Mock
    private IrcConnector ircConnector;
    @Mock
    private ObjectMapper mapper;

    @InjectMocks
    private IrcConfigService service;

    @Test
    void connectReturnsEmptyWhenUnconfigured() {
        when(configs.findByPlatform("irc")).thenReturn(Optional.empty());

        assertThat(service.connect()).isEmpty();
    }

    @Test
    void connectInvokesIrcConnectorWhenConfigExists() {
        var entity = new com.yacc.entity.IntegrationConfig("irc", "irc.host", 6667, "bot", "[]");
        entity.setHasPassword(false);
        when(configs.findByPlatform("irc")).thenReturn(Optional.of(entity));
        when(connectionState.snapshot()).thenReturn(
                new IrcConnectionStatus("retrying", 1, null, "down", null));

        Optional<IrcConnectionStatus> result = service.connect();

        verify(connectionState).setManualRetrying();
        verify(ircConnector).connect();
        assertThat(result).isPresent();
        assertThat(result.get().status()).isEqualTo("retrying");
    }

    @Test
    void connectSurfacesStatusWhenConnectorThrows() {
        var entity = new com.yacc.entity.IntegrationConfig("irc", "irc.host", 6667, "bot", "[]");
        entity.setHasPassword(false);
        when(configs.findByPlatform("irc")).thenReturn(Optional.of(entity));
        ConnectorAdapterError error = new ConnectorAdapterError("irc", "connect",
                ConnectorErrorCode.NETWORK_ERROR, "down", true, LocalDateTime.now());
        org.mockito.Mockito.doThrow(new ConnectorException(error)).when(ircConnector).connect();
        when(connectionState.snapshot()).thenReturn(
                new IrcConnectionStatus("retrying", 1, null, "down", null));

        Optional<IrcConnectionStatus> result = service.connect();

        verify(ircConnector).connect();
        assertThat(result).isPresent();
    }
}