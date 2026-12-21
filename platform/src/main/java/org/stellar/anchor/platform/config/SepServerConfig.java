package org.stellar.anchor.platform.config;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;

@Data
public class SepServerConfig {
  List<String> trustedProxies = new ArrayList<>();
  long maxFormBodySize;
  long maxRequestBodySize;
  int maxParameterCount;
  int maxPartHeaderLines;
  int maxJsonNodes;
  int maxJsonDepth;
  long requestBodyReadTimeoutSeconds;
}
