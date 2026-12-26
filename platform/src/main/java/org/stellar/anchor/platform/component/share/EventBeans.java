package org.stellar.anchor.platform.component.share;

import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.event.EventService.EventQueue;
import org.stellar.anchor.platform.config.PropertyEventConfig;
import org.stellar.anchor.platform.event.DefaultEventService;
import org.stellar.anchor.platform.event.EventQueueHealthCheck;
import org.stellar.anchor.platform.event.KafkaSession;

@Configuration
public class EventBeans {
  /**********************************
   * Event configurations
   */
  @Bean
  @ConfigurationProperties(prefix = "events")
  PropertyEventConfig eventConfig() {
    return new PropertyEventConfig();
  }

  @Bean
  public EventService eventService(PropertyEventConfig eventConfig) {
    return new DefaultEventService(eventConfig);
  }

  /** Kafka is the only queue type that {@link DefaultEventService} can open. */
  @Bean(initMethod = "start", destroyMethod = "stop")
  @ConditionalOnExpression(
      "${events.enabled:false} and '${events.queue.type:}'.equalsIgnoreCase('kafka')")
  EventQueueHealthCheck eventQueueHealthCheck(PropertyEventConfig eventConfig) throws IOException {
    return new EventQueueHealthCheck(
        new KafkaSession(
            eventConfig.getQueue().getKafka(), "health-check", EventQueue.TRANSACTION));
  }
}
