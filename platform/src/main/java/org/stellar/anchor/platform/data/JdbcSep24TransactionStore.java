package org.stellar.anchor.platform.data;

import static org.stellar.anchor.util.TransactionQueryLimits.DEFAULT_LIMIT;
import static org.stellar.anchor.util.TransactionQueryLimits.MAX_LIMIT;
import static org.stellar.anchor.util.TransactionQueryLimits.exceedsCursorLimit;

import jakarta.persistence.Tuple;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.stellar.anchor.api.exception.SepException;
import org.stellar.anchor.api.exception.SepValidationException;
import org.stellar.anchor.api.sep.sep24.GetTransactionsRequest;
import org.stellar.anchor.sep24.Sep24RefundPayment;
import org.stellar.anchor.sep24.Sep24Refunds;
import org.stellar.anchor.sep24.Sep24Transaction;
import org.stellar.anchor.sep24.Sep24TransactionStore;
import org.stellar.anchor.util.DateUtil;
import org.stellar.anchor.util.TransactionsParams;

public class JdbcSep24TransactionStore implements Sep24TransactionStore {
  final JdbcSep24TransactionRepo txnRepo;

  public JdbcSep24TransactionStore(JdbcSep24TransactionRepo txnRepo) {
    this.txnRepo = txnRepo;
  }

  @Override
  public Sep24Transaction newInstance() {
    return new JdbcSep24Transaction();
  }

  @Override
  public Sep24Refunds newRefunds() {
    return new JdbcSep24Refunds();
  }

  @Override
  public Sep24RefundPayment newRefundPayment() {
    return new JdbcSep24RefundPayment();
  }

  @Override
  public Sep24Transaction findByTransactionId(String transactionId) {
    return txnRepo.findOneByTransactionId(transactionId);
  }

  @Override
  public Sep24Transaction findByStellarTransactionId(String stellarTransactionId) {
    return txnRepo.findOneByStellarTransactionId(stellarTransactionId);
  }

  @Override
  public Sep24Transaction findByExternalTransactionId(String externalTransactionId) {
    return txnRepo.findOneByExternalTransactionId(externalTransactionId);
  }

  @Override
  public List<JdbcSep24Transaction> findAllByWithdrawAnchorAccountAndMemoAndStatus(
      String toAccount, String memo, String status) {
    return txnRepo.findAllByWithdrawAnchorAccountAndMemoAndStatus(toAccount, memo, status);
  }

  @Override
  public List<Sep24Transaction> findTransactions(
      String accountId,
      String accountMemo,
      String assetCode,
      String assetIssuer,
      GetTransactionsRequest tr)
      throws SepValidationException {
    int limit = DEFAULT_LIMIT;
    if (tr.getLimit() != null && tr.getLimit() > 0) {
      limit = Math.min(tr.getLimit(), MAX_LIMIT);
    }

    Instant noOlderThan = Instant.EPOCH;
    Instant olderThan = Instant.now();

    if (tr.getPagingId() != null) {
      // No stored id is this long; the answer never repeats a value the size of the request body.
      if (exceedsCursorLimit(tr.getPagingId())) {
        throw new SepValidationException("invalid paging_id field");
      }
      Sep24Transaction txn = txnRepo.findOneByTransactionId(tr.getPagingId());
      // A paging_id the caller could not list is reported exactly like one that does not exist, so
      // the endpoint never reveals whether a transaction id is in use.
      if (txn != null && isVisibleTo(txn, accountId, accountMemo)) {
        olderThan = txn.getStartedAt();
      } else {
        throw new SepValidationException(
            String.format("invalid paging_id field: %s", tr.getPagingId()));
      }
    }

    if (tr.getNoOlderThan() != null) {
      if (exceedsCursorLimit(tr.getNoOlderThan())) {
        throw new SepValidationException("invalid no_older_than field");
      }
      try {
        noOlderThan = DateUtil.fromISO8601UTC(tr.getNoOlderThan());
      } catch (DateTimeParseException dtpex) {
        throw new SepValidationException(
            String.format("invalid no_older_than field: %s", tr.getNoOlderThan()));
      }
    }

    Pageable pageable = PageRequest.of(0, limit);

    if (accountMemo == null) {
      return new ArrayList<>(
          TransactionListRows.toTransactions(
              txnRepo.findTransactionsWithFilters(
                  accountId,
                  assetCode,
                  assetIssuer,
                  tr.getKind(),
                  noOlderThan,
                  olderThan,
                  pageable),
              JdbcSep24Transaction::new));
    } else {
      List<Tuple> txns =
          txnRepo.findTransactionsWithMemoAndFilters(
              accountId,
              accountMemo,
              assetCode,
              assetIssuer,
              tr.getKind(),
              noOlderThan,
              olderThan,
              pageable);
      // Backward compatibility for legacy rows that may have stored account:memo in
      // web_auth_account and left web_auth_account_memo empty. findTransactionsWithFilters only
      // matches null-memo rows (see its Javadoc), which is safe here only because these legacy
      // rows are guaranteed to have webAuthAccountMemo == null.
      if (txns.isEmpty()) {
        txns =
            txnRepo.findTransactionsWithFilters(
                accountId + ":" + accountMemo,
                assetCode,
                assetIssuer,
                tr.getKind(),
                noOlderThan,
                olderThan,
                pageable);
      }
      return new ArrayList<>(TransactionListRows.toTransactions(txns, JdbcSep24Transaction::new));
    }
  }

  /**
   * Whether {@code txn} could appear in this caller's unfiltered listing. It mirrors the three row
   * shapes the listing queries match, including the legacy {@code account:memo} encoding, so a
   * paging_id can never point at a row the caller could not list.
   */
  private static boolean isVisibleTo(Sep24Transaction txn, String accountId, String accountMemo) {
    String owner = txn.getWebAuthAccount();
    String ownerMemo = txn.getWebAuthAccountMemo();
    if (accountMemo == null) {
      return accountId.equals(owner) && ownerMemo == null;
    }
    return (accountId.equals(owner) && accountMemo.equals(ownerMemo))
        || ((accountId + ":" + accountMemo).equals(owner) && ownerMemo == null);
  }

  @Override
  public Sep24Transaction save(Sep24Transaction sep24Transaction) throws SepException {
    if (!(sep24Transaction instanceof JdbcSep24Transaction txn)) {
      throw new SepException(
          sep24Transaction.getClass() + "  is not a sub-type of " + JdbcSep24Transaction.class);
    }
    txn.setId(txn.getTransactionId());
    return txnRepo.save(txn);
  }

  @Override
  public List<? extends Sep24Transaction> findTransactions(TransactionsParams params) {
    return txnRepo.findAllTransactions(params, JdbcSep24Transaction.class);
  }
}
