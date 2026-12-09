package org.stellar.anchor.api.exception;

/**
 * A ledger answer (Horizon or RPC) was refused because it is larger than the configured limit. It
 * is a {@link LedgerDecodeException}: the answer never shrinks, so the payment observers skip the
 * operation instead of holding the cursor on it.
 */
public class LedgerResponseTooLargeException extends LedgerDecodeException {
  public LedgerResponseTooLargeException(String message, Exception cause) {
    super(message, cause);
  }
}
