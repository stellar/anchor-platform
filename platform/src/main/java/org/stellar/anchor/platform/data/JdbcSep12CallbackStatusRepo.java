package org.stellar.anchor.platform.data;

import java.time.Instant;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface JdbcSep12CallbackStatusRepo
    extends CrudRepository<JdbcSep12CallbackStatus, JdbcSep12CallbackStatus.Key> {

  /**
   * {@code delivered_at} holds UTC wall-clock time, so the instant is bound rather than read from
   * the database, whose clock follows the JVM's default time zone.
   */
  @Transactional
  @Modifying
  @Query("DELETE FROM JdbcSep12CallbackStatus s WHERE s.deliveredAt < :before")
  int deleteDeliveredBefore(@Param("before") Instant before);
}
