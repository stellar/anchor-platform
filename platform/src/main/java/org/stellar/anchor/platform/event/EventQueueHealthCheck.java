package org.stellar.anchor.platform.event;

import static org.stellar.anchor.api.platform.HealthCheckStatus.*;
import static org.stellar.anchor.healthcheck.HealthCheckable.Tags.ALL;
import static org.stellar.anchor.healthcheck.HealthCheckable.Tags.KAFKA;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.AllArgsConstructor;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.jetbrains.annotations.NotNull;
import org.stellar.anchor.api.platform.HealthCheckResult;
import org.stellar.anchor.api.platform.HealthCheckStatus;
import org.stellar.anchor.healthcheck.HealthCheckable;
import org.stellar.anchor.platform.utils.DaemonExecutors;
import org.stellar.anchor.util.Log;

/**
 * Reports whether the Kafka brokers of the event queue answer.
 *
 * <p>Kafka is asked in the background and {@link #check()} returns the last answer: /health is
 * public, so a request must not cost a call to Kafka or wait for one.
 */
public class EventQueueHealthCheck implements HealthCheckable {
  static final Duration CHECK_INTERVAL = Duration.ofSeconds(15);
  static final Duration CHECK_TIMEOUT = Duration.ofSeconds(10);

  private final Callable<AdminClient> clientFactory;
  private final Duration interval;
  private final Duration timeout;
  private final ScheduledExecutorService scheduler = DaemonExecutors.newScheduledThreadPool(1);
  private AdminClient client = null;
  // YELLOW until the first check finishes.
  private volatile HealthCheckStatus status = YELLOW;

  public EventQueueHealthCheck(KafkaSession session) {
    this(session::createAdminClient, CHECK_INTERVAL, CHECK_TIMEOUT);
  }

  EventQueueHealthCheck(Callable<AdminClient> clientFactory, Duration interval, Duration timeout) {
    this.clientFactory = clientFactory;
    this.interval = interval;
    this.timeout = timeout;
  }

  public void start() {
    scheduler.scheduleWithFixedDelay(
        this::checkConnection, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  public void stop() throws InterruptedException {
    scheduler.shutdownNow();
    scheduler.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS);
    closeClient();
  }

  void checkConnection() {
    try {
      if (client == null) {
        client = clientFactory.call();
      }
      int timeoutMs = (int) timeout.toMillis();
      client
          .describeCluster(new DescribeClusterOptions().timeoutMs(timeoutMs))
          .nodes()
          .get(timeoutMs, TimeUnit.MILLISECONDS);
      if (status == RED) {
        Log.info("The event queue is reachable again.");
      }
      status = GREEN;
    } catch (InterruptedException ex) {
      // The server is stopping.
      Thread.currentThread().interrupt();
    } catch (Throwable ex) {
      // Anything thrown from here would cancel the next checks and freeze the last status.
      if (status != RED) {
        Log.errorEx("The event queue is not reachable.", ex);
      }
      status = RED;
      // A client keeps the broker addresses it learned, which may be gone after an outage.
      closeClient();
    }
  }

  private void closeClient() {
    if (client != null) {
      client.close(Duration.ZERO);
      client = null;
    }
  }

  @Override
  public String getName() {
    return "event_queue";
  }

  /**
   * Not tagged EVENT, the tag of the payment observers: a liveness probe must be able to check the
   * observer and leave the queue out, because a restart does not bring Kafka back.
   */
  @Override
  public List<Tags> getTags() {
    return List.of(ALL, KAFKA);
  }

  @Override
  public HealthCheckResult check() {
    return new EventQueueHealthCheckResult(getName(), status);
  }

  @Override
  public int compareTo(@NotNull HealthCheckable other) {
    return this.getName().compareTo(other.getName());
  }

  /** The response is public, so it carries the status only. The cause is in the log. */
  @AllArgsConstructor
  static class EventQueueHealthCheckResult implements HealthCheckResult {
    private final transient String name;
    private final HealthCheckStatus status;

    @Override
    public String name() {
      return name;
    }

    @Override
    public List<HealthCheckStatus> getStatuses() {
      return List.of(status);
    }

    @Override
    public HealthCheckStatus getStatus() {
      return status;
    }
  }
}
