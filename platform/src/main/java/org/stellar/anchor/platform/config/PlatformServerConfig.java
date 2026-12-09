package org.stellar.anchor.platform.config;

import lombok.Data;

@Data
public class PlatformServerConfig {
  String contextPath;
  long maxRequestBodySize;
  long maxFormBodySize;
  long requestBodyReadTimeoutSeconds;
  int maxPatchRecords;
  int maxJsonNodes;
  int maxJsonDepth;
  PropertySecretConfig secretConfig;

  public PlatformServerConfig(PropertySecretConfig secretConfig) {
    this.secretConfig = secretConfig;
  }
}
