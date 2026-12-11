package com.yacc.api.connector;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Bot API {@code getUpdates} long-poll loop (SPEC-004 SHIP-002 / Node
 * {@code pollForUpdates} parity). Runs on a single daemon thread, advances
 * the {@code update_id} offset for every returned update (even when
 * {@link TelegramConnector#acceptUpdate} drops non-text payloads), backs
 * off on errors without stopping the JVM, and halts when the host reports
 * polling is no longer allowed.
 */
final class TelegramGetUpdatesPoller {

    private static final Logger log = LoggerFactory.getLogger(TelegramGetUpdatesPoller.class);

  /**
   * Result of one {@code getUpdates} Bot API call — transport mapping stays
   * on the host; the poller only interprets {@code ok} / {@code result}.
   */
  record PollBatch(boolean ok, JsonNode updates, ConnectorErrorCode failureCode,
          String description) {
  }

  @FunctionalInterface
  interface PollTransport {
    PollBatch poll(long offset, int timeoutSeconds);
  }

  private final TelegramConnectorProperties properties;
  private final BooleanSupplier pollingAllowed;
  private final LongSupplier offsetBase;
  private final LongConsumer offsetAdvance;
  private final PollTransport transport;
  private final Consumer<String> updateDelivery;
  private final PollErrorHandler errorHandler;

  private final ScheduledExecutorService scheduler;
  private final boolean ownsScheduler;

  private volatile ScheduledFuture<?> pendingCycle;
  private final AtomicInteger consecutiveFailures = new AtomicInteger();

  TelegramGetUpdatesPoller(TelegramConnectorProperties properties, BooleanSupplier pollingAllowed,
          LongSupplier offsetBase, LongConsumer offsetAdvance, PollTransport transport,
          Consumer<String> updateDelivery, PollErrorHandler errorHandler) {
    this(properties, pollingAllowed, offsetBase, offsetAdvance, transport, updateDelivery,
        errorHandler, null);
  }

  /**
   * @param scheduler when non-null, used for scheduling (tests); otherwise a
   *                    dedicated daemon executor is created
   */
  TelegramGetUpdatesPoller(TelegramConnectorProperties properties, BooleanSupplier pollingAllowed,
          LongSupplier offsetBase, LongConsumer offsetAdvance, PollTransport transport,
          Consumer<String> updateDelivery, PollErrorHandler errorHandler,
          ScheduledExecutorService scheduler) {
    this.properties = properties;
    this.pollingAllowed = pollingAllowed;
    this.offsetBase = offsetBase;
    this.offsetAdvance = offsetAdvance;
    this.transport = transport;
    this.updateDelivery = updateDelivery;
    this.errorHandler = errorHandler;
    if (scheduler != null) {
      this.scheduler = scheduler;
      this.ownsScheduler = false;
    } else {
      this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "telegram-getUpdates");
        thread.setDaemon(true);
        return thread;
      });
      this.ownsScheduler = true;
    }
  }

  void start() {
    consecutiveFailures.set(0);
    scheduleNext(0);
  }

  void stop() {
    ScheduledFuture<?> pending = pendingCycle;
    pendingCycle = null;
    if (pending != null) {
      pending.cancel(false);
    }
  }

  void shutdown() {
    stop();
    if (ownsScheduler) {
      scheduler.shutdownNow();
    }
  }

  private void scheduleNext(long delayMs) {
    if (!pollingAllowed.getAsBoolean()) {
      return;
    }
    ScheduledFuture<?> pending = pendingCycle;
    if (pending != null) {
      pending.cancel(false);
    }
    pendingCycle = scheduler.schedule(this::runCycle, delayMs, TimeUnit.MILLISECONDS);
  }

  private void runCycle() {
    pendingCycle = null;
    if (!pollingAllowed.getAsBoolean()) {
      return;
    }
    long offset = offsetBase.getAsLong() + 1;
    try {
      PollBatch batch = transport.poll(offset, properties.pollTimeoutSeconds());
      if (!batch.ok()) {
        int attempt = consecutiveFailures.incrementAndGet();
        ConnectorErrorCode code = batch.failureCode() == null
                ? ConnectorErrorCode.UNKNOWN_ERROR
                : batch.failureCode();
        boolean continuePolling = errorHandler.onPollError(code, batch.description(), attempt);
        if (!continuePolling) {
          return;
        }
        scheduleNext(IrcConnectorProperties.backoffDelayMs(attempt,
                properties.pollErrorBaseDelayMs(), properties.pollErrorMaxDelayMs()));
        return;
      }
      consecutiveFailures.set(0);
      dispatchUpdates(batch.updates());
      scheduleNext(properties.pollIdleDelayMs());
    } catch (RuntimeException failure) {
      int attempt = consecutiveFailures.incrementAndGet();
      log.warn("Telegram getUpdates cycle failed (attempt {}): {}", attempt,
              failure.getClass().getSimpleName());
      boolean continuePolling = errorHandler.onPollError(ConnectorErrorCode.UNKNOWN_ERROR,
              failure.getClass().getSimpleName(), attempt);
      if (continuePolling) {
        scheduleNext(IrcConnectorProperties.backoffDelayMs(attempt,
                properties.pollErrorBaseDelayMs(), properties.pollErrorMaxDelayMs()));
      }
    }
  }

  private void dispatchUpdates(JsonNode updatesNode) {
    if (updatesNode == null || !updatesNode.isArray()) {
      return;
    }
    for (JsonNode update : updatesNode) {
      if (!update.has("update_id") || !update.get("update_id").canConvertToLong()) {
        continue;
      }
      long updateId = update.get("update_id").asLong();
      offsetAdvance.accept(updateId);
      try {
        updateDelivery.accept(update.toString());
      } catch (RuntimeException deliveryFailure) {
        log.warn("Telegram update {} dropped after intake failure: {}", updateId,
                deliveryFailure.getClass().getSimpleName());
      }
    }
  }

  @FunctionalInterface
  interface PollErrorHandler {
    /**
     * @return {@code true} to schedule another poll after backoff;
     *         {@code false} to stop the loop (e.g. invalid credentials)
     */
    boolean onPollError(ConnectorErrorCode code, String message, int consecutiveAttempt);
  }
}