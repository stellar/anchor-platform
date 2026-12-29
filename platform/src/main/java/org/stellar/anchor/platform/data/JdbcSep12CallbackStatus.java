package org.stellar.anchor.platform.data;

import jakarta.persistence.*;
import java.io.Serializable;
import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** The last customer status delivered to a client's SEP-12 callback URL. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Entity
@IdClass(JdbcSep12CallbackStatus.Key.class)
@Table(
    name = "sep12_callback_status",
    indexes = {
      @Index(name = "idx_sep12_callback_status_delivered_at", columnList = "delivered_at")
    })
public class JdbcSep12CallbackStatus {
  @Id
  @Column(name = "client_name")
  String clientName;

  @Id
  @Column(name = "customer_id")
  String customerId;

  @Column(name = "status", nullable = false, length = 32)
  String status;

  @Column(name = "delivered_at", nullable = false)
  Instant deliveredAt;

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Key implements Serializable {
    String clientName;
    String customerId;
  }
}
