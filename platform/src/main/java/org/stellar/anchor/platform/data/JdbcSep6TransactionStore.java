package org.stellar.anchor.platform.data;

import static org.stellar.anchor.util.TransactionQueryLimits.DEFAULT_LIMIT;
import static org.stellar.anchor.util.TransactionQueryLimits.MAX_LIMIT;
import static org.stellar.anchor.util.TransactionQueryLimits.exceedsCursorLimit;

import jakarta.persistence.Tuple;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.stellar.anchor.api.exception.SepException;
import org.stellar.anchor.api.exception.SepValidationException;
import org.stellar.anchor.api.sep.sep6.GetTransactionsRequest;
import org.stellar.anchor.api.shared.RefundPayment;
import org.stellar.anchor.api.shared.Refunds;
import org.stellar.anchor.sep6.*;
import org.stellar.anchor.util.DateUtil;
import org.stellar.anchor.util.TransactionsParams;

public class JdbcSep6TransactionStore implements Sep6TransactionStore {
  private final JdbcSep6TransactionRepo transactionRepo;

  public JdbcSep6TransactionStore(JdbcSep6TransactionRepo transactionRepo) {
    this.transactionRepo = transactionRepo;
  }

  @Override
  public Sep6Transaction newInstance() {
    return new JdbcSep6Transaction();
  }

  @Override
  public Refunds newRefunds() {
    return new Refunds();
  }

  @Override
  public RefundPayment newRefundPayment() {
    return new RefundPayment();
  }

  @Override
  public Sep6Transaction findByTransactionId(String transactionId) {
    return transactionRepo.findById(transactionId).orElse(null);
  }

  @Override
  public Sep6Transaction findByStellarTransactionId(String stellarTransactionId) {
    return transactionRepo.findOneByStellarTransactionId(stellarTransactionId);
  }

  @Override
  public Sep6Transaction findByExternalTransactionId(String externalTransactionId) {
    return transactionRepo.findOneByExternalTransactionId(externalTransactionId);
  }

  @Override
  public List<Sep6Transaction> findTransactions(
      String accountId, String accountMemo, GetTransactionsRequest request)
      throws SepValidationException {
    int limit = DEFAULT_LIMIT;
    if (request.getLimit() != null && request.getLimit() > 0) {
      limit = Math.min(request.getLimit(), MAX_LIMIT);
    }

    Instant noOlderThan = Instant.EPOCH;
    Instant olderThan = Instant.now();

    if (request.getPagingId() != null) {
      // No stored id is this long; the answer never repeats an arbitrarily long request value.
      if (exceedsCursorLimit(request.getPagingId())) {
        throw new SepValidationException("invalid paging_id field");
      }
      Sep6Transaction txn = transactionRepo.findOneByTransactionId(request.getPagingId());
      // A cursor the caller's own listing could not return is rejected exactly like a missing one,
      // so the response never reveals whether another caller's transaction id exists.
      if (txn != null && isVisibleTo(txn, accountId, accountMemo)) {
        olderThan = txn.getStartedAt();
      } else {
        throw new SepValidationException(
            String.format("invalid paging_id field: %s", request.getPagingId()));
      }
    }

    if (request.getNoOlderThan() != null) {
      if (exceedsCursorLimit(request.getNoOlderThan())) {
        throw new SepValidationException("invalid no_older_than field");
      }
      try {
        noOlderThan = DateUtil.fromISO8601UTC(request.getNoOlderThan());
      } catch (DateTimeParseException e) {
        throw new SepValidationException(
            String.format("invalid no_older_than field: %s", request.getNoOlderThan()));
      }
    }

    Pageable pageable = PageRequest.of(0, limit);

    if (accountMemo == null) {
      return new ArrayList<>(
          TransactionListRows.toTransactions(
              transactionRepo.findTransactionsWithFilters(
                  accountId,
                  request.getAssetCode(),
                  request.getKind(),
                  noOlderThan,
                  olderThan,
                  pageable),
              JdbcSep6Transaction::new));
    } else {
      List<Tuple> txns =
          transactionRepo.findTransactionsWithMemoAndFilters(
              accountId,
              accountMemo,
              request.getAssetCode(),
              request.getKind(),
              noOlderThan,
              olderThan,
              pageable);
      return new ArrayList<>(TransactionListRows.toTransactions(txns, JdbcSep6Transaction::new));
    }
  }

  /**
   * Whether the caller's own listing could return {@code txn}: the same account (the muxed address
   * when the caller has one) and the same memo, where no memo on both sides counts as equal.
   * Mirrors {@link JdbcSep6TransactionRepo#findTransactionsWithFilters} and {@link
   * JdbcSep6TransactionRepo#findTransactionsWithMemoAndFilters}.
   */
  private static boolean isVisibleTo(Sep6Transaction txn, String accountId, String accountMemo) {
    return accountId.equals(txn.getWebAuthAccount())
        && Objects.equals(accountMemo, txn.getWebAuthAccountMemo());
  }

  @Override
  public Sep6Transaction save(Sep6Transaction transaction) throws SepException {
    if (!(transaction instanceof JdbcSep6Transaction txn)) {
      throw new SepException(
          transaction.getClass() + " is not a sub-type of " + JdbcSep6Transaction.class);
    }
    txn.setUpdatedAt(Instant.now());

    return transactionRepo.save(txn);
  }

  @Override
  public List<? extends Sep6Transaction> findTransactions(TransactionsParams params) {
    return transactionRepo.findAllTransactions(params, JdbcSep6Transaction.class);
  }

  @Override
  public List<JdbcSep6Transaction> findAllByWithdrawAnchorAccountAndMemoAndStatus(
      String withdrawAnchorAccount, String memo, String status) {
    return transactionRepo.findAllByWithdrawAnchorAccountAndMemoAndStatus(
        withdrawAnchorAccount, memo, status);
  }
}
