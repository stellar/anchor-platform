package org.stellar.anchor.util;

/**
 * Shared constants for bounding transaction list queries across SEP-6 and SEP-24.
 *
 * <p>These limits apply to the client-facing SEP API endpoints (e.g. GET /sep24/transactions, GET
 * /sep6/transactions) which use cursor-based pagination via {@code paging_id}.
 *
 * <p>Not to be confused with {@link TransactionsParams}, which provides offset-based pagination
 * (pageNumber/pageSize) for the internal Platform API (GET /transactions).
 */
public final class TransactionQueryLimits {
  private TransactionQueryLimits() {}

  /** Default number of transactions returned when no limit is specified. */
  public static final int DEFAULT_LIMIT = 100;

  /**
   * Maximum number of transactions that can be returned in a single query. A {@code limit} above it
   * is clamped to it. Every listed row costs a conversion and a signed {@code more_info_url}, so
   * one request is not allowed to ask for more than a default page (HackerOne #4294093, #4294201).
   */
  public static final int MAX_LIMIT = 100;

  /**
   * Longest {@code paging_id} or {@code no_older_than} a listing request may carry. The transaction
   * id columns are {@code VARCHAR(255)}, so no stored id is longer, and the longest date {@code
   * ZonedDateTime.parse} accepts is 78 characters.
   */
  public static final int MAX_CURSOR_PARAM_LENGTH = 255;

  /**
   * Whether {@code value} is longer than {@link #MAX_CURSOR_PARAM_LENGTH}. A {@code null} value is
   * not too long.
   */
  public static boolean exceedsCursorLimit(String value) {
    return value != null && value.length() > MAX_CURSOR_PARAM_LENGTH;
  }
}
