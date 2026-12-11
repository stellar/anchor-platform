package org.stellar.anchor.platform.data

import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.stellar.anchor.api.shared.StellarTransaction
import org.stellar.anchor.util.GsonUtils

/**
 * Seeding helpers for the PostgreSQL tests of the SEP-24 and SEP-6 transaction lists (ANCHOR-1669,
 * HackerOne #4294093 and #4294201).
 */
internal object SepListTestSupport {
  /** The reporter's attack rows: 100 recorded Stellar transactions of 8,048-character envelopes. */
  const val RECORDED_TRANSACTIONS = 100
  const val ENVELOPE_LENGTH = 8048

  /** The `stellar_transactions` of one attack row. */
  fun heavyStellarTransactions(): List<StellarTransaction> =
    (1..RECORDED_TRANSACTIONS).map {
      StellarTransaction.builder()
        .id("%064d".format(it))
        .memo("memo-$it")
        .memoType("text")
        .createdAt(Instant.parse("2026-01-01T00:00:00Z"))
        .envelope("A".repeat(ENVELOPE_LENGTH))
        .payments(emptyList())
        .build()
    }

  /**
   * The `stellar_transactions` JSON of one attack row (about 0.85 MB), with the property names
   * Hibernate's Jackson mapper writes and reads (`memoType`, `createdAt`).
   */
  val heavyStellarTransactionsJson: String by lazy {
    GsonUtils.getInstance()
      .toJson(heavyStellarTransactions())
      .replace("\"memo_type\"", "\"memoType\"")
      .replace("\"created_at\"", "\"createdAt\"")
  }

  /**
   * Inserts [count] rows of [account] (and [memo]) into [table], row `i` started `i` seconds ago,
   * so `{idPrefix}1` is the newest. Every row asks for USDC deposits. [stellarTransactions], when
   * given, is stored in the `stellar_transactions` column of every row.
   */
  fun insertRows(
    jdbc: JdbcTemplate,
    table: String,
    idPrefix: String,
    account: String,
    count: Int,
    memo: String? = null,
    stellarTransactions: String? = null,
  ) {
    jdbc.update(
      """
      INSERT INTO $table (id, transaction_id, web_auth_account, web_auth_account_memo,
                          request_asset_code, kind, status, started_at, stellar_transactions)
      SELECT ? || i, ? || i, ?, ?, 'USDC', 'deposit', 'completed',
             now() - (i || ' seconds')::interval, CAST(? AS json)
      FROM generate_series(1, ?) AS i
      """,
      idPrefix,
      idPrefix,
      account,
      memo,
      stellarTransactions,
      count,
    )
  }
}
