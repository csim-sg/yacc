package com.yacc.api.integration;

import com.yacc.service.EncryptionService;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yacc.api.connector.ConnectorException;
import com.yacc.api.connector.IrcConnector;
import com.yacc.common.controller.IntegrationApiException;
import com.yacc.common.model.IntegrationErrorResponse;
import com.yacc.api.integration.IrcConfigResponse;
import com.yacc.api.integration.IrcConfigRequest;
import com.yacc.api.integration.IrcTestRequest;
import com.yacc.api.integration.IrcTestResult;
import com.yacc.entity.IntegrationConfig;
import com.yacc.api.integration.StoredConfig;
import com.yacc.repository.IntegrationConfigRepository;

/**
 * IRC configuration + connection lifecycle (ledger rows
 * REST-IRCCONN-001..004; POC {@code ircConfig.service} +
 * {@code ircIntegration.service} parity): encrypted config persistence
 * (AES-256-GCM, ADR-027), DB-first config resolution (the env fallback is
 * owned by the MIG-061 connector configuration), body-first side-effect-free
 * connection tests with a hard 10s timeout, and the manual-connect state
 * reset.
 */
@Service
public class IrcConfigService {

    private static final Logger log = LoggerFactory.getLogger(IrcConfigService.class);

    /** Hard test timeout (frozen ledger parity: 10s). */
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    private final IntegrationConfigRepository configs;
    private final EncryptionService encryption;
    private final IrcConnectionState connectionState;
    private final IrcConnector ircConnector;
    private final ObjectMapper mapper;

    public IrcConfigService(IntegrationConfigRepository configs, EncryptionService encryption,
            IrcConnectionState connectionState, @Lazy IrcConnector ircConnector,
            ObjectMapper mapper) {
        this.configs = configs;
        this.encryption = encryption;
        this.connectionState = connectionState;
        this.ircConnector = ircConnector;
        this.mapper = mapper;
    }

    /** Upserts the IRC config, encrypting the optional password at rest. */
    @Transactional
    public IrcConfigResponse saveConfig(String updatedById, IrcConfigRequest request) {
        List<String> channels = request.channels().stream()
                .map(channel -> channel.toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        IntegrationConfig config = configs.findByPlatform("irc")
                .orElseGet(() -> new IntegrationConfig("irc", request.server(), request.port(),
                        request.username(), "[]"));
        config.setServer(request.server());
        config.setPort(request.port());
        config.setUsername(request.username());
        config.setChannels(toJson(channels));
        config.setUpdatedById(updatedById);
        if (request.password() != null && !request.password().isBlank()) {
            // EncryptionService is fail-closed at construction (ADR-027): the
            // bean only exists with a valid master key, so encryption is
            // always available here.
            config.setPasswordEncrypted(encryption.encrypt(request.password()));
            config.setHasPassword(true);
            config.setPasswordUpdatedAt(LocalDateTime.now());
        }
        config.setUpdatedAt(LocalDateTime.now());
        IntegrationConfig saved = configs.save(config);
        return new IrcConfigResponse(saved.getServer(), saved.getPort(), saved.getUsername(),
                channels, saved.isHasPassword(), saved.getUpdatedAt());
    }

    /** Stored IRC config (DB-first), or empty when unconfigured. */
    @Transactional(readOnly = true)
    public Optional<StoredConfig> storedConfig() {
        return configs.findByPlatform("irc").map(config -> new StoredConfig(
                config.getServer(), config.getPort(), config.getUsername(),
                config.isHasPassword() && config.getPasswordEncrypted() != null
                        ? encryption.decrypt(config.getPasswordEncrypted()) : null,
                fromJson(config.getChannels()), "db"));
    }

    /**
     * Manual connect: requires stored config, resets state, and invokes
     * {@link IrcConnector#connect()} (baseline production connect parity).
     */
    @Transactional
    public Optional<IrcConnectionStatus> connect() {
        Optional<StoredConfig> config = storedConfig();
        if (config.isEmpty()) {
            return Optional.empty();
        }
        connectionState.setManualRetrying();
        try {
            ircConnector.connect();
        } catch (ConnectorException failure) {
            log.warn("IRC connect request failed (connector will retry): {}",
                    failure.getError().message());
        }
        return Optional.of(connectionState.snapshot());
    }

    /**
     * Body-first, side-effect-free connection test (hard 10s timeout).
     * The controller validates an optional body against the frozen
     * {@code IrcConfigBody} schema (bean validation); a present body is
     * therefore always complete here. No body falls back to the stored
     * config (409 when none).
     */
    @Transactional(readOnly = true)
    public IrcTestResult test(IrcTestRequest request) {
        StoredConfig config;
        if (request != null) {
            config = new StoredConfig(request.server(), request.port(), request.username(),
                    request.password(), List.of(), "body");
        } else {
            config = storedConfig().orElseThrow(() ->
                    new IntegrationApiException(IntegrationErrorResponse.IRC_NOT_CONFIGURED, 409,
                            "IRC is not configured. Save configuration first."));
        }
        long startedAt = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(config.server(), config.port()),
                    (int) TEST_TIMEOUT.toMillis());
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            return new IrcTestResult(true, "Connected to " + config.server() + ":" + config.port()
                    + " in " + elapsedMs + "ms", config.source());
        } catch (IOException failure) {
            throw new IntegrationApiException(IntegrationErrorResponse.INTERNAL_ERROR, 500,
                    "Connection test failed");
        }
    }

    /** Connection status (works unconfigured; never exposes secrets). */
    public com.yacc.api.integration.IrcConnectionStatus status() {
        return connectionState.snapshot();
    }

    private String toJson(List<String> channels) {
        try {
            return mapper.writeValueAsString(channels);
        } catch (IOException ignored) {
            return "[]";
        }
    }

    private List<String> fromJson(String json) {
        if (json == null) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (IOException ignored) {
            return List.of();
        }
    }
}
