package org.stellar.anchor.platform.event;

import lombok.SneakyThrows;
import org.stellar.anchor.config.event.EventConfig;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.platform.config.PropertyEventConfig;

public class DefaultEventService implements EventService {
  private final PropertyEventConfig eventConfig;

  public DefaultEventService(EventConfig eventConfig) {
    this.eventConfig = (PropertyEventConfig) eventConfig;
  }

  @Override
  @SneakyThrows
  public Session createSession(String sessionName, EventQueue eventQueue) {
    if (eventConfig.isEnabled()) {
      Session session;
      switch (eventConfig.getQueue().getType()) {
        case KAFKA:
          session = new KafkaSession(eventConfig.getQueue().getKafka(), sessionName, eventQueue);
          break;
        default:
          throw new RuntimeException("Unknown queue type");
      }
      return new AfterCommitEventSession(session);
    } else {
      return new NoOpSession();
    }
  }
}
