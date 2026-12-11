package org.stellar.anchor.platform.data;

import jakarta.persistence.Tuple;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.PagingAndSortingRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.lang.NonNull;

public interface JdbcSep24TransactionRepo
    extends CrudRepository<JdbcSep24Transaction, String>,
        PagingAndSortingRepository<JdbcSep24Transaction, String>,
        AllTransactionsRepository<JdbcSep24Transaction> {
  /**
   * The attributes the transaction list selects: every persistent attribute of the entity except
   * {@code stellarTransactions}, which is up to 0.85 MB per row and which no list answer returns
   * (HackerOne #4294093, #4294201). Each is selected under its own name, so a row is rebuilt from
   * the {@link jakarta.persistence.Tuple} field by field; a drift test fails when the entity gains
   * an attribute missing here.
   */
  String LIST_SELECT =
      "t.id AS id, t.version AS version, t.status AS status, "
          + "t.updatedAt AS updatedAt, t.amountExpected AS amountExpected, "
          + "t.amountIn AS amountIn, t.amountInAsset AS amountInAsset, "
          + "t.amountOut AS amountOut, t.amountOutAsset AS amountOutAsset, "
          + "t.amountFee AS amountFee, t.amountFeeAsset AS amountFeeAsset, "
          + "t.feeDetailsList AS feeDetailsList, t.startedAt AS startedAt, "
          + "t.completedAt AS completedAt, "
          + "t.transferReceivedAt AS transferReceivedAt, "
          + "t.userActionRequiredBy AS userActionRequiredBy, "
          + "t.stellarTransactionId AS stellarTransactionId, "
          + "t.externalTransactionId AS externalTransactionId, "
          + "t.requestClientIpAddress AS requestClientIpAddress, t.kind AS kind, "
          + "t.statusEta AS statusEta, t.transactionId AS transactionId, "
          + "t.message AS message, t.refunded AS refunded, t.refunds AS refunds, "
          + "t.withdrawAnchorAccount AS withdrawAnchorAccount, t.memo AS memo, "
          + "t.memoType AS memoType, t.fromAccount AS fromAccount, "
          + "t.toAccount AS toAccount, t.requestAssetCode AS requestAssetCode, "
          + "t.requestAssetIssuer AS requestAssetIssuer, "
          + "t.webAuthAccount AS webAuthAccount, "
          + "t.webAuthAccountMemo AS webAuthAccountMemo, "
          + "t.clientDomain AS clientDomain, t.clientName AS clientName, "
          + "t.claimableBalanceSupported AS claimableBalanceSupported, "
          + "t.refundMemo AS refundMemo, t.refundMemoType AS refundMemoType, "
          + "t.quoteId AS quoteId";

  Optional<JdbcSep24Transaction> findById(@NonNull String id);

  JdbcSep24Transaction findOneByTransactionId(String transactionId);

  JdbcSep24Transaction findOneByExternalTransactionId(String externalTransactionId);

  JdbcSep24Transaction findOneByStellarTransactionId(String stellarTransactionId);

  List<JdbcSep24Transaction> findAllByWithdrawAnchorAccountAndMemoAndStatus(
      String withdrawAnchorAccount, String memo, String status);

  /**
   * Matches only transactions whose {@code webAuthAccountMemo} column is null — i.e. the caller's
   * SEP-10 token carried no memo, whether the token's subject was a bare {@code G...} account or a
   * muxed {@code M...} account (muxed callers never populate this column; their disambiguator lives
   * in the {@code webAuthAccount} value itself). Use {@link #findTransactionsWithMemoAndFilters}
   * for a memo-scoped caller — the two are not interchangeable: a caller's memo (or lack of one) is
   * part of their identity, so mixing them would leak transactions across users sharing the same
   * underlying Stellar account. The legacy-row fallback in {@code JdbcSep24TransactionStore} also
   * relies on this method matching only null-memo rows, since legacy {@code account:memo}-encoded
   * rows always leave {@code webAuthAccountMemo} null.
   */
  @Query(
      "SELECT "
          + LIST_SELECT
          + " FROM JdbcSep24Transaction t WHERE t.webAuthAccount = :account"
          + " AND t.webAuthAccountMemo IS NULL"
          + " AND t.requestAssetCode = :assetCode"
          + " AND (:assetIssuer IS NULL OR t.requestAssetIssuer IS NULL"
          + " OR t.requestAssetIssuer = :assetIssuer)"
          + " AND (:kind IS NULL OR t.kind = :kind)"
          + " AND t.startedAt > :noOlderThan"
          + " AND t.startedAt < :olderThan"
          + " ORDER BY t.startedAt DESC")
  List<Tuple> findTransactionsWithFilters(
      @Param("account") String account,
      @Param("assetCode") String assetCode,
      @Param("assetIssuer") String assetIssuer,
      @Param("kind") String kind,
      @Param("noOlderThan") Instant noOlderThan,
      @Param("olderThan") Instant olderThan,
      Pageable pageable);

  /**
   * Matches only transactions whose caller authenticated with the given memo. Use {@link
   * #findTransactionsWithFilters} for a memo-less caller.
   */
  @Query(
      "SELECT "
          + LIST_SELECT
          + " FROM JdbcSep24Transaction t WHERE t.webAuthAccount = :account"
          + " AND t.webAuthAccountMemo = :accountMemo"
          + " AND t.requestAssetCode = :assetCode"
          + " AND (:assetIssuer IS NULL OR t.requestAssetIssuer IS NULL"
          + " OR t.requestAssetIssuer = :assetIssuer)"
          + " AND (:kind IS NULL OR t.kind = :kind)"
          + " AND t.startedAt > :noOlderThan"
          + " AND t.startedAt < :olderThan"
          + " ORDER BY t.startedAt DESC")
  List<Tuple> findTransactionsWithMemoAndFilters(
      @Param("account") String account,
      @Param("accountMemo") String accountMemo,
      @Param("assetCode") String assetCode,
      @Param("assetIssuer") String assetIssuer,
      @Param("kind") String kind,
      @Param("noOlderThan") Instant noOlderThan,
      @Param("olderThan") Instant olderThan,
      Pageable pageable);

  Page<JdbcSep24Transaction> findByStatusIn(List<String> allowedStatuses, Pageable pageable);
}
