package org.stellar.anchor.platform.data;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import org.stellar.anchor.util.Log;

/**
 * Remembers the last customer status delivered to each client, so that the SEP-12 callback is sent
 * once per status change. Old rows are purged while recording, at most once per {@link
 * #PURGE_INTERVAL}; a purged customer only gets one extra callback if its status is reported again.
 */
@RequiredArgsConstructor
public class JdbcSep12CallbackStatusStore {
  static final Duration RETENTION = Duration.ofDays(90);
  static final Duration PURGE_INTERVAL = Duration.ofHours(1);

  private final JdbcSep12CallbackStatusRepo repo;
  private final Clock clock;
  private final AtomicReference<Instant> lastPurge = new AtomicReference<>(Instant.EPOCH);

  /**
   * Whether {@code status} still has to be delivered, that is, whether it differs from the last one
   * delivered to the client for the customer. If it does, the last one is forgotten before the
   * delivery: a client may process a callback and still answer with an error, and then a return to
   * the earlier status is a change it must hear about.
   */
  public boolean beginDelivery(String clientName, String customerId, String status) {
    JdbcSep12CallbackStatus.Key key = new JdbcSep12CallbackStatus.Key(clientName, customerId);
    JdbcSep12CallbackStatus last = repo.findById(key).orElse(null);
    if (last == null) return true;
    if (last.getStatus().equals(status)) return false;
    repo.deleteById(key);
    return true;
  }

  public void recordDelivered(String clientName, String customerId, String status) {
    Instant now = clock.instant();
    repo.save(new JdbcSep12CallbackStatus(clientName, customerId, status, now));
    purge(now);
  }

  private void purge(Instant now) {
    Instant last = lastPurge.get();
    if (now.isBefore(last.plus(PURGE_INTERVAL)) || !lastPurge.compareAndSet(last, now)) return;
    try {
      int deleted = repo.deleteDeliveredBefore(now.minus(RETENTION));
      Log.debugF("Purged {} SEP-12 callback statuses", deleted);
    } catch (RuntimeException ex) {
      Log.warnF("Failed to purge the SEP-12 callback statuses: {}", ex.getMessage());
    }
  }
}
