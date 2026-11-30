package org.stellar.anchor.ledger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.stellar.anchor.ledger.LedgerTransaction.*;
import static org.stellar.anchor.util.Log.*;
import static org.stellar.sdk.xdr.CryptoKeyType.KEY_TYPE_ED25519;
import static org.stellar.sdk.xdr.HostFunctionType.HOST_FUNCTION_TYPE_INVOKE_CONTRACT;
import static org.stellar.sdk.xdr.OperationType.*;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.stellar.anchor.api.exception.LedgerException;
import org.stellar.anchor.api.exception.LedgerResponseTooLargeException;
import org.stellar.sdk.Address;
import org.stellar.sdk.StrKey;
import org.stellar.sdk.TOID;
import org.stellar.sdk.exception.BadRequestException;
import org.stellar.sdk.scval.Scv;
import org.stellar.sdk.xdr.*;

public class LedgerClientHelper {

  /**
   * Turns the refusal of {@link ResponseSizeLimitInterceptor}, which the SDK wraps, into a {@link
   * LedgerResponseTooLargeException}. Does nothing when {@code failure} is anything else.
   */
  static void throwIfResponseTooLarge(Throwable failure, String txnHash)
      throws LedgerResponseTooLargeException {
    ResponseSizeLimitInterceptor.ResponseTooLargeException refusal =
        ResponseSizeLimitInterceptor.findRefusal(failure);
    if (refusal != null) {
      throw new LedgerResponseTooLargeException(
          String.format(
              "The answer for transaction %s is larger than the limit of %d bytes",
              txnHash, refusal.getLimit()),
          refusal);
    }
  }

  /**
   * Convert a Stellar operation to a LedgerOperation.
   *
   * @param txSourceAccount the transaction-level source account, used when the operation does not
   *     set its own source account.
   * @param sequenceNumber the sequence number of the transaction
   * @param applicationOrder the application order of the transaction
   * @param opIndex the operation index of the transaction
   * @param op the operation to convert
   * @return the converted LedgerOperation
   * @throws LedgerException if the operation is null or malformed
   */
  static LedgerOperation convert(
      String txSourceAccount,
      Long sequenceNumber,
      Integer applicationOrder,
      int opIndex,
      Operation op,
      OperationResult opResult)
      throws LedgerException {
    if (op == null) {
      throw new LedgerException(
          "Malformed transaction detected. The operation is null. Please check the transaction.");
    }
    if (op.getBody() == null) {
      throw new LedgerException("Malformed transaction detected. The operation body is null.");
    }
    String operationId =
        String.valueOf(new TOID(sequenceNumber.intValue(), applicationOrder, opIndex).toInt64());
    String sourceAccount = resolveSourceAccount(op, txSourceAccount);
    return switch (op.getBody().getDiscriminant()) {
      case PAYMENT -> {
        PaymentOp payment = op.getBody().getPaymentOp();
        String toAddress =
            switch (payment.getDestination().getDiscriminant()) {
              case KEY_TYPE_ED25519 ->
                  StrKey.encodeEd25519PublicKey(payment.getDestination().getEd25519().getUint256());
              case KEY_TYPE_MUXED_ED25519 -> {
                try {
                  yield StrKey.encodeMed25519PublicKey(
                      payment.getDestination().getMed25519().toXdrByteArray());
                } catch (IOException ioex) {
                  throw new LedgerException(
                      "Failed to encode muxed account: " + payment.getDestination(), ioex);
                }
              }
              default -> {
                debugF("Unsupported payment destination type: {}", payment.getDestination());
                yield null;
              }
            };
        yield LedgerOperation.builder()
            .type(PAYMENT)
            .paymentOperation(
                LedgerPaymentOperation.builder()
                    .id(operationId)
                    .asset(payment.getAsset())
                    .amount(BigInteger.valueOf(payment.getAmount().getInt64()))
                    .from(sourceAccount)
                    .sourceAccount(sourceAccount)
                    .to(toAddress)
                    .build())
            .build();
      }
      case PATH_PAYMENT_STRICT_RECEIVE, PATH_PAYMENT_STRICT_SEND -> {
        Asset asset;
        Long amount;
        String toAddress;
        if (op.getBody().getDiscriminant() == PATH_PAYMENT_STRICT_RECEIVE) {
          asset = op.getBody().getPathPaymentStrictReceiveOp().getDestAsset();
          amount = op.getBody().getPathPaymentStrictReceiveOp().getDestAmount().getInt64();
          PathPaymentStrictReceiveOp payment = op.getBody().getPathPaymentStrictReceiveOp();
          toAddress =
              switch (payment.getDestination().getDiscriminant()) {
                case KEY_TYPE_ED25519 ->
                    StrKey.encodeEd25519PublicKey(
                        op.getBody()
                            .getPathPaymentStrictReceiveOp()
                            .getDestination()
                            .getEd25519()
                            .getUint256());
                case KEY_TYPE_MUXED_ED25519 -> {
                  try {
                    yield StrKey.encodeMed25519PublicKey(
                        payment.getDestination().getMed25519().toXdrByteArray());
                  } catch (IOException ioex) {
                    throw new LedgerException(
                        "Failed to encode muxed account: " + payment.getDestination(), ioex);
                  }
                }
                default -> {
                  debugF("Unsupported payment destination type: {}", payment.getDestination());
                  yield null;
                }
              };
        } else {
          asset = op.getBody().getPathPaymentStrictSendOp().getDestAsset();
          amount = extractStrictSendReceivedAmount(opResult, operationId);
          PathPaymentStrictSendOp payment = op.getBody().getPathPaymentStrictSendOp();
          toAddress =
              switch (payment.getDestination().getDiscriminant()) {
                case KEY_TYPE_ED25519 ->
                    StrKey.encodeEd25519PublicKey(
                        payment.getDestination().getEd25519().getUint256());
                case KEY_TYPE_MUXED_ED25519 -> {
                  try {
                    yield StrKey.encodeMed25519PublicKey(
                        payment.getDestination().getMed25519().toXdrByteArray());
                  } catch (IOException ioex) {
                    throw new LedgerException(
                        "Failed to encode muxed account: " + payment.getDestination(), ioex);
                  }
                }
                default -> {
                  debugF("Unsupported payment destination type: {}", payment.getDestination());
                  yield null;
                }
              };
        }
        yield LedgerOperation.builder()
            .type(
                switch (op.getBody().getDiscriminant()) {
                  case PATH_PAYMENT_STRICT_RECEIVE -> PATH_PAYMENT_STRICT_RECEIVE;
                  case PATH_PAYMENT_STRICT_SEND -> PATH_PAYMENT_STRICT_SEND;
                  default -> null;
                })
            .pathPaymentOperation(
                LedgerPathPaymentOperation.builder()
                    .type(op.getBody().getDiscriminant())
                    .id(operationId)
                    .asset(asset)
                    .amount(BigInteger.valueOf(amount))
                    .from(sourceAccount)
                    .to(toAddress)
                    .sourceAccount(sourceAccount)
                    .build())
            .build();
      }
      case INVOKE_HOST_FUNCTION -> {
        HostFunction hostFunction = op.getBody().getInvokeHostFunctionOp().getHostFunction();
        if (hostFunction.getDiscriminant() != HOST_FUNCTION_TYPE_INVOKE_CONTRACT) yield null;
        SCVal[] args = hostFunction.getInvokeContract().getArgs();
        if (args.length != 3
            || args[0].getDiscriminant() != SCValType.SCV_ADDRESS
            || args[1].getDiscriminant() != SCValType.SCV_ADDRESS
            || args[2].getDiscriminant() != SCValType.SCV_I128) {
          yield null;
        }
        SCAddress contractAddress = hostFunction.getInvokeContract().getContractAddress();
        SCVal from = args[0];
        SCVal to = args[1];
        SCVal amount = args[2];

        String contractId;
        String fromAddr;
        String toAddr;

        try {
          contractId = StrKey.encodeContract(contractAddress.getContractId().toXdrByteArray());
          fromAddr = getAddressOrContractId(from.getAddress());
          toAddr = getAddressOrContractId(to.getAddress());
        } catch (IOException ioex) {
          throw new LedgerException("Failed to encode contract address: " + contractAddress, ioex);
        }

        yield LedgerOperation.builder()
            .type(INVOKE_HOST_FUNCTION)
            .invokeHostFunctionOperation(
                LedgerInvokeHostFunctionOperation.builder()
                    .contractId(contractId)
                    .hostFunction(
                        hostFunction.getInvokeContract().getFunctionName().getSCSymbol().toString())
                    .id(operationId)
                    .amount(Scv.fromInt128(amount))
                    .from(fromAddr)
                    .to(toAddr)
                    .sourceAccount(sourceAccount)
                    .build())
            .build();
      }
      default -> null;
    };
  }

  /**
   * Resolve the account a payment is debited from. An operation may override the transaction-level
   * source account (e.g. channel accounts); when it does not, the transaction source applies. A
   * muxed operation source is reduced to its base G-address.
   *
   * @param op the operation
   * @param txSourceAccount the transaction-level source account
   * @return the operation-level source account if set, otherwise the transaction source account
   */
  private static String resolveSourceAccount(Operation op, String txSourceAccount) {
    org.stellar.sdk.xdr.MuxedAccount opSource = op.getSourceAccount();
    if (opSource == null) {
      return txSourceAccount;
    }
    return switch (opSource.getDiscriminant()) {
      case KEY_TYPE_ED25519 -> StrKey.encodeEd25519PublicKey(opSource.getEd25519().getUint256());
      case KEY_TYPE_MUXED_ED25519 ->
          StrKey.encodeEd25519PublicKey(opSource.getMed25519().getEd25519().getUint256());
      default -> txSourceAccount;
    };
  }

  /**
   * Extract the amount actually received by the destination of a PATH_PAYMENT_STRICT_SEND
   * operation. This is NOT present in the operation body (that only carries {@code sendAmount}, the
   * source's debit in a different asset) — it only exists in the operation's execution result.
   * Fails closed: if the result cannot prove the received amount, an exception is thrown rather
   * than falling back to {@code sendAmount}, which is attacker-controlled and denominated in a
   * different asset than the one credited.
   *
   * @param opResult the operation's execution result, or null if unavailable
   * @param operationId the operation id, for error messages
   * @return the destination-received amount, in the smallest unit of destAsset
   * @throws LedgerException if the result does not prove a successful strict-send received amount
   */
  private static long extractStrictSendReceivedAmount(OperationResult opResult, String operationId)
      throws LedgerException {
    PathPaymentStrictSendResult result =
        (opResult != null
                && opResult.getDiscriminant() == OperationResultCode.opINNER
                && opResult.getTr() != null
                && opResult.getTr().getDiscriminant() == PATH_PAYMENT_STRICT_SEND)
            ? opResult.getTr().getPathPaymentStrictSendResult()
            : null;

    PathPaymentStrictSendResult.PathPaymentStrictSendResultSuccess success =
        (result != null
                && result.getDiscriminant()
                    == PathPaymentStrictSendResultCode.PATH_PAYMENT_STRICT_SEND_SUCCESS)
            ? result.getSuccess()
            : null;

    SimplePaymentResult last = success == null ? null : success.getLast();
    Int64 amount = last == null ? null : last.getAmount();

    if (amount == null) {
      throw new LedgerException(
          "Cannot determine the actual received amount for PATH_PAYMENT_STRICT_SEND operation "
              + "id="
              + operationId
              + ": missing or non-success operation result.");
    }
    return amount.getInt64();
  }

  /**
   * Extract the per-operation results from a transaction result, unwrapping the fee-bump inner
   * result if present.
   *
   * @param txResult the transaction result
   * @param txnHash the transaction hash, for logging
   * @return the per-operation results, or null if the transaction did not succeed
   */
  public static OperationResult[] parseOperationResults(
      TransactionResult txResult, String txnHash) {
    TransactionResultCode code = txResult.getResult().getDiscriminant();
    return switch (code) {
      case txSUCCESS -> txResult.getResult().getResults();
      case txFEE_BUMP_INNER_SUCCESS ->
          txResult.getResult().getInnerResultPair().getResult().getResult().getResults();
      default -> {
        debugF("Transaction result code={} has no operation results. tx.hash={}", code, txnHash);
        yield null;
      }
    };
  }

  static String getAddressOrContractId(SCAddress address) throws IOException {
    return switch (address.getDiscriminant()) {
      case SC_ADDRESS_TYPE_ACCOUNT ->
          StrKey.encodeEd25519PublicKey(
              address.getAccountId().getAccountID().getEd25519().getUint256());
      case SC_ADDRESS_TYPE_CONTRACT ->
          StrKey.encodeContract(address.getContractId().toXdrByteArray());
      case SC_ADDRESS_TYPE_MUXED_ACCOUNT -> {
        MuxedEd25519Account ma = address.getMuxedAccount();
        String accountId = StrKey.encodeEd25519PublicKey(ma.getEd25519().getUint256());
        BigInteger muxedId = ma.getId().getUint64().getNumber();
        yield new org.stellar.sdk.MuxedAccount(accountId, muxedId).getAddress();
      }
      case SC_ADDRESS_TYPE_MUXED_CONTRACT -> Address.fromSCAddress(address).toString();
      case SC_ADDRESS_TYPE_CLAIMABLE_BALANCE, SC_ADDRESS_TYPE_LIQUIDITY_POOL -> null;
    };
  }

  /**
   * Parse the transaction envelope and extract the operations, source account, and memo.
   *
   * @param txnEnv the transaction envelope
   * @param txnHash the transaction hash
   * @return a ParseResult containing the operations, source account, and memo
   */
  public static ParseResult parseOperationAndSourceAccountAndMemo(
      TransactionEnvelope txnEnv, String txnHash) {
    Operation[] operations;
    String sourceAccount;
    Memo memo;

    switch (txnEnv.getDiscriminant()) {
      case ENVELOPE_TYPE_TX_V0:
        operations = txnEnv.getV0().getTx().getOperations();
        sourceAccount =
            StrKey.encodeEd25519PublicKey(
                txnEnv.getV0().getTx().getSourceAccountEd25519().getUint256());
        memo = txnEnv.getV0().getTx().getMemo();
        break;
      case ENVELOPE_TYPE_TX:
        operations = txnEnv.getV1().getTx().getOperations();
        sourceAccount =
            resolveTransactionSource(txnEnv.getV1().getTx().getSourceAccount(), txnHash);
        if (sourceAccount == null) return null;
        memo = txnEnv.getV1().getTx().getMemo();
        break;
      case ENVELOPE_TYPE_TX_FEE_BUMP:
        if (txnEnv.getFeeBump().getTx().getInnerTx().getDiscriminant()
            == EnvelopeType.ENVELOPE_TYPE_TX) {
          Transaction txnFeeBump = txnEnv.getFeeBump().getTx().getInnerTx().getV1().getTx();
          operations = txnFeeBump.getOperations();
          sourceAccount = resolveTransactionSource(txnFeeBump.getSourceAccount(), txnHash);
          if (sourceAccount == null) return null;
          memo = txnFeeBump.getMemo();
        } else {
          debugF("FeeBump tx does not have a ENVELOPE_TYPE_TX discriminant. tx.hash={}", txnHash);
          return null;
        }
        break;
      default:
        debugF(
            "Error parsing transaction: (hash={}, discriminant={}). ",
            txnHash,
            txnEnv.getDiscriminant());

        return null;
    }

    return new ParseResult(operations, sourceAccount, memo);
  }

  /**
   * Resolve the account a transaction is submitted from. The transaction source is a muxed account
   * union (CAP-0027): a plain ed25519 key, or a muxed key whose id is dropped here, so the result
   * is always the base {@code G...} address, the same shape {@link #resolveSourceAccount} yields
   * for an operation source.
   *
   * @param source the transaction-level source account
   * @param txnHash the transaction hash, for logging
   * @return the base {@code G...} address, or null if the key type is not one the XDR union allows
   */
  private static String resolveTransactionSource(
      org.stellar.sdk.xdr.MuxedAccount source, String txnHash) {
    return switch (source.getDiscriminant()) {
      case KEY_TYPE_ED25519 -> StrKey.encodeEd25519PublicKey(source.getEd25519().getUint256());
      case KEY_TYPE_MUXED_ED25519 ->
          StrKey.encodeEd25519PublicKey(source.getMed25519().getEd25519().getUint256());
      default -> {
        debugF(
            "Unsupported transaction source key type. tx.hash={}, discriminant={}",
            txnHash,
            source.getDiscriminant());
        yield null;
      }
    };
  }

  public record ParseResult(Operation[] operations, String sourceAccount, Memo memo) {}

  public static boolean isInvokeHostFunctionOperation(LedgerTransaction txn, int opIndex) {
    if (txn == null || txn.getEnvelopeXdr() == null) {
      return false;
    }
    try {
      TransactionEnvelope txnEnv = TransactionEnvelope.fromXdrBase64(txn.getEnvelopeXdr());
      ParseResult parsed = parseOperationAndSourceAccountAndMemo(txnEnv, txn.getHash());
      if (parsed == null || opIndex < 0 || opIndex >= parsed.operations().length) {
        return false;
      }
      return parsed.operations()[opIndex].getBody().getDiscriminant() == INVOKE_HOST_FUNCTION;
    } catch (IOException | RuntimeException ex) {
      return false;
    }
  }

  public static List<LedgerOperation> getLedgerOperations(
      Integer applicationOrder,
      Long sequenceNumber,
      ParseResult parseResult,
      OperationResult[] operationResults)
      throws LedgerException {
    if (operationResults != null && operationResults.length != parseResult.operations().length) {
      throw new LedgerException(
          "Operation/result count mismatch ("
              + parseResult.operations().length
              + " operations vs "
              + operationResults.length
              + " results); refusing to process to avoid misattributing amounts.");
    }
    List<LedgerOperation> operations = new ArrayList<>(parseResult.operations().length);
    for (int opIndex = 0; opIndex < parseResult.operations().length; opIndex++) {
      OperationResult opResult = operationResults == null ? null : operationResults[opIndex];
      LedgerOperation ledgerOp =
          LedgerClientHelper.convert(
              parseResult.sourceAccount(),
              sequenceNumber,
              applicationOrder,
              opIndex + 1, // operation index is 1-based
              parseResult.operations()[opIndex],
              opResult);
      if (ledgerOp != null) {
        operations.add(ledgerOp);
      }
    }
    return operations;
  }

  public static LedgerTransaction waitForTransactionAvailable(
      LedgerClient ledgerClient, String txhHash) throws LedgerException {
    return waitForTransactionAvailable(ledgerClient, txhHash, 10, 10);
  }

  public static LedgerTransaction waitForTransactionAvailable(
      LedgerClient ledgerClient, String txhHash, long maxTimeout, int maxPollCount)
      throws LedgerException {
    Instant startTime = Instant.now();
    int pollCount = 0;
    try {
      do {
        if (Duration.between(startTime, Instant.now()).getSeconds() > maxTimeout
            || pollCount >= maxPollCount)
          throw new InterruptedException("Transaction took too long to complete");
        try {
          LedgerTransaction txn = ledgerClient.getTransaction(txhHash);
          if (txn != null) return txn;
          pollCount++;
        } catch (BadRequestException e) {
          debug("Transaction not yet available: " + e.getMessage());
        }
        SECONDS.sleep(1);
      } while (true);
    } catch (InterruptedException e) {
      info("Interrupted while waiting for transaction to complete");
    }
    throw new LedgerException("Transaction took too long to complete");
  }
}
