package org.stellar.anchor.platform.configurator;

import static org.stellar.anchor.util.Log.info;

import java.util.List;
import lombok.SneakyThrows;
import org.jetbrains.annotations.NotNull;
import org.springframework.context.ConfigurableApplicationContext;
import org.stellar.anchor.api.exception.InvalidConfigException;

public class EventProcessorConfigManager extends ConfigManager {
  private static final EventProcessorConfigManager configManager =
      new EventProcessorConfigManager();

  private EventProcessorConfigManager() {}

  public static EventProcessorConfigManager getInstance() {
    return configManager;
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
            new EventProcessorConfigAdapter()));
  }
}

class EventProcessorConfigAdapter extends SpringConfigAdapter {
  @Override
  void updateSpringEnv(ConfigMap config) throws InvalidConfigException {
    copy(config, "event_processor.context_path", "server.servlet.context-path");
    copy(config, "event_processor.port", "server.port");
    // Each open connection holds heap before any request is read (HackerOne #4269400).
    copy(config, "event_processor.max_connections", "server.tomcat.max-connections");
    // Unread pipelined answers hold a worker in the write (HackerOne #4296477).
    copy(
        config, "event_processor.max_keep_alive_requests", "server.tomcat.max-keep-alive-requests");
    set("spring.mvc.converters.preferred-json-mapper", "gson");
    // No server serves static files. Spring Boot's default resource handler would build a URL from
    // the text before a ":/" in any unmatched path and, with java.protocol.handler.pkgs set,
    // keep that text on the heap for good (HackerOne #4245484).
    set("spring.web.resources.add-mappings", false);

    // Enable the management server for Spring Actuator
    copy(config, "event_processor.management_server_port", "management.server.port");
    set("management.endpoints.enabled-by-default", true);
    if (config.getBoolean("metrics.enabled")) {
      set("management.endpoints.web.exposure.include", "health,info,prometheus");
    } else {
      set("management.endpoints.web.exposure.include", "health,info");
    }
  }

  @Override
  void validate(ConfigMap config) throws InvalidConfigException {
    requirePositiveInt(config, "event_processor.max_connections");
    requirePositiveInt(config, "event_processor.max_keep_alive_requests");
  }
}
