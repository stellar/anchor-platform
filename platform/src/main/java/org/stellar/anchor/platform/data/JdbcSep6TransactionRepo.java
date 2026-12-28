package org.stellar.anchor.platform.data;

import jakarta.persistence.Tuple;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import org.jetbrains.annotations.NotNull;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.PagingAndSortingRepository;
import org.springframework.data.repository.query.Param;

public interface JdbcSep6TransactionRepo
    extends CrudRepository<JdbcSep6Transaction, String>,
        PagingAndSortingRepository<JdbcSep6Transaction, String>,
        AllTransactionsRepository<JdbcSep6Transaction> {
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
          + "t.requestClientIpAddress AS requestClientIpAddress, "
          + "t.statusEta AS statusEta, t.kind AS kind, "
          + "t.transactionId AS transactionId, t.type AS type, "
          + "t.requestAssetCode AS requestAssetCode, "
          + "t.requestAssetIssuer AS requestAssetIssuer, "
          + "t.webAuthAccount AS webAuthAccount, "
          + "t.webAuthAccountMemo AS webAuthAccountMemo, "
          + "t.withdrawAnchorAccount AS withdrawAnchorAccount, "
          + "t.fromAccount AS fromAccount, t.toAccount AS toAccount, t.memo AS memo, "
          + "t.memoType AS memoType, t.clientDomain AS clientDomain, "
          + "t.clientName AS clientName, t.quoteId AS quoteId, t.message AS message, "
          + "t.refunds AS refunds, t.refundMemo AS refundMemo, "
          + "t.refundMemoType AS refundMemoType, t.locationId AS locationId, "
          + "t.requiredInfoMessage AS requiredInfoMessage, "
          + "t.requiredInfoUpdates AS requiredInfoUpdates, "
          + "t.instructions AS instructions, t.fields AS fields";

  @NotNull
  Optional<JdbcSep6Transaction> findById(@NonNull String id);

  JdbcSep6Transaction findOneByTransactionId(String transactionId);

  JdbcSep6Transaction findOneByStellarTransactionId(String stellarTransactionId);

  JdbcSep6Transaction findOneByExternalTransactionId(String externalTransactionId);

  List<JdbcSep6Transaction> findAllByWithdrawAnchorAccountAndMemoAndStatus(
      String withdrawAnchorAccount, String memo, String status);

  /**
   * Matches only transactions whose {@code webAuthAccountMemo} column is null — i.e. the caller's
   * SEP-10 token carried no memo, whether the token's subject was a bare {@code G...} account or a
   * muxed {@code M...} account (muxed callers never populate this column; their disambiguator lives
   * in the {@code webAuthAccount} value itself). Use {@link #findTransactionsWithMemoAndFilters}
   * for a memo-scoped caller — the two are not interchangeable: a caller's memo (or lack of one) is
   * part of their identity, so mixing them would leak transactions across users sharing the same
   * underlying Stellar account.
   */
  @Query(
      "SELECT "
          + LIST_SELECT
          + " FROM JdbcSep6Transaction t WHERE t.webAuthAccount = :account"
          + " AND t.webAuthAccountMemo IS NULL"
          + " AND t.requestAssetCode = :assetCode"
          + " AND (:kind IS NULL OR t.kind = :kind)"
          + " AND t.startedAt > :noOlderThan"
          + " AND t.startedAt < :olderThan"
          + " ORDER BY t.startedAt DESC")
  List<Tuple> findTransactionsWithFilters(
      @Param("account") String account,
      @Param("assetCode") String assetCode,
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
          + " FROM JdbcSep6Transaction t WHERE t.webAuthAccount = :account"
          + " AND t.webAuthAccountMemo = :accountMemo"
          + " AND t.requestAssetCode = :assetCode"
          + " AND (:kind IS NULL OR t.kind = :kind)"
          + " AND t.startedAt > :noOlderThan"
          + " AND t.startedAt < :olderThan"
          + " ORDER BY t.startedAt DESC")
  List<Tuple> findTransactionsWithMemoAndFilters(
      @Param("account") String account,
      @Param("accountMemo") String accountMemo,
      @Param("assetCode") String assetCode,
      @Param("kind") String kind,
      @Param("noOlderThan") Instant noOlderThan,
      @Param("olderThan") Instant olderThan,
      Pageable pageable);
}
