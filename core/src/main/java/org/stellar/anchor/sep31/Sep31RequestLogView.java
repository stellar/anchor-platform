package org.stellar.anchor.sep31;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest;

/**
 * A view of a SEP-31 {@code POST /transactions} request that is safe to write to the log.
 *
 * <p>The log helper serializes whatever it is given with Gson, which writes each control character
 * as a six-character escape. The request carries free strings that nothing bounds before the fee
 * step, so logging the request object lets a one-megabyte value cost tens of megabytes of heap per
 * request. The view holds an explicit allowlist of the non-identifying parameters, each cut at
 * {@link #MAX_VALUE_LENGTH} characters, so what reaches the log is bounded whatever the request
 * holds, and a field added to the request later is not logged until it is added here.
 */
public final class Sep31RequestLogView {
  static final int MAX_VALUE_LENGTH = 200;

  /** The request fields the view carries. */
  static final Set<String> LOGGED_FIELDS =
      Set.of(
          "amount",
          "assetCode",
          "assetIssuer",
          "destinationAsset",
          "quoteId",
          "fundingMethod",
          "lang",
          "refundMemoType");

  /** The request fields the view never carries. */
  static final Set<String> EXCLUDED_FIELDS =
      Set.of("senderId", "receiverId", "refundMemo", "fields", "requestClientIpAddress");

  private final Map<String, String> values = new LinkedHashMap<>();

  private Sep31RequestLogView(Sep31PostTransactionRequest request) {
    if (request == null) {
      return;
    }
    put("amount", request.getAmount());
    put("asset_code", request.getAssetCode());
    put("asset_issuer", request.getAssetIssuer());
    put("destination_asset", request.getDestinationAsset());
    put("quote_id", request.getQuoteId());
    put("funding_method", request.getFundingMethod());
    put("lang", request.getLang());
    put("refund_memo_type", request.getRefundMemoType());
  }

  public static Sep31RequestLogView from(Sep31PostTransactionRequest request) {
    return new Sep31RequestLogView(request);
  }

  private void put(String name, String value) {
    if (value == null) {
      return;
    }
    values.put(
        name,
        value.length() > MAX_VALUE_LENGTH
            ? value.substring(0, MAX_VALUE_LENGTH) + "...(length " + value.length() + ")"
            : value);
  }
}
