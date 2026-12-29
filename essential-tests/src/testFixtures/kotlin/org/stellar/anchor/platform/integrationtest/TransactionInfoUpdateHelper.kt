package org.stellar.anchor.platform.integrationtest

import java.io.IOException
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.rpc.method.RequestTransactionInfoUpdateRequest
import org.stellar.anchor.api.rpc.method.RpcMethod.REQUEST_TRANSACTION_INFO_UPDATE
import org.stellar.anchor.apiclient.PlatformApiClient

/**
 * Moves a SEP-6 or SEP-31 transaction into `pending_transaction_info_update`, as a business server
 * does. A transaction that was just created may still be changed by an event of the reference
 * server, which makes the platform refuse this call with "Transaction was modified by another
 * request", so that answer is retried.
 */
internal fun PlatformApiClient.requestTransactionInfoUpdate(
  txId: String,
  fieldNames: List<String>,
  fieldMetadata: Map<String, AssetInfo.Field>? = null,
  message: String? = null,
) {
  val request =
    RequestTransactionInfoUpdateRequest.builder()
      .transactionId(txId)
      .requiredInfoUpdates(fieldNames)
      .requiredInfoUpdatesFields(fieldMetadata)
      .message(message)
      .build()

  var attempt = 0
  while (true) {
    try {
      sendRpcNotification(REQUEST_TRANSACTION_INFO_UPDATE, request)
      return
    } catch (ex: IOException) {
      attempt++
      if (attempt >= 5 || ex.message?.contains("modified by another request") != true) {
        throw ex
      }
      Thread.sleep(500)
    }
  }
}
