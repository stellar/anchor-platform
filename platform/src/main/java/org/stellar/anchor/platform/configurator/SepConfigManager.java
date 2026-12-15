package org.stellar.anchor.platform.configurator;

import static org.stellar.anchor.util.Log.info;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import lombok.SneakyThrows;
import org.jetbrains.annotations.NotNull;
import org.springframework.context.ConfigurableApplicationContext;
import org.stellar.anchor.api.exception.InvalidConfigException;
import org.stellar.anchor.platform.utils.TrustedProxies;

public class SepConfigManager extends ConfigManager {
  private static final SepConfigManager sepConfigManager = new SepConfigManager();

  private SepConfigManager() {}

  public static SepConfigManager getInstance() {
    return sepConfigManager;
  }

  @SneakyThrows
  @Override
  public void initialize(@NotNull ConfigurableApplicationContext applicationContext) {
    // Read configuration from system environment variables, configuration file, and default values
    info("Read and process configurations");
    configMap = processConfigurations(applicationContext);

    // Make sure no secret is leaked.
    sanitize(configMap);

    // Send values to Spring
    sendToSpring(
        applicationContext,
        configMap,
        List.of(
            new SentryConfigAdapter(),
            new LogConfigAdapter(),
            new DataConfigAdapter(),
            new SepServerConfigAdapter()));
  }
}

class SepServerConfigAdapter extends SpringConfigAdapter {
  @Override
  void updateSpringEnv(ConfigMap config) throws InvalidConfigException {
    copy(config, "sep_server.context_path", "server.servlet.context-path");
    copy(config, "sep_server.port", "server.port");
    // Each open connection holds heap before any request is read (HackerOne #4269400).
    copy(config, "sep_server.max_connections", "server.tomcat.max-connections");
    // Unread pipelined answers hold a worker in the write (HackerOne #4296477).
    copy(config, "sep_server.max_keep_alive_requests", "server.tomcat.max-keep-alive-requests");
    set("server.forward-headers-strategy", "none");
    set("spring.mvc.converters.preferred-json-mapper", "gson");
    // No server serves static files. Spring Boot's default resource handler would build a URL from
    // the text before a ":/" in any unmatched path and, with java.protocol.handler.pkgs set,
    // keep that text on the heap for good (HackerOne #4245484).
    set("spring.web.resources.add-mappings", false);
    // Enable the management server for Spring Actuator
    copy(config, "sep_server.management_server_port", "management.server.port");
    set("management.endpoints.enabled-by-default", true);
    if (config.getBoolean("metrics.enabled")) {
      set("management.endpoints.web.exposure.include", "health,info,prometheus");
    } else {
      set("management.endpoints.web.exposure.include", "health,info");
    }
  }

  @Override
  void validate(ConfigMap config) throws InvalidConfigException {
    requirePositiveInt(config, "sep_server.max_connections");
    requirePositiveInt(config, "sep_server.max_keep_alive_requests");
    TrustedProxies.parse(trustedProxyEntries(config));
  }

  /** The entries in either spelling: a comma-separated value or an indexed list. */
  static List<String> trustedProxyEntries(ConfigMap config) {
    String key = "sep_server.trusted_proxies";
    List<String> entries = new ArrayList<>();
    for (String name : config.names()) {
      if (name.equals(key) || name.startsWith(key + "[")) {
        entries.addAll(Arrays.asList(config.getString(name).split(",")));
      }
    }
    return entries;
  }
}
