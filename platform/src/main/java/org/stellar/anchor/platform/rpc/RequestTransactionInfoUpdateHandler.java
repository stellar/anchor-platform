package org.stellar.anchor.platform.rpc;

import static java.util.Collections.emptySet;
import static org.stellar.anchor.api.rpc.method.RpcMethod.REQUEST_TRANSACTION_INFO_UPDATE;
import static org.stellar.anchor.api.sep.SepTransactionStatus.*;

import java.util.List;
import java.util.Set;
import org.stellar.anchor.api.exception.AnchorException;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.api.exception.rpc.InvalidParamsException;
import org.stellar.anchor.api.exception.rpc.InvalidRequestException;
import org.stellar.anchor.api.platform.PlatformTransactionData.Sep;
import org.stellar.anchor.api.rpc.method.RequestTransactionInfoUpdateRequest;
import org.stellar.anchor.api.rpc.method.RpcMethod;
import org.stellar.anchor.api.sep.SepTransactionStatus;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.metrics.MetricsService;
import org.stellar.anchor.platform.data.JdbcSep31Transaction;
import org.stellar.anchor.platform.data.JdbcSep6Transaction;
import org.stellar.anchor.platform.data.JdbcSepTransaction;
import org.stellar.anchor.platform.utils.RequiredInfoUpdatesHelper;
import org.stellar.anchor.platform.validator.RequestValidator;
import org.stellar.anchor.sep24.Sep24TransactionStore;
import org.stellar.anchor.sep31.Sep31TransactionStore;
import org.stellar.anchor.sep6.Sep6TransactionStore;

/**
 * Asks the wallet (SEP-6) or the sending anchor (SEP-31) to correct fields of a transaction. The
 * answer comes through the SEP's own {@code PATCH} endpoint.
 */
public class RequestTransactionInfoUpdateHandler
    extends RpcTransactionStatusHandler<RequestTransactionInfoUpdateRequest> {

  public RequestTransactionInfoUpdateHandler(
      Sep6TransactionStore txn6Store,
      Sep24TransactionStore txn24Store,
      Sep31TransactionStore txn31Store,
      RequestValidator requestValidator,
      AssetService assetService,
      EventService eventService,
      MetricsService metricsService) {
    super(
        txn6Store,
        txn24Store,
        txn31Store,
        requestValidator,
        assetService,
        eventService,
        metricsService,
        RequestTransactionInfoUpdateRequest.class);
  }

  @Override
  protected void validate(JdbcSepTransaction txn, RequestTransactionInfoUpdateRequest request)
      throws InvalidParamsException, InvalidRequestException, BadRequestException {
    super.validate(txn, request);

    // Without a requested field the wallet's PATCH is always refused, which would leave the
    // transaction stuck in this status.
    List<String> fieldNames = request.getRequiredInfoUpdates();
    if (fieldNames == null || fieldNames.isEmpty()) {
      throw new InvalidParamsException("required_info_updates must not be empty");
    }
    RequiredInfoUpdatesHelper.validateFieldNames(fieldNames);
  }

  @Override
  public RpcMethod getRpcMethod() {
    return REQUEST_TRANSACTION_INFO_UPDATE;
  }

  @Override
  protected SepTransactionStatus getNextStatus(
      JdbcSepTransaction txn, RequestTransactionInfoUpdateRequest request) {
    return PENDING_TRANSACTION_INFO_UPDATE;
  }

  @Override
  protected Set<SepTransactionStatus> getSupportedStatuses(JdbcSepTransaction txn) {
    switch (Sep.from(txn.getProtocol())) {
      case SEP_6:
        return Set.of(
            INCOMPLETE,
            PENDING_ANCHOR,
            PENDING_CUSTOMER_INFO_UPDATE,
            PENDING_TRANSACTION_INFO_UPDATE);
      case SEP_31:
        // The payment observer matches pending_sender only, so a payment that arrives after the
        // transaction left it has to be reported with notify_onchain_funds_received.
        return Set.of(
            PENDING_RECEIVER,
            PENDING_SENDER,
            PENDING_CUSTOMER_INFO_UPDATE,
            PENDING_TRANSACTION_INFO_UPDATE);
      default:
        return emptySet();
    }
  }

  @Override
  protected void updateTransactionWithRpcRequest(
      JdbcSepTransaction txn, RequestTransactionInfoUpdateRequest request) throws AnchorException {
    // The message is set even when it is null, so that the message of an earlier step is not shown
    // as the reason for this request.
    switch (Sep.from(txn.getProtocol())) {
      case SEP_6:
        JdbcSep6Transaction txn6 = (JdbcSep6Transaction) txn;
        txn6.setRequiredInfoUpdates(request.getRequiredInfoUpdates());
        txn6.setRequiredInfoMessage(request.getMessage());
        break;
      case SEP_31:
        JdbcSep31Transaction txn31 = (JdbcSep31Transaction) txn;
        txn31.setRequiredInfoUpdates(
            RequiredInfoUpdatesHelper.toSep31Fields(
                request.getRequiredInfoUpdates(), request.getRequiredInfoUpdatesFields()));
        txn31.setRequiredInfoMessage(request.getMessage());
        break;
      default:
        break;
    }
  }
}
