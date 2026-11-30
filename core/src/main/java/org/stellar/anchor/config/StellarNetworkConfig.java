package org.stellar.anchor.config;

@SuppressWarnings("SameReturnValue")
public interface StellarNetworkConfig {
  ProviderType getType();

  String getNetwork();

  String getStellarNetworkPassphrase();

  String getHorizonUrl();

  String getRpcUrl();

  RpcAuthConfig getRpcAuth();

  /** The default for {@link #getMaxResponseBytes()}: 16 MiB. */
  long DEFAULT_MAX_RESPONSE_BYTES = 16L * 1024 * 1024;

  /**
   * The largest Horizon or RPC response body, in bytes, the platform reads. A larger answer is
   * refused without being read into memory.
   */
  default long getMaxResponseBytes() {
    return DEFAULT_MAX_RESPONSE_BYTES;
  }

  enum ProviderType {
    HORIZON,
    RPC,
  }
}
