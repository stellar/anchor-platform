package org.stellar.anchor.platform.observer.stellar;

import static org.stellar.anchor.api.platform.HealthCheckStatus.*;
import static org.stellar.anchor.api.platform.HealthCheckStatus.RED;
import static org.stellar.anchor.healthcheck.HealthCheckable.Tags.ALL;
import static org.stellar.anchor.healthcheck.HealthCheckable.Tags.EVENT;
import static org.stellar.anchor.platform.observer.stellar.AbstractPaymentObserver.ObserverStatus.*;
import static org.stellar.anchor.util.Log.*;
import static org.stellar.anchor.util.Log.warnF;
import static org.stellar.anchor.util.ReflectionUtil.getField;
import static org.stellar.anchor.util.StringHelper.isEmpty;
import static org.stellar.sdk.responses.operations.InvokeHostFunctionOperationResponse.*;

import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.transaction.TransactionException;
import org.stellar.anchor.api.exception.EventPublishException;
import org.stellar.anchor.api.exception.LedgerDecodeException;
import org.stellar.anchor.api.exception.LedgerException;
import org.stellar.anchor.api.platform.HealthCheckResult;
import org.stellar.anchor.api.platform.HealthCheckStatus;
import org.stellar.anchor.ledger.Horizon;
import org.stellar.anchor.ledger.LedgerTransaction;
import org.stellar.anchor.ledger.LedgerTransaction.LedgerOperation;
import org.stellar.anchor.ledger.PaymentTransferEvent;
import org.stellar.anchor.platform.config.PaymentObserverConfig.StellarPaymentObserverConfig;
import org.stellar.anchor.platform.observer.PaymentListener;
import org.stellar.anchor.platform.service.AnchorMetrics;
import org.stellar.anchor.util.AssetHelper;
import org.stellar.anchor.util.Log;
import org.stellar.sdk.MuxedAccount;
import org.stellar.sdk.TOID;
import org.stellar.sdk.exception.NetworkException;
import org.stellar.sdk.requests.EventListener;
import org.stellar.sdk.requests.PaymentsRequestBuilder;
import org.stellar.sdk.requests.RequestBuilder;
import org.stellar.sdk.requests.SSEStream;
import org.stellar.sdk.responses.Page;
import org.stellar.sdk.responses.operations.InvokeHostFunctionOperationResponse;
import org.stellar.sdk.responses.operations.OperationResponse;
import org.stellar.sdk.responses.operations.PathPaymentBaseOperationResponse;
import org.stellar.sdk.responses.operations.PaymentOperationResponse;

public class HorizonPaymentObserver extends AbstractPaymentObserver {

  private static final int MAX_RESULTS = 200;

  /** The minimum number of results the Stellar Blockchain can return. */
  private static final int MIN_RESULTS = 1;

  /** Horizon cursor value that streams from the current tip of the ledger. */
  static final String NOW_CURSOR = "now";

  final Horizon horizon;
  SSEStream<OperationResponse> stream;

  public HorizonPaymentObserver(
      Horizon horizon,
      StellarPaymentObserverConfig config,
      List<PaymentListener> paymentListeners,
      PaymentObservingAccountsManager paymentObservingAccountsManager,
      StellarPaymentStreamerCursorStore paymentStreamerCursorStore) {
    super(config, paymentListeners, paymentObservingAccountsManager, paymentStreamerCursorStore);
    this.horizon = horizon;
  }

  /** Start the observer. */
  @Override
  void startInternal() {
    infoF("Starting the SSEStream");
    startStream();
  }

  /** Graceful shut down the observer */
  @Override
  void shutdownInternal() {
    infoF("Shutting down the SSEStream");
    stopStream();
  }

  void startStream() {
    this.stream = startSSEStream();
  }

  SSEStream<OperationResponse> startSSEStream() {
    String latestCursor = fetchStreamingCursor();
    infoF("SSEStream cursor={}", latestCursor);

    PaymentsRequestBuilder paymentsRequest =
        horizon
            .getServer()
            .payments()
            .cursor(latestCursor)
            .order(RequestBuilder.Order.ASC)
            .limit(MAX_RESULTS);
    // The transaction is deliberately not joined (no includeTransactions(true)): Horizon would
    // attach the whole transaction, with its meta, to every payment of the network, and the SDK
    // reads an event whole. A transaction is fetched only for a payment that names an observed
    // account. See HackerOne #4247486.
    return paymentsRequest.stream(
        new EventListener<>() {
          @Override
          public void onEvent(OperationResponse operationResponse) {
            onStreamEvent(operationResponse);
          }

          @Override
          public void onFailure(Optional<Throwable> error, Optional<Integer> responseCode) {
            handleFailure(error.orElse(null));
          }
        });
  }

  void onStreamEvent(OperationResponse operationResponse) {
    if (isHealthy()) {
      traceF("Received operation {}", operationResponse.getId());
      // clear stream timeout/reconnect status
      lastActivityTime = Instant.now();
      silenceTimeoutCount = 0;
      streamBackoffTimer.reset();
      try {
        // An operation id is a TOID: its high 32 bits are the ledger sequence (SEP-35).
        long ledger = TOID.fromInt64(operationResponse.getId()).getLedgerSequence();
        metricLatestBlockRead.set(ledger);
        processOperation(operationResponse);
        metricLatestBlockProcessed.set(ledger);
      } catch (TransactionException ex) {
        errorEx("Error handling events", ex);
        setStatus(DATABASE_ERROR);
      }
    } else {
      warnF("Observer is not healthy. Ignore event {}", operationResponse.getId());
    }
  }

  void handleFailure(Throwable error) {
    // The SSEStreamer has internal errors. We will give up and let the container
    // manager to restart.
    errorEx("stellar payment observer stream error: ", error);
    // Mark the observer unhealthy
    setStatus(STREAM_ERROR);
  }

  void stopStream() {
    if (this.stream != null) {
      info("Stopping the stream");
      this.stream.close();
      this.stream = null;
    }
  }

  /**
   * fetchStreamingCursor will gather a starting cursor for the streamer. If there is a cursor
   * already stored in the database, that value will be returned. Otherwise, this method will fetch
   * the most recent cursor from the Network and use that as a starting point.
   *
   * @return the starting point to start streaming from. Never null.
   * @throws NetworkException if the latest cursor cannot be fetched from the network.
   */
  String fetchStreamingCursor() {
    // Use database value, if any.
    String strLastStored = loadHorizonCursor();
    String strLatestFromNetwork = fetchLatestCursorFromHorizon();
    Log.infoF("The latest cursor fetched from Stellar network is: {}", strLatestFromNetwork);
    if (isEmpty(strLastStored)) {
      info("No last stored cursor, so use the latest cursor");
      return strLatestFromNetwork;
    }
    if (NOW_CURSOR.equals(strLatestFromNetwork)) {
      info("The network has no payments, so stream from the tip");
      return NOW_CURSOR;
    }
    long lastStored = Long.parseLong(strLastStored);
    long latest = Long.parseLong(strLatestFromNetwork);
    if (lastStored >= latest) {
      infoF(
          "The last stored cursor is stale. This is probably because of a test network reset. Use the latest cursor: {}",
          strLatestFromNetwork);
      return String.valueOf(latest);
    }
    verifyCursorWithinRetention(lastStored);
    return strLastStored;
  }

  /**
   * Horizon silently moves an ascending query whose cursor is older than its retention window to
   * the oldest retained ledger, so the observer would skip every payment in between and persist the
   * advanced position. Reject such a cursor instead. The condition is Horizon's own definition of
   * "before history": {@code cursor <= toid(historyElderLedger, 0, 0)}.
   *
   * @throws IllegalStateException if the stored cursor is older than the retained history.
   * @throws NetworkException if the root resource cannot be fetched.
   */
  void verifyCursorWithinRetention(long storedCursor) {
    Long elderLedger;
    try {
      elderLedger = horizon.getServer().root().execute().getHistoryElderLedger();
    } catch (NetworkException e) {
      Log.errorEx("Error fetching the Horizon root resource.", e);
      throw e;
    }
    if (elderLedger == null) {
      warn(
          "The Horizon root resource has no history_elder_ledger. Cannot verify the stored cursor.");
      return;
    }
    if (storedCursor <= (elderLedger << 32)) {
      throw new IllegalStateException(
          String.format(
              "The stored cursor %d is older than the history retained by Horizon (elder ledger %d). "
                  + "Horizon would skip the payments in between. Reset the stored cursor and "
                  + "reprocess from a Horizon or history archive that still has them.",
              storedCursor, elderLedger));
    }
  }

  String fetchLatestCursorFromHorizon() {
    // Fetch the latest cursor from the stellar network
    Page<OperationResponse> pageOpResponse;
    try {
      infoF("Fetching the latest payments records. (limit={})", MIN_RESULTS);
      pageOpResponse =
          horizon
              .getServer()
              .payments()
              .order(RequestBuilder.Order.DESC)
              .limit(MIN_RESULTS)
              .execute();
    } catch (NetworkException e) {
      // Never fall back to a null cursor: the stream would start from the oldest ledger. The
      // exception sends the observer to STREAM_ERROR, where the status watcher retries.
      Log.errorEx("Error fetching the latest /payments result.", e);
      throw e;
    }

    if (pageOpResponse == null
        || pageOpResponse.getRecords() == null
        || pageOpResponse.getRecords().isEmpty()) {
      info("No payments found.");
      return NOW_CURSOR;
    }
    String token = pageOpResponse.getRecords().get(0).getPagingToken();
    infoF("The latest cursor fetched from Stellar network is: {}", token);
    return token;
  }

  void processOperation(OperationResponse operationResponse) {
    try {
      // The cursor moves only after every event of the operation was handled, so an IOException on
      // any of them holds it and the whole operation is delivered again.
      for (PaymentTransferEvent transferEvent : toPaymentTransferEvents(operationResponse)) {
        infoF("Processing payment transfer event: {}", transferEvent);
        handleEvent(transferEvent);
      }
      saveHorizonCursor(operationResponse.getPagingToken());
    } catch (EventPublishException ex) {
      // restart the observer from where it stopped, in case the queue fails to
      // publish the message.
      errorEx("Failed to send event to payment listeners.", ex);
      setStatus(PUBLISHER_ERROR);
    } catch (LedgerDecodeException dex) {
      errorEx(
          String.format(
              "Skipping operation %s of transaction %s: it cannot be decoded",
              operationResponse.getId(), operationResponse.getTransactionHash()),
          dex);
      Metrics.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_SKIPPED.toString()).increment();
      try {
        saveHorizonCursor(operationResponse.getPagingToken());
      } catch (TransactionException tex) {
        errorEx("Cannot save the cursor to database", tex);
        setStatus(DATABASE_ERROR);
      }
    } catch (TransactionException tex) {
      errorEx("Cannot save the cursor to database", tex);
      setStatus(DATABASE_ERROR);
    } catch (Throwable t) {
      errorEx("Something went wrong in the observer while sending the event", t);
      setStatus(PUBLISHER_ERROR);
    }
  }

  /**
   * Convert the operation to a PaymentTransferEvent.
   *
   * @param operation the Horizon operation to convert
   * @return the PaymentTransferEvent
   * @throws LedgerException if there is an error fetching the transaction
   */
  PaymentTransferEvent toPaymentTransferEvent(OperationResponse operation) throws LedgerException {
    if (operation instanceof PaymentOperationResponse paymentOp) {
      if (paymentObservingAccountsManager.lookupAndUpdate(paymentOp.getTo())
          || paymentObservingAccountsManager.lookupAndUpdate(paymentOp.getFrom())) {
        return PaymentTransferEvent.builder()
            .from(paymentOp.getFrom())
            .to(paymentOp.getTo())
            .sep11Asset(AssetHelper.getSep11AssetName(paymentOp.getAsset().toXdr()))
            .amount(AssetHelper.toXdrAmount(paymentOp.getAmount()).toBigInteger())
            .operationId(String.valueOf(operation.getId()))
            .txHash(paymentOp.getTransactionHash())
            .ledgerTransaction(requireLedgerTransaction(operation.getTransactionHash()))
            .build();
      } else {
        return null;
      }
    } else if (operation instanceof PathPaymentBaseOperationResponse pathPaymentOp) {
      if (paymentObservingAccountsManager.lookupAndUpdate(pathPaymentOp.getTo())
          || paymentObservingAccountsManager.lookupAndUpdate(pathPaymentOp.getFrom())) {
        return PaymentTransferEvent.builder()
            .from(pathPaymentOp.getFrom())
            .to(pathPaymentOp.getTo())
            .amount(AssetHelper.toXdrAmount(pathPaymentOp.getAmount()).toBigInteger())
            .sep11Asset(AssetHelper.getSep11AssetName(pathPaymentOp.getAsset().toXdr()))
            .operationId(String.valueOf(operation.getId()))
            .txHash(pathPaymentOp.getTransactionHash())
            .ledgerTransaction(requireLedgerTransaction(operation.getTransactionHash()))
            .build();
      } else {
        return null;
      }
    } else if (operation instanceof InvokeHostFunctionOperationResponse invokeOp) {
      List<PaymentTransferEvent> events = toContractTransferEvents(invokeOp);
      return events.isEmpty() ? null : events.get(0);
    }
    return null;
  }

  /**
   * Converts an operation into the payment transfer events it carries. A contract operation holds
   * one event per qualifying balance change, as the RPC observer emits; any other operation holds
   * at most one.
   */
  List<PaymentTransferEvent> toPaymentTransferEvents(OperationResponse operation)
      throws LedgerException {
    if (operation instanceof InvokeHostFunctionOperationResponse invokeOp) {
      return toContractTransferEvents(invokeOp);
    }
    PaymentTransferEvent event = toPaymentTransferEvent(operation);
    return event == null ? List.of() : List.of(event);
  }

  private List<PaymentTransferEvent> toContractTransferEvents(
      InvokeHostFunctionOperationResponse invokeOp) throws LedgerException {
    List<AssetContractBalanceChange> balanceChanges = invokeOp.getAssetBalanceChanges();
    if (balanceChanges == null) {
      return List.of();
    }
    List<PaymentTransferEvent> events = new ArrayList<>();
    LedgerTransaction ledgerTransaction = null;
    for (AssetContractBalanceChange assetBalanceChange : balanceChanges) {
      if (!"transfer".equals(assetBalanceChange.getType())
          || isEmpty(assetBalanceChange.getFrom())
          || isEmpty(assetBalanceChange.getTo())) {
        continue;
      }
      String lookupToAccount = assetBalanceChange.getTo();
      if (lookupToAccount.startsWith("M")) {
        lookupToAccount = new MuxedAccount(lookupToAccount).getAccountId();
      }
      if (!paymentObservingAccountsManager.lookupAndUpdate(assetBalanceChange.getFrom())
          && !paymentObservingAccountsManager.lookupAndUpdate(lookupToAccount)) {
        continue;
      }
      String operationId = String.valueOf(invokeOp.getId());
      if (ledgerTransaction == null) {
        // withInvokeHostFunctionOperation appends to the transaction it gets, so this operation
        // takes its own copy and leaves the cached one, shared with other operations, untouched.
        ledgerTransaction = copyOf(requireLedgerTransaction(invokeOp.getTransactionHash()));
      }
      events.add(
          PaymentTransferEvent.builder()
              .from(assetBalanceChange.getFrom())
              .to(toMuxedAddress(assetBalanceChange))
              .sep11Asset(AssetHelper.getSep11AssetName(assetBalanceChange.getAsset().toXdr()))
              .amount(AssetHelper.toXdrAmount(assetBalanceChange.getAmount()).toBigInteger())
              .txHash(invokeOp.getTransactionHash())
              .operationId(operationId)
              .ledgerTransaction(withInvokeHostFunctionOperation(ledgerTransaction, operationId))
              .build());
    }
    return events;
  }

  /**
   * The last transaction resolved from Horizon. The operations of one transaction arrive one after
   * another on the stream, so a single entry is enough to fetch and decode a transaction once, not
   * once per operation. Only the stream callback thread writes it; the volatile reference keeps a
   * reconnected stream safe.
   */
  private volatile ResolvedTransaction lastResolvedTransaction;

  /** Either the transaction of {@code hash} or the decode failure that fetching it ended in. */
  private record ResolvedTransaction(
      String hash, LedgerTransaction transaction, LedgerDecodeException decodeFailure) {}

  /**
   * Fetches the ledger transaction of an operation seen on the stream, once per transaction. It
   * exists, so a missing one means the queried Horizon replica is behind: throw so the cursor is
   * held and the operation is delivered again, instead of handing the listener an event it would
   * skip as handled.
   *
   * <p>A fetched transaction and a decode failure are remembered, as a ledger transaction never
   * changes. A missing transaction and any other failure are not, so the redelivery fetches again.
   * The returned transaction is shared between the operations of one transaction: read it, and copy
   * it before changing it.
   */
  private LedgerTransaction requireLedgerTransaction(String txHash) throws LedgerException {
    ResolvedTransaction resolved = lastResolvedTransaction;
    if (resolved != null && resolved.hash().equals(txHash)) {
      if (resolved.decodeFailure() != null) {
        throw resolved.decodeFailure();
      }
      return resolved.transaction();
    }
    LedgerTransaction ledgerTransaction;
    try {
      ledgerTransaction = horizon.getTransaction(txHash);
    } catch (LedgerDecodeException dex) {
      lastResolvedTransaction = new ResolvedTransaction(txHash, null, dex);
      throw dex;
    }
    if (ledgerTransaction == null) {
      throw new LedgerException("Transaction is not yet available: " + txHash);
    }
    lastResolvedTransaction = new ResolvedTransaction(txHash, ledgerTransaction, null);
    return ledgerTransaction;
  }

  /** A copy that owns its operations list; the operations themselves are shared. */
  private static LedgerTransaction copyOf(LedgerTransaction ledgerTransaction) {
    List<LedgerOperation> operations = ledgerTransaction.getOperations();
    return ledgerTransaction.toBuilder()
        .operations(operations == null ? null : new ArrayList<>(operations))
        .build();
  }

  static String toMuxedAddress(AssetContractBalanceChange assetBalanceChange) {
    String to = assetBalanceChange.getTo();
    if (assetBalanceChange.getDestinationMuxedId() == null || !to.startsWith("G")) {
      return to;
    }
    return new MuxedAccount(to, assetBalanceChange.getDestinationMuxedId()).getAddress();
  }

  @Override
  public String getName() {
    return "horizon_payment_observer";
  }

  @Override
  public List<Tags> getTags() {
    return List.of(ALL, EVENT);
  }

  @Override
  public HealthCheckResult check() {
    List<StreamHealth> results = new ArrayList<>();

    HealthCheckStatus status =
        switch (this.status) {
          case STREAM_ERROR, SILENCE_ERROR, DATABASE_ERROR -> YELLOW;
          case PUBLISHER_ERROR, NEEDS_SHUTDOWN, SHUTDOWN -> RED;
          default -> GREEN;
        };
    StreamHealth.StreamHealthBuilder healthBuilder = StreamHealth.builder();
    // populate executorService information
    if (stream != null) {
      ExecutorService executorService = getField(stream, "executorService", null);
      if (executorService != null) {
        healthBuilder.threadShutdown(executorService.isShutdown());
        healthBuilder.threadTerminated(executorService.isTerminated());
        if (executorService.isShutdown() || executorService.isTerminated()) {
          status = RED;
        }
      } else {
        status = RED;
      }

      AtomicBoolean isStopped = getField(stream, "isStopped", new AtomicBoolean(false));
      if (isStopped != null) {
        healthBuilder.stopped(isStopped.get());
        if (isStopped.get()) {
          status = RED;
        }
      }

      AtomicReference<String> lastEventId = getField(stream, "lastEventId", null);
      if (lastEventId != null && lastEventId.get() != null) {
        healthBuilder.lastEventId(lastEventId.get());
      } else {
        healthBuilder.lastEventId("-1");
      }
    }

    if (lastActivityTime == null) {
      healthBuilder.silenceSinceLastEvent("0");
    } else {
      healthBuilder.silenceSinceLastEvent(
          String.valueOf(Duration.between(lastActivityTime, Instant.now()).getSeconds()));
    }

    results.add(healthBuilder.build());

    return SPOHealthCheckResult.builder().name(getName()).streams(results).status(status).build();
  }
}
