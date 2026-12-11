package org.stellar.anchor.sep24;

import static org.stellar.anchor.sep24.Sep24Transaction.Kind.WITHDRAWAL;
import static org.stellar.anchor.util.Log.debugF;
import static org.stellar.anchor.util.MathHelper.decimal;

import com.google.gson.Gson;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.BeanUtils;
import org.stellar.anchor.MoreInfoUrlConstructor;
import org.stellar.anchor.api.asset.AssetInfo;
import org.stellar.anchor.api.exception.SepException;
import org.stellar.anchor.api.sep.sep24.*;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.util.GsonUtils;

public class Sep24Helper {
  static Gson gson = GsonUtils.getInstance();

  static void setSharedTransactionResponseFields(TransactionResponse txnR, Sep24Transaction txn) {
    txnR.setId(txn.getTransactionId());
    if (txn.getAmountIn() != null) txnR.setAmountIn(txn.getAmountIn());
    if (txn.getAmountInAsset() != null) txnR.setAmountInAsset(txn.getAmountInAsset());
    if (txn.getAmountOut() != null) txnR.setAmountOut(txn.getAmountOut());
    if (txn.getAmountOutAsset() != null) txnR.setAmountOutAsset(txn.getAmountOutAsset());
    if (txn.getFromAccount() != null) txnR.setFrom(txn.getFromAccount());
    if (txn.getToAccount() != null) txnR.setTo(txn.getToAccount());
    if (txn.getStartedAt() != null) txnR.setStartedAt(txn.getStartedAt());
    if (txn.getCompletedAt() != null) txnR.setCompletedAt(txn.getCompletedAt());
    if (txn.getFeeDetails() != null) txnR.setFeeDetails(txn.getFeeDetails());
    if (txn.getQuoteId() != null) txnR.setQuoteId(txn.getQuoteId());
    if (txn.getUserActionRequiredBy() != null)
      txnR.setUserActionRequiredBy(txn.getUserActionRequiredBy());
    if (txn.getStellarTransactionId() != null)
      txnR.setStellarTransactionId(txn.getStellarTransactionId());
    if (txn.getExternalTransactionId() != null)
      txnR.setExternalTransactionId(txn.getExternalTransactionId());
    if (txn.getMessage() != null) txnR.setMessage(txn.getMessage());
    if (txn.getRefunded() != null) txnR.setRefunded(txn.getRefunded());
  }

  /**
   * Copies the stored attributes that {@link #setSharedTransactionResponseFields} does not set: the
   * kind, the status, the status ETA and the refunds as stored. They used to reach the response
   * through a Gson round trip of the whole transaction, which copied every attribute of the row
   * (the recorded Stellar payments included) once per listed transaction.
   */
  private static void copyStoredFields(TransactionResponse txnR, Sep24Transaction txn) {
    txnR.setKind(txn.getKind());
    txnR.setStatus(txn.getStatus());
    String statusEta = txn.getStatusEta();
    if (statusEta != null) {
      // The stored value is a string; converting it as a JSON string keeps the numeric parsing
      // (and the failure on a non-numeric value) of the round trip this replaced.
      txnR.setStatus_eta(gson.fromJson(gson.toJson(statusEta), Integer.class));
    }
    txnR.setRefunds(toStoredRefunds(txn.getRefunds()));
  }

  private static Refunds toStoredRefunds(Sep24Refunds stored) {
    if (stored == null) return null;
    List<Sep24RefundPayment> storedPayments = stored.getRefundPayments();
    List<RefundPayment> payments = null;
    if (storedPayments != null) {
      payments = new ArrayList<>(storedPayments.size());
      for (Sep24RefundPayment storedPayment : storedPayments) {
        if (storedPayment == null) {
          payments.add(null);
          continue;
        }
        RefundPayment payment = new RefundPayment();
        payment.setId(storedPayment.getId());
        payment.setAmount(storedPayment.getAmount());
        payment.setFee(storedPayment.getFee());
        payments.add(payment);
      }
    }
    return Refunds.builder()
        .amountRefunded(stored.getAmountRefunded())
        .amountFee(stored.getAmountFee())
        .payments(payments)
        .build();
  }

  static TransactionResponse updateRefundInfo(
      TransactionResponse response, Sep24Transaction txn, AssetInfo assetInfo) {
    if (txn.getRefunds() == null) return response;

    List<Sep24RefundPayment> refundPayments = txn.getRefunds().getRefundPayments();
    response.setRefunded(false);
    BigDecimal totalAmount = BigDecimal.ZERO;
    BigDecimal totalFee = BigDecimal.ZERO;

    if (refundPayments != null && refundPayments.size() > 0) {
      debugF("{} refund payments found", refundPayments.size());
      List<RefundPayment> rps = new ArrayList<>(refundPayments.size());
      for (Sep24RefundPayment refundPayment : refundPayments) {
        if (refundPayment.getAmount() != null)
          totalAmount = totalAmount.add(decimal(refundPayment.getAmount(), assetInfo));
        if (refundPayment.getFee() != null)
          totalFee = totalFee.add(decimal(refundPayment.getFee(), assetInfo));
        RefundPayment rp = new RefundPayment();
        BeanUtils.copyProperties(refundPayment, rp);
        rps.add(rp);
      }
      Refunds refunds =
          Refunds.builder()
              .amountRefunded(totalAmount.toString())
              .amountFee(totalFee.toString())
              .payments(rps)
              .build();
      response.setRefunds(refunds);

      if (totalAmount.equals(decimal(response.getAmountIn(), assetInfo))) {
        response.setRefunded(true);
      }
    }

    return response;
  }

  /**
   * Creates a SEP-24 transaction response from a SEP-24 transaction.
   *
   * @param assetService The asset service.
   * @param moreInfoUrlConstructor The more info URL constructor.
   * @param txn The SEP-24 transaction.
   * @param lang The language code from the SEP-24 GET /transaction(s) request.
   * @return The SEP-24 transaction response.
   * @throws SepException If the transaction kind is not supported.
   */
  public static TransactionResponse fromTxn(
      AssetService assetService,
      MoreInfoUrlConstructor moreInfoUrlConstructor,
      Sep24Transaction txn,
      String lang)
      throws SepException {
    TransactionResponse response;
    if (txn.getKind().equals(Sep24Transaction.Kind.DEPOSIT.toString())) {
      response = fromDepositTxn(txn, moreInfoUrlConstructor, lang);
    } else if (txn.getKind().equals(WITHDRAWAL.toString())) {
      response = fromWithdrawTxn(txn, moreInfoUrlConstructor, lang);
    } else {
      throw new SepException(String.format("unsupported txn kind:%s", txn.getKind()));
    }

    // Calculate refund information.
    AssetInfo assetInfo =
        assetService.getAsset(txn.getRequestAssetCode(), txn.getRequestAssetIssuer());
    return Sep24Helper.updateRefundInfo(response, txn, assetInfo);
  }

  public static TransactionResponse fromDepositTxn(
      Sep24Transaction txn, MoreInfoUrlConstructor moreInfoUrlConstructor, String lang) {

    DepositTransactionResponse txnR = new DepositTransactionResponse();
    copyStoredFields(txnR, txn);
    setSharedTransactionResponseFields(txnR, txn);

    txnR.setDepositMemo(txn.getMemo());
    txnR.setDepositMemoType(txn.getMemoType());

    txnR.setMoreInfoUrl(moreInfoUrlConstructor.construct(txn, lang));

    return txnR;
  }

  public static WithdrawTransactionResponse fromWithdrawTxn(
      Sep24Transaction txn, MoreInfoUrlConstructor moreInfoUrlConstructor, String lang) {

    WithdrawTransactionResponse txnR = new WithdrawTransactionResponse();
    copyStoredFields(txnR, txn);
    setSharedTransactionResponseFields(txnR, txn);

    txnR.setWithdrawMemo(txn.getMemo());
    txnR.setWithdrawMemoType(txn.getMemoType());
    txnR.setWithdrawAnchorAccount(txn.getWithdrawAnchorAccount());

    txnR.setMoreInfoUrl(moreInfoUrlConstructor.construct(txn, lang));

    return txnR;
  }
}
