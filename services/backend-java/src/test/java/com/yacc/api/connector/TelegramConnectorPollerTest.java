package com.yacc.api.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * SPEC-004 SHIP-002: {@code getUpdates} long-poll loop → {@link
 * TelegramConnector#acceptUpdate} path (MockRestServiceServer; no live Bot
 * API).
 */
class TelegramConnectorPollerTest {

    private static final String VALID_TOKEN = "123456789:ABCdefGHIjklMNOpqrSTUvwxy0123456789";
    private static final String BASE_URL = "https://api.telegram.org";
    private static final String GET_ME_OK = """
            {"ok":true,"result":{"id":42,"is_bot":true,"username":"yacc_bot"}}""";
    private static final String GET_UPDATES_EMPTY = """
            {"ok":true,"result":[]}""";
    private static final String GET_UPDATES_TEXT = """
            {"ok":true,"result":[{"update_id":7,"message":{"message_id":10,
            "from":{"id":501,"username":"adaops"},"chat":{"id":12345},
            "date":1729161000,"text":"desk inbound"}}]}""";

    private RestClient.Builder restClientBuilder;
    private MockRestServiceServer server;
    private TelegramCredentialsResolver credentials;
    private ConnectorErrorHook errorHook;
    private ConnectorStatusListener statusListener;
    private ScheduledExecutorService pollExecutor;
    private final List<TelegramInboundMessage> inbound = new ArrayList<>();

    private TelegramConnector connector;

    @BeforeEach
    void setUp() {
        inbound.clear();
        restClientBuilder = RestClient.builder();
        server = MockRestServiceServer.bindTo(restClientBuilder).build();
        credentials = mock(TelegramCredentialsResolver.class);
        errorHook = mock(ConnectorErrorHook.class);
        statusListener = mock(ConnectorStatusListener.class);
        pollExecutor = Executors.newSingleThreadScheduledExecutor();
        connector = newConnector(inbound::add);
    }

    @AfterEach
    void tearDown() {
        connector.shutdown();
        pollExecutor.shutdownNow();
    }

    @Test
    void connectStartsGetUpdatesAndDeliversTextToTheReceiver() throws Exception {
        when(credentials.resolve()).thenReturn(Optional.of(
                new TelegramCredentials(VALID_TOKEN, "yacc_bot")));
        CountDownLatch delivered = new CountDownLatch(1);
        connector = newConnector(message -> {
            inbound.add(message);
            delivered.countDown();
        });
        expectGetMe();
        server.expect(requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getUpdates"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.offset").value(1))
                .andExpect(jsonPath("$.timeout").value(30))
                .andExpect(jsonPath("$.allowed_updates[0]").value("message"))
                .andRespond(withSuccess(GET_UPDATES_TEXT, MediaType.APPLICATION_JSON));

        connector.connect();

        assertThat(delivered.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(inbound).hasSize(1);
        assertThat(inbound.get(0).body()).isEqualTo("desk inbound");
        assertThat(inbound.get(0).externalThreadId()).isEqualTo("12345");
        verify(errorHook, never()).onAdapterError(any());
        connector.disconnect();
    }

    @Test
    void subsequentPollAdvancesTheUpdateOffset() throws Exception {
        when(credentials.resolve()).thenReturn(Optional.of(
                new TelegramCredentials(VALID_TOKEN, "yacc_bot")));
        connector = newConnector(inbound::add, TelegramConnectorProperties.fastPollingTestProperties());
        expectGetMe();
        CountDownLatch secondPoll = new CountDownLatch(1);
        server.expect(requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getUpdates"))
                .andExpect(jsonPath("$.offset").value(1))
                .andRespond(withSuccess(GET_UPDATES_TEXT, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getUpdates"))
                .andExpect(jsonPath("$.offset").value(8))
                .andRespond(request -> {
                    secondPoll.countDown();
                    return withSuccess(GET_UPDATES_EMPTY, MediaType.APPLICATION_JSON)
                            .createResponse(request);
                });

        connector.connect();
        assertThat(secondPoll.await(3, TimeUnit.SECONDS)).isTrue();
        connector.disconnect();
        server.verify();
    }

    @Test
    void disconnectStopsSchedulingFurtherGetUpdates() throws Exception {
        when(credentials.resolve()).thenReturn(Optional.of(
                new TelegramCredentials(VALID_TOKEN, "yacc_bot")));
        TelegramConnectorProperties slowFollowup = new TelegramConnectorProperties(
                TelegramConnectorProperties.DEFAULT_BASE_URL, 30, 60_000L, 10L, 100L, true);
        connector = newConnector(inbound::add, slowFollowup);
        expectGetMe();
        server.expect(ExpectedCount.once(),
                requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getUpdates"))
                .andRespond(withSuccess(GET_UPDATES_EMPTY, MediaType.APPLICATION_JSON));

        connector.connect();
        Thread.sleep(80);
        connector.disconnect();
        Thread.sleep(80);
        server.verify();
    }

    @Test
    void pollApiErrorsSurfaceThroughTheHookBackoffWithoutStoppingTheProcess() throws Exception {
        when(credentials.resolve()).thenReturn(Optional.of(
                new TelegramCredentials(VALID_TOKEN, "yacc_bot")));
        expectGetMe();
        server.expect(ExpectedCount.manyTimes(),
                requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getUpdates"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        connector.connect();
        Thread.sleep(80);
        assertThat(connector.status()).isEqualTo(ConnectorStatus.CONNECTED);

        ArgumentCaptor<ConnectorAdapterError> captor =
                ArgumentCaptor.forClass(ConnectorAdapterError.class);
        verify(errorHook, atLeastOnce()).onAdapterError(captor.capture());
        assertThat(captor.getValue().operation()).isEqualTo("getUpdates");
        connector.disconnect();
    }

    @Test
    void invalidCredentialsOnPollStopTheLoopAndSetErrorStatus() throws Exception {
        when(credentials.resolve()).thenReturn(Optional.of(
                new TelegramCredentials(VALID_TOKEN, "yacc_bot")));
        expectGetMe();
        server.expect(requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getUpdates"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        connector.connect();
        Thread.sleep(80);
        assertThat(connector.status()).isEqualTo(ConnectorStatus.ERROR);
        verify(statusListener).onStatusChange(TelegramConnector.PLATFORM, ConnectorStatus.ERROR);
        ConnectorAdapterError error = captorSingleError();
        assertThat(error.code()).isEqualTo(ConnectorErrorCode.INVALID_CREDENTIALS);
        server.verify();
    }

    private TelegramConnector newConnector(TelegramUpdateReceiver receiver) {
        return newConnector(receiver, TelegramConnectorProperties.fastPollingTestProperties());
    }

    private TelegramConnector newConnector(TelegramUpdateReceiver receiver,
            TelegramConnectorProperties properties) {
        return new TelegramConnector(restClientBuilder, properties, credentials, errorHook,
                receiver, statusListener, new ObjectMapper(), pollExecutor);
    }

    private void expectGetMe() {
        server.expect(requestTo(BASE_URL + "/bot" + VALID_TOKEN + "/getMe"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(GET_ME_OK, MediaType.APPLICATION_JSON));
    }

    private ConnectorAdapterError captorSingleError() {
        ArgumentCaptor<ConnectorAdapterError> captor =
                ArgumentCaptor.forClass(ConnectorAdapterError.class);
        verify(errorHook).onAdapterError(captor.capture());
        return captor.getValue();
    }
}