package org.stellar.anchor.util;

import static org.stellar.anchor.api.platform.PlatformTransactionData.Kind.*;
import static org.stellar.anchor.util.StringHelper.isEmpty;

import jakarta.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.stellar.anchor.api.asset.AssetInfo;
import org.stellar.anchor.api.platform.GetTransactionResponse;
import org.stellar.anchor.api.platform.PlatformTransactionData;
import org.stellar.anchor.api.sep.SepTransactionStatus;
import org.stellar.anchor.api.shared.*;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.sep24.Sep24RefundPayment;
import org.stellar.anchor.sep24.Sep24Refunds;
import org.stellar.anchor.sep24.Sep24Transaction;
import org.stellar.anchor.sep31.Sep31Refunds;
import org.stellar.anchor.sep31.Sep31Transaction;
import org.stellar.anchor.sep6.Sep6Transaction;

public class TransactionMapper {

  public static GetTransactionResponse toGetTransactionResponse(Sep31Transaction txn) {
    Refunds refunds = null;
    if (txn.getRefunds() != null) {
      refunds = toRefunds(txn.getRefunds(), txn.getAmountInAsset());
    }
    // Per SEP-31: refund_memo/refund_memo_type are a pair — if specified, both must be specified
    // together. Only honor the sending anchor's override when both fields are non-empty
    // (mirroring MemoHelper.makeMemo's own empty-is-absent semantics); otherwise (including an
    // incomplete pair, which this endpoint doesn't reject) fall back to the same memo the sending
    // anchor used for the original payment, so refund_memo and refund_memo_type always come from
    // the same source and are never mismatched.
    boolean hasRefundMemoOverride =
        !isEmpty(txn.getRefundMemo()) && !isEmpty(txn.getRefundMemoType());

    // GetTransactionResponse.requiredInfoUpdates is a flat field-name list (shared with SEP-6), so
    // it carries the outstanding field names on its own; requiredInfoUpdatesFields carries the
    // same map's real per-field metadata (description/choices/optional) alongside it, so a client
    // status callback or status-changed event consumer isn't limited to the names alone.
    List<String> requiredInfoUpdates = null;
    Map<String, AssetInfo.Field> requiredInfoUpdatesFields = null;
    if (txn.getRequiredInfoUpdates() != null
        && txn.getRequiredInfoUpdates().getTransaction() != null) {
      requiredInfoUpdates = new ArrayList<>(txn.getRequiredInfoUpdates().getTransaction().keySet());
      requiredInfoUpdatesFields = txn.getRequiredInfoUpdates().getTransaction();
    }

    return GetTransactionResponse.builder()
        .id(txn.getId())
        .sep(PlatformTransactionData.Sep.SEP_31)
        .kind(RECEIVE)
        .status(SepTransactionStatus.from(txn.getStatus()))
        .fundingMethod(txn.getFundingMethod())
        .amountExpected(new Amount(txn.getAmountExpected(), txn.getAmountInAsset()))
        .amountIn(new Amount(txn.getAmountIn(), txn.getAmountInAsset()))
        .amountOut(new Amount(txn.getAmountOut(), txn.getAmountOutAsset()))
        .feeDetails(txn.getFeeDetails())
        .quoteId(txn.getQuoteId())
        .startedAt(txn.getStartedAt())
        .updatedAt(txn.getUpdatedAt())
        .completedAt(txn.getCompletedAt())
        .userActionRequiredBy(txn.getUserActionRequiredBy())
        .transferReceivedAt(txn.getTransferReceivedAt())
        .message(txn.getRequiredInfoMessage()) // Assuming these are meant to be the same.
        .requiredInfoUpdates(requiredInfoUpdates)
        .requiredInfoUpdatesFields(requiredInfoUpdatesFields)
        .fields(txn.getFields())
        .refunds(refunds)
        .stellarTransactions(txn.getStellarTransactions())
        .sourceAccount(txn.getFromAccount())
        .destinationAccount(txn.getToAccount())
        .externalTransactionId(txn.getExternalTransactionId())
        .memo(txn.getStellarMemo())
        .memoType(txn.getStellarMemoType())
        .clientDomain(txn.getClientDomain())
        .clientName(txn.getClientName())
        .requestClientIpAddress(txn.getRequestClientIpAddress())
        .refundMemo(hasRefundMemoOverride ? txn.getRefundMemo() : txn.getStellarMemo())
        .refundMemoType(hasRefundMemoOverride ? txn.getRefundMemoType() : txn.getStellarMemoType())
        .customers(txn.getCustomers())
        .creator(txn.getCreator())
        .build();
  }

  public static GetTransactionResponse toGetTransactionResponse(
      Sep6Transaction txn, AssetService assetService) {
    String amountInAsset = makeAsset(txn.getAmountInAsset(), assetService, txn);
    String amountOutAsset = makeAsset(txn.getAmountOutAsset(), assetService, txn);
    String amountExpectedAsset = makeAsset(null, assetService, txn);
    StellarId customer =
        StellarId.builder()
            .account(txn.getWebAuthAccount())
            .memo(txn.getWebAuthAccountMemo())
            .build();

    return GetTransactionResponse.builder()
        .id(txn.getId())
        .sep(PlatformTransactionData.Sep.SEP_6)
        .kind(PlatformTransactionData.Kind.from(txn.getKind()))
        .status(SepTransactionStatus.from(txn.getStatus()))
        .fundingMethod(txn.getType())
        .type(txn.getType())
        .amountExpected(
            (amountExpectedAsset != null)
                ? new Amount(txn.getAmountExpected(), amountExpectedAsset)
                : null)
        .amountIn(
            (amountInAsset != null && txn.getAmountIn() != null)
                ? Amount.create(txn.getAmountIn(), amountInAsset)
                : null)
        .amountOut(
            (amountOutAsset != null && txn.getAmountOut() != null)
                ? Amount.create(txn.getAmountOut(), amountOutAsset)
                : null)
        .feeDetails(txn.getFeeDetails())
        .quoteId(txn.getQuoteId())
        .startedAt(txn.getStartedAt())
        .updatedAt(txn.getUpdatedAt())
        .completedAt(txn.getCompletedAt())
        .userActionRequiredBy(txn.getUserActionRequiredBy())
        .transferReceivedAt(txn.getTransferReceivedAt())
        .message(txn.getMessage())
        .requiredInfoMessage(txn.getRequiredInfoMessage())
        .requiredInfoUpdates(txn.getRequiredInfoUpdates())
        .fields(txn.getFields())
        .refunds(txn.getRefunds())
        .stellarTransactions(txn.getStellarTransactions())
        .sourceAccount(txn.getFromAccount())
        .destinationAccount(txn.getToAccount())
        .externalTransactionId(txn.getExternalTransactionId())
        .memo(txn.getMemo())
        .memoType(txn.getMemoType())
        .clientDomain(txn.getClientDomain())
        .clientName(txn.getClientName())
        .requestClientIpAddress(txn.getRequestClientIpAddress())
        .refundMemo(txn.getRefundMemo())
        .refundMemoType(txn.getRefundMemoType())
        .locationId(txn.getLocationId())
        .customers(Customers.builder().sender(customer).receiver(customer).build())
        .creator(
            StellarId.builder()
                .account(txn.getWebAuthAccount())
                .memo(txn.getWebAuthAccountMemo())
                .build())
        .build();
  }

  public static GetTransactionResponse toGetTransactionResponse(
      Sep24Transaction txn, AssetService assetService) {
    Refunds refunds = null;
    if (txn.getRefunds() != null) {
      refunds = toRefunds(txn.getRefunds(), txn.getAmountInAsset());
    }

    String amountInAsset = makeAsset(txn.getAmountInAsset(), assetService, txn);
    String amountOutAsset = makeAsset(txn.getAmountOutAsset(), assetService, txn);
    String amountExpectedAsset = makeAsset(null, assetService, txn);

    StellarId customer =
        StellarId.builder()
            .account(txn.getWebAuthAccount())
            .memo(txn.getWebAuthAccountMemo())
            .build();
    String sourceAccount = txn.getFromAccount();

    return GetTransactionResponse.builder()
        .id(txn.getId())
        .sep(PlatformTransactionData.Sep.SEP_24)
        .kind(from(txn.getKind()))
        .status(SepTransactionStatus.from(txn.getStatus()))
        .amountExpected(
            (amountExpectedAsset != null)
                ? new Amount(txn.getAmountExpected(), amountExpectedAsset)
                : null)
        .amountIn(
            (amountInAsset != null && txn.getAmountIn() != null)
                ? Amount.create(txn.getAmountIn(), amountInAsset)
                : null)
        .amountOut(
            (amountOutAsset != null && txn.getAmountOut() != null)
                ? Amount.create(txn.getAmountOut(), amountOutAsset)
                : null)
        .feeDetails(txn.getFeeDetails())
        .quoteId(txn.getQuoteId())
        .startedAt(txn.getStartedAt())
        .updatedAt(txn.getUpdatedAt())
        .completedAt(txn.getCompletedAt())
        .userActionRequiredBy(txn.getUserActionRequiredBy())
        .message(txn.getMessage())
        .refunds(refunds)
        .stellarTransactions(txn.getStellarTransactions())
        // constructor is used because AMOUNT can be null, when ASSET is always non-null
        .sourceAccount(sourceAccount)
        .destinationAccount(txn.getToAccount())
        .externalTransactionId(txn.getExternalTransactionId())
        .memo(txn.getMemo())
        .memoType(txn.getMemoType())
        .clientDomain(txn.getClientDomain())
        .clientName(txn.getClientName())
        .requestClientIpAddress(txn.getRequestClientIpAddress())
        .refundMemo(txn.getRefundMemo())
        .refundMemoType(txn.getRefundMemoType())
        .customers(Customers.builder().sender(customer).receiver(customer).build())
        .creator(
            StellarId.builder()
                .account(txn.getWebAuthAccount())
                .memo(txn.getWebAuthAccountMemo())
                .build())
        .quoteId(txn.getQuoteId())
        .build();
  }

  // TODO: make this a static helper method
  private static String makeAsset(
      @Nullable String dbAsset, AssetService service, Sep24Transaction txn) {
    if (dbAsset != null) {
      return dbAsset;
    }

    AssetInfo info = service.getAsset(txn.getRequestAssetCode(), txn.getRequestAssetIssuer());

    // Already validated in the interactive flow
    return (info != null) ? info.getId() : null;
  }

  private static String makeAsset(
      @Nullable String dbAsset, AssetService service, Sep6Transaction txn) {
    if (dbAsset != null) {
      return dbAsset;
    }

    AssetInfo info = service.getAsset(txn.getRequestAssetCode(), txn.getRequestAssetIssuer());
    if (info == null) {
      return null;
    }

    return info.getId();
  }

  static RefundPayment toRefundPayment(Sep24RefundPayment refundPayment, String assetName) {
    return RefundPayment.builder()
        .id(refundPayment.getId())
        .idType(RefundPayment.IdType.STELLAR)
        .amount(new Amount(refundPayment.getAmount(), assetName))
        .fee(new Amount(refundPayment.getFee(), assetName))
        .requestedAt(null)
        .refundedAt(null)
        .build();
  }

  static RefundPayment toRefundPayment(
      org.stellar.anchor.sep31.RefundPayment refundPayment, String assetName) {
    return RefundPayment.builder()
        .id(refundPayment.getId())
        .idType(RefundPayment.IdType.STELLAR)
        .amount(new Amount(refundPayment.getAmount(), assetName))
        .fee(new Amount(refundPayment.getFee(), assetName))
        .requestedAt(null)
        .refundedAt(null)
        .build();
  }

  static Refunds toRefunds(Sep24Refunds refunds, String assetName) {
    // build payments
    RefundPayment[] payments =
        refunds.getRefundPayments().stream()
            .map(refundPayment -> toRefundPayment(refundPayment, assetName))
            .toArray(RefundPayment[]::new);

    return Refunds.builder()
        .amountRefunded(new Amount(refunds.getAmountRefunded(), assetName))
        .amountFee(new Amount(refunds.getAmountFee(), assetName))
        .payments(payments)
        .build();
  }

  static Refunds toRefunds(Sep31Refunds refunds, String assetName) {
    // build payments
    RefundPayment[] payments =
        refunds.getRefundPayments().stream()
            .map(refundPayment -> toRefundPayment(refundPayment, assetName))
            .toArray(RefundPayment[]::new);

    return Refunds.builder()
        .amountRefunded(new Amount(refunds.getAmountRefunded(), assetName))
        .amountFee(new Amount(refunds.getAmountFee(), assetName))
        .payments(payments)
        .build();
  }
}
