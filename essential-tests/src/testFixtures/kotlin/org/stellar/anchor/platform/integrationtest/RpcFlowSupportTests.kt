package org.stellar.anchor.platform.integrationtest

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.stellar.anchor.api.platform.GetTransactionResponse
import org.stellar.anchor.api.sep.SepTransactionStatus
import org.stellar.anchor.api.sep.SepTransactionStatus.PENDING_ANCHOR
import org.stellar.anchor.api.sep.SepTransactionStatus.PENDING_USR_TRANSFER_START
import org.stellar.anchor.api.shared.StellarTransaction

/**
 * Pins how the Platform API flows share a payment with the payment observer, and what a refused RPC
 * prints. The races happen only now and then on a running stack, so they are played here.
 *
 * Needs no running stack.
 */
class RpcFlowSupportTests {
  private val hash = "a".repeat(64)
  private val conflict =
    refused(
      "Transaction was modified by another request. Please re-read the transaction state and retry if appropriate."
    )
  private val wrongStatus =
    refused("RPC method[notify_onchain_funds_received] is not supported. Status[pending_anchor]")
  private val accepted: JsonElement =
    JsonParser.parseString("""{"id": "2", "result": {"status": "pending_anchor"}}""")

  private fun refused(message: String, id: String = "2"): JsonElement =
    JsonParser.parseString("""{"id": "$id", "error": {"code": -32603, "message": "$message"}}""")

  private fun transaction(status: SepTransactionStatus, vararg hashes: String) =
    GetTransactionResponse().apply {
      this.status = status
      stellarTransactions = hashes.map { StellarTransaction.builder().id(it).build() }
    }

  private var sent = 0
  private var read = 0

  /** Answers with [responses] and [transactions] in order, then keeps giving the last one. */
  private fun send(
    vararg responses: JsonElement,
    transactions: List<GetTransactionResponse>,
    timeoutMillis: Long = 5_000,
  ): JsonElement? =
    sendFundsReceivedOrAcceptObserver(
      hash = hash,
      statusBefore = PENDING_USR_TRANSFER_START,
      send = { responses[minOf(sent++, responses.size - 1)] },
      readTransaction = { transactions[minOf(read++, transactions.size - 1)] },
      timeoutMillis = timeoutMillis,
      pollMillis = 1,
    )

  @Test
  fun `an accepted request is sent once`() {
    val response = send(accepted, transactions = listOf(transaction(PENDING_ANCHOR, hash)))

    assertEquals(accepted, response)
    assertEquals(1, sent)
  }

  @Test
  fun `a version conflict is sent again even when the observer recorded the hash`() {
    val underpaid = transaction(PENDING_USR_TRANSFER_START, hash)

    val response = send(conflict, conflict, accepted, transactions = listOf(underpaid))

    assertEquals(accepted, response)
    assertEquals(3, sent)
  }

  @Test
  fun `the observer stands in when it recorded the hash and moved the status`() {
    val response =
      send(conflict, wrongStatus, transactions = listOf(transaction(PENDING_ANCHOR, hash)))

    assertNull(response)
    assertEquals(2, sent)
  }

  @Test
  fun `a recorded hash with the status unchanged does not stand in for the request`() {
    val underpaid = transaction(PENDING_USR_TRANSFER_START, hash)

    assertEquals(
      wrongStatus,
      send(wrongStatus, transactions = listOf(underpaid), timeoutMillis = 50)
    )
  }

  @Test
  fun `a moved status without the hash does not stand in for the request`() {
    val moved = transaction(PENDING_ANCHOR, "b".repeat(64))

    assertEquals(wrongStatus, send(wrongStatus, transactions = listOf(moved), timeoutMillis = 50))
  }

  @Test
  fun `the observer stands in when it moves the status after the refusal`() {
    val before = transaction(PENDING_USR_TRANSFER_START)

    val response =
      send(wrongStatus, transactions = listOf(before, before, transaction(PENDING_ANCHOR, hash)))

    assertNull(response)
    assertEquals(3, read)
  }

  @Test
  fun `a request still refused at the end of the wait returns the last refusal`() {
    val underpaid = transaction(PENDING_USR_TRANSFER_START, hash)

    val response = send(conflict, wrongStatus, transactions = listOf(underpaid), timeoutMillis = 50)

    assertEquals(wrongStatus, response)
  }

  @Test
  fun `an unexpected refusal names the request and the platform's message`() {
    val expected =
      JsonParser.parseString("""[{"id": "1", "result": {}}, {"id": "2", "result": {}}]""")
    val actual = JsonParser.parseString("""[{"id": "1", "result": {}}, $wrongStatus]""")

    assertEquals(
      listOf(
        "RPC request 2 was refused: RPC method[notify_onchain_funds_received] is not supported. Status[pending_anchor]"
      ),
      unexpectedRpcErrors(expected.asJsonArray, actual.asJsonArray),
    )
  }

  @Test
  fun `an expected refusal is not reported`() {
    val responses = JsonParser.parseString("[$wrongStatus]").asJsonArray

    assertEquals(emptyList<String>(), unexpectedRpcErrors(responses, responses))
  }
}
