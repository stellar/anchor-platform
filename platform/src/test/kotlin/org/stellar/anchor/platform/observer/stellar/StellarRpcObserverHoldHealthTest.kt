package org.stellar.anchor.platform.observer.stellar

import io.micrometer.core.instrument.Metrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.io.IOException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.stellar.anchor.api.platform.HealthCheckStatus.GREEN
import org.stellar.anchor.api.platform.HealthCheckStatus.RED
import org.stellar.anchor.api.platform.HealthCheckStatus.YELLOW
import org.stellar.anchor.ledger.StellarRpc
import org.stellar.anchor.platform.config.PaymentObserverConfig.StellarPaymentObserverConfig
import org.stellar.anchor.platform.observer.PaymentListener
import org.stellar.anchor.platform.observer.stellar.AbstractPaymentObserver.ObserverStatus
import org.stellar.anchor.platform.service.AnchorMetrics
import org.stellar.anchor.util.Log
import org.stellar.sdk.SorobanServer
import org.stellar.sdk.exception.NetworkException
import org.stellar.sdk.responses.sorobanrpc.GetEventsResponse

/**
 * HackerOne #4287827: an event whose processing fails on every try (a SEP-31 row that cannot be
 * updated, a SAC lookup that keeps failing) held the RPC observer for good while `check()` stayed
 * GREEN. The observer still never skips the event; only its health shows the hold.
 */
class StellarRpcObserverHoldHealthTest {
  private lateinit var observer: StellarRpcPaymentObserver
  private lateinit var registry: SimpleMeterRegistry

  @BeforeEach
  fun setUp() {
    val stellarRpc = mockk<StellarRpc>(relaxed = true)
    val sorobanServer = mockk<SorobanServer>(relaxed = true)
    every { stellarRpc.sorobanServer } returns sorobanServer
    every { stellarRpc.getSorobanServer() } returns sorobanServer
    observer =
      spyk(
        StellarRpcPaymentObserver(
          stellarRpc,
          StellarPaymentObserverConfig().apply {
            silenceCheckInterval = 60
            silenceTimeout = 300
            silenceTimeoutRetries = 3
            initialStreamBackoffTime = 1000
            maxStreamBackoffTime = 10000
            initialEventBackoffTime = 500
            maxEventBackoffTime = 5000
          },
          emptyList<PaymentListener>(),
          mockk(relaxed = true),
          mockk(relaxed = true),
          MockSacToAssetMapper(),
          mockk(relaxed = true),
        ),
        recordPrivateCalls = true,
      )
    observer.setStatus(ObserverStatus.RUNNING)
    every { observer["shouldProcess"](any<GetEventsResponse.EventInfo>()) } answers
      {
        StellarRpcPaymentObserver.ShouldProcessResult.builder()
          .event(firstArg())
          .shouldProcess(true)
          .build()
      }
    registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
  }

  @AfterEach
  fun tearDown() {
    Metrics.removeRegistry(registry)
  }

  private fun eventWithId(id: String): GetEventsResponse.EventInfo {
    val event = mockk<GetEventsResponse.EventInfo>(relaxed = true)
    every { event.id } returns id
    every { event.transactionHash } returns "hash-$id"
    return event
  }

  private fun failEvery(ex: Exception) {
    every { observer.processTransferEvent(any()) } throws ex
  }

  private fun hold(event: GetEventsResponse.EventInfo, times: Int) =
    repeat(times) { assertNull(observer.processEvents(listOf(event), "END")) }

  private fun held() =
    registry.counter(AnchorMetrics.PAYMENT_OBSERVER_EVENT_HELD.toString()).count()

  // NUL-10

  @Test
  fun `the health stays GREEN after 4 holds of the same event and is YELLOW at the 5th`() {
    val e1 = eventWithId("e1")
    failEvery(IOException("row cannot be updated"))

    hold(e1, 4)
    assertEquals(GREEN, observer.check().status)
    hold(e1, 1)
    assertEquals(YELLOW, observer.check().status)
  }

  // NUL-11

  @Test
  fun `the health stays YELLOW after 19 holds of the same event and is RED at the 20th`() {
    val e1 = eventWithId("e1")
    failEvery(IOException("row cannot be updated"))

    hold(e1, 19)
    assertEquals(YELLOW, observer.check().status)
    hold(e1, 1)
    assertEquals(RED, observer.check().status)
  }

  @Test
  fun `a network error counts as a hold like an IOException`() {
    val e1 = eventWithId("e1")
    failEvery(NetworkException(401, "lookup refused"))

    hold(e1, 5)
    assertEquals(YELLOW, observer.check().status)
  }

  // NUL-12

  @Test
  fun `a poll that processes the held event brings GREEN back and restarts the count`() {
    val e1 = eventWithId("e1")
    failEvery(IOException("row cannot be updated"))
    hold(e1, 20)
    assertEquals(RED, observer.check().status)

    every { observer.processTransferEvent(any()) } returns Unit
    assertEquals("END", observer.processEvents(listOf(e1), "END"))
    assertEquals(GREEN, observer.check().status)

    failEvery(IOException("row cannot be updated"))
    hold(e1, 4)
    assertEquals(GREEN, observer.check().status)
  }

  @Test
  fun `an empty batch brings GREEN back`() {
    val e1 = eventWithId("e1")
    failEvery(IOException("row cannot be updated"))
    hold(e1, 5)
    assertEquals(YELLOW, observer.check().status)

    assertEquals("END", observer.processEvents(emptyList(), "END"))
    assertEquals(GREEN, observer.check().status)
  }

  @Test
  fun `a hold on a different event restarts the count at 1`() {
    val e1 = eventWithId("e1")
    val e2 = eventWithId("e2")
    failEvery(IOException("row cannot be updated"))
    hold(e1, 4)

    // The batch moves past e1 and holds on e2: the observer progressed, so the count is 1.
    every { observer.processTransferEvent(any()) } answers
      {
        if (firstArg<StellarRpcPaymentObserver.ShouldProcessResult>().event === e2)
          throw IOException("row cannot be updated")
      }
    assertEquals("e1", observer.processEvents(listOf(e1, e2), "END"))
    failEvery(IOException("row cannot be updated"))
    hold(e2, 3)
    assertEquals(GREEN, observer.check().status)
    hold(e2, 1)
    assertEquals(YELLOW, observer.check().status)
  }

  // NUL-13

  @Test
  fun `each hold counts in the metric, keeps the cursor and leaves the status RUNNING`() {
    val e1 = eventWithId("e1")
    failEvery(IOException("row cannot be updated"))

    hold(e1, 20)

    assertEquals(20.0, held())
    assertEquals(ObserverStatus.RUNNING, observer.getStatus())
  }

  @Test
  fun `one ERROR line is logged when the count reaches 5 and one when it reaches 20`() {
    val e1 = eventWithId("e1")
    failEvery(IOException("row cannot be updated"))
    val degraded = mutableListOf<List<Any?>>()
    mockkStatic(Log::class)
    try {
      every { Log.errorF(any(), *anyVararg()) } answers
        {
          val message = firstArg<String>()
          if (message.contains("held")) {
            @Suppress("UNCHECKED_CAST") degraded.add((args[1] as Array<Any?>).toList())
          }
        }
      hold(e1, 25)
    } finally {
      unmockkStatic(Log::class)
    }

    assertEquals(
      listOf(listOf<Any?>("hash-e1", 5, "YELLOW"), listOf<Any?>("hash-e1", 20, "RED")),
      degraded
    )
  }
}
