package org.stellar.anchor.platform.integrationtest

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import org.stellar.anchor.api.platform.GetTransactionResponse
import org.stellar.anchor.api.sep.SepTransactionStatus

/** What RpcService answers when another writer saved the transaction first. */
private const val VERSION_CONFLICT_MESSAGE = "Transaction was modified by another request"

/**
 * Sends `notify_onchain_funds_received` for the payment with this hash while the payment observer
 * may be handling the same payment.
 *
 * The observer can do one of two things first. For a payment that covers the expected amount it
 * does the whole step, and the request is refused for the status: the observer's record then stands
 * in for the request, and this returns null. For a smaller payment it records the hash and leaves
 * the status as it is: the step is still to be done, and the request only lost the row version, so
 * it is sent again.
 *
 * Any other refusal is returned after [timeoutMillis], for the caller's assertion to report.
 */
internal fun sendFundsReceivedOrAcceptObserver(
  hash: String,
  statusBefore: SepTransactionStatus,
  send: () -> JsonElement,
  readTransaction: () -> GetTransactionResponse,
  timeoutMillis: Long = 30_000,
  pollMillis: Long = 500,
): JsonElement? {
  val deadline = System.currentTimeMillis() + timeoutMillis
  var response = send()
  while (true) {
    val error = rpcErrorMessage(response) ?: return response
    val lostRowVersion = error.contains(VERSION_CONFLICT_MESSAGE)
    if (!lostRowVersion) {
      val txn = readTransaction()
      val recorded = txn.stellarTransactions?.any { it.id == hash } == true
      if (recorded && txn.status != statusBefore) return null
    }
    if (System.currentTimeMillis() >= deadline) return response
    Thread.sleep(pollMillis)
    if (lostRowVersion) response = send()
  }
}

/** The refusals in [actual] that [expected] does not have, one line per request. */
internal fun unexpectedRpcErrors(expected: JsonArray, actual: JsonArray): List<String> {
  val expectedErrorIds = expected.filter { rpcErrorMessage(it) != null }.map { rpcId(it) }.toSet()
  return actual
    .filter { rpcErrorMessage(it) != null && rpcId(it) !in expectedErrorIds }
    .map { "RPC request ${rpcId(it)} was refused: ${rpcErrorMessage(it)}" }
}

private fun rpcId(response: JsonElement): String? = response.asJsonObject.get("id")?.asString

private fun rpcErrorMessage(response: JsonElement): String? =
  response.asJsonObject.get("error")?.let { it.asJsonObject.get("message")?.asString ?: "$it" }
