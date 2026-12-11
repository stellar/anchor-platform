package org.stellar.anchor.platform.service;

public enum AnchorMetrics {
  SEP6_TRANSACTION_OBSERVED("sep6.transaction.observed"),
  SEP24_TRANSACTION_OBSERVED("sep24.transaction.observed"),
  SEP31_TRANSACTION_OBSERVED("sep31.transaction.observed"),
  SEP31_TRANSACTION_DB("sep31.transaction.db"),
  SEP24_TRANSACTION_DB("sep24.transaction.db"),
  SEP6_TRANSACTION_DB("sep6.transaction.db"),
  PAYMENT_RECEIVED("payment.received"),
  PAYMENT_SENT("payment.sent"),
  PAYMENT_OBSERVER_AMBIGUOUS_ROUTING("payment_observer.ambiguous_routing"),
  PAYMENT_OBSERVER_AMOUNT_ASSET_MISMATCH("payment_observer.amount_asset_mismatch"),
  PAYMENT_OBSERVER_AMOUNT_INSUFFICIENT("payment_observer.amount_insufficient"),
  PAYMENT_OBSERVER_AMOUNT_TRUNCATED("payment_observer.amount_truncated"),
  PAYMENT_OBSERVER_EVENT_HELD("payment_observer.event_held"),
  PAYMENT_OBSERVER_EVENT_SKIPPED("payment_observer.event_skipped"),
  PAYMENT_OBSERVER_LOOKUP_FAILED("payment_observer.lookup_failed"),
  PAYMENT_OBSERVER_UNDERPAYMENT_CAPPED("payment_observer.underpayment_capped"),
  LOGGER("logger"),

  PLATFORM_RPC_TRANSACTION("platform_server.rpc_transaction"),

  // Metric Tags
  TAG_SEP31_STATUS_PENDING_STELLAR("pending_stellar"),
  TAG_SEP31_STATUS_PENDING_CUSTOMER("pending_customer_info_update"),
  TAG_SEP31_STATUS_PENDING_SENDER("pending_sender"),
  TAG_SEP31_STATUS_PENDING_RECEIVER("pending_receiver"),
  TAG_SEP31_STATUS_PENDING_EXTERNAL("pending_external"),
  TAG_SEP31_STATUS_COMPLETED("completed"),
  TAG_SEP31_STATUS_ERROR("error");

  private final String name;

  AnchorMetrics(String name) {
    this.name = name;
  }

  @Override
  public String toString() {
    return this.name;
  }
}
