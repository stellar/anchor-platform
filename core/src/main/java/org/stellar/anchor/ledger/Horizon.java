package org.stellar.anchor.ledger;

import static org.stellar.anchor.api.asset.AssetInfo.NATIVE_ASSET_CODE;
import static org.stellar.anchor.ledger.LedgerClientHelper.*;
import static org.stellar.anchor.util.Log.debug;
import static org.stellar.anchor.util.Log.errorF;
import static org.stellar.sdk.xdr.SignerKeyType.*;
import static org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_ED25519_SIGNED_PAYLOAD;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import okhttp3.OkHttpClient;
import org.stellar.anchor.api.exception.AccountNotFoundException;
import org.stellar.anchor.api.exception.LedgerDecodeException;
import org.stellar.anchor.api.exception.LedgerException;
import org.stellar.anchor.config.StellarNetworkConfig;
import org.stellar.anchor.ledger.LedgerClientHelper.ParseResult;
import org.stellar.anchor.ledger.LedgerTransaction.LedgerOperation;
import org.stellar.anchor.ledger.LedgerTransaction.LedgerTransactionResponse;
import org.stellar.anchor.util.AssetHelper;
import org.stellar.sdk.*;
import org.stellar.sdk.Transaction;
import org.stellar.sdk.TrustLineAsset;
import org.stellar.sdk.exception.BadRequestException;
import org.stellar.sdk.exception.NetworkException;
import org.stellar.sdk.requests.ClientIdentificationInterceptor;
import org.stellar.sdk.responses.AccountResponse;
import org.stellar.sdk.responses.SubmitTransactionAsyncResponse;
import org.stellar.sdk.responses.TransactionResponse;
import org.stellar.sdk.responses.sorobanrpc.SendTransactionResponse;
import org.stellar.sdk.xdr.*;

/** The horizon-server that implements LedgerClient. */
public class Horizon implements LedgerClient {
  private final Server horizonServer;

  public Horizon(String horizonUrl) {
    this(horizonUrl, StellarNetworkConfig.DEFAULT_MAX_RESPONSE_BYTES);
  }

  /**
   * @param maxResponseBytes the largest response body the client reads; a larger answer is refused
   *     without being read into memory. Event streams are not limited.
   */
  public Horizon(String horizonUrl, long maxResponseBytes) {
    // The same clients as Server(String) builds, plus the size limit.
    this.horizonServer =
        new Server(horizonUrl, newClient(30, maxResponseBytes), newClient(65, maxResponseBytes));
  }

  public Horizon(StellarNetworkConfig stellarNetworkConfig) {
    this(stellarNetworkConfig.getHorizonUrl(), stellarNetworkConfig.getMaxResponseBytes());
  }

  private static OkHttpClient newClient(int readTimeoutSeconds, long maxResponseBytes) {
    return new OkHttpClient.Builder()
        .addInterceptor(new ClientIdentificationInterceptor())
        .addInterceptor(new ResponseSizeLimitInterceptor(maxResponseBytes))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build();
  }

  public Server getServer() {
    return this.horizonServer;
  }

  @Override
  public boolean hasTrustline(String account, String asset) {
    String assetCode = AssetHelper.getAssetCode(asset);
    if (NATIVE_ASSET_CODE.equals(assetCode)) {
      return true;
    }
    String assetIssuer = AssetHelper.getAssetIssuer(asset);

    AccountResponse accountResponse = getServer().accounts().account(account);
    return accountResponse.getBalances().stream()
        .anyMatch(
            balance -> {
              TrustLineAsset trustLineAsset = balance.getTrustLineAsset();
              if (trustLineAsset.getAssetType() == AssetType.ASSET_TYPE_CREDIT_ALPHANUM4
                  || trustLineAsset.getAssetType() == AssetType.ASSET_TYPE_CREDIT_ALPHANUM12) {
                AssetTypeCreditAlphaNum creditAsset =
                    (AssetTypeCreditAlphaNum) trustLineAsset.getAsset();
                assert creditAsset != null;
                return creditAsset.getCode().equals(assetCode)
                    && creditAsset.getIssuer().equals(assetIssuer);
              }
              return false;
            });
  }

  @Override
  public Account getAccount(String account) throws LedgerException {
    try {
      AccountResponse response = getServer().accounts().account(account);
      AccountResponse.Thresholds thresholds = response.getThresholds();

      return Account.builder()
          .accountId(response.getAccountId())
          .sequenceNumber(response.getSequenceNumber())
          .thresholds(
              LedgerClient.Thresholds.builder()
                  .low(thresholds.getLowThreshold())
                  .medium(thresholds.getMedThreshold())
                  .high(thresholds.getHighThreshold())
                  .build())
          .signers(
              response.getSigners().stream()
                  .map(
                      s ->
                          Signer.builder()
                              .key(s.getKey())
                              .type(getKeyTypeDiscriminant(s.getType()).name())
                              .weight((long) s.getWeight())
                              .build())
                  .collect(Collectors.toList()))
          .build();
    } catch (org.stellar.sdk.exception.AccountNotFoundException e) {
      throw new AccountNotFoundException(account);
    } catch (BadRequestException e) {
      // Only a genuine 404 means the account is confirmed absent. Every other 4xx (401, 403,
      // 400, etc. — commonly emitted by a WAF/CDN/proxy in front of Horizon) must fail closed
      // instead of being treated as "account not found," which would skip SEP-10's
      // medium-threshold multisig check. See ANCHOR-1291.
      Integer code = e.getCode();
      if (code != null && code == 404) {
        throw new AccountNotFoundException(account);
      }
      // log-and-throw: log the upstream status for diagnosability, but keep it out of the exception
      // message:
      // this exception is surfaced to unauthenticated SEP-10 callers via
      // Sep10Service.fetchAccount(), and the WAF/CDN/proxy status code in front of Horizon is
      // an internal infrastructure detail that shouldn't leak into that response.
      errorF("Error getting account: {}. Code: {}, body: {}", account, code, e.getBody());
      throw new LedgerException("Error getting account: " + account, e);
    } catch (Exception e) {
      throw new LedgerException("Error getting account: " + account, e);
    }
  }

  @Override
  public LedgerTransaction getTransaction(String txnHash) throws LedgerException {
    TransactionResponse txnResponse;
    try {
      txnResponse = getServer().transactions().transaction(txnHash);
    } catch (BadRequestException brex) {
      // Only a genuine 404 means the transaction is absent. Every other 4xx (commonly emitted by a
      // WAF/CDN/proxy in front of Horizon) must fail closed: the payment observers read null as
      // "no ledger transaction" and move their cursor past the payment. See ANCHOR-1364.
      Integer code = brex.getCode();
      if (code != null && code == 404) {
        debug("Transaction not found: " + txnHash);
        return null;
      }
      // log-and-throw: the exception does not carry the upstream status and body.
      errorF("Error getting transaction: {}. Code: {}, body: {}", txnHash, code, brex.getBody());
      throw new LedgerException("Error getting transaction: " + txnHash, brex);
    } catch (NetworkException nex) {
      throwIfResponseTooLarge(nex, txnHash);
      throw new LedgerException(
          String.format(
              "Error getting transaction: %s. Code: %s, body: %s",
              txnHash, nex.getCode(), nex.getBody()),
          nex);
    } catch (RuntimeException rex) {
      // The SDK may wrap the size refusal in another exception type; anything else is unchanged.
      throwIfResponseTooLarge(rex, txnHash);
      throw rex;
    }

    TransactionEnvelope txnEnv;
    try {
      txnEnv = TransactionEnvelope.fromXdrBase64(txnResponse.getEnvelopeXdr());
    } catch (IOException | RuntimeException ex) {
      throw new LedgerDecodeException(
          "Unable to parse transaction envelope for hash=" + txnHash, ex);
    }

    // The relationship between TOID and application order is defined at:
    // https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0035.md
    int applicationOrder =
        TOID.fromInt64(Long.parseLong(txnResponse.getPagingToken())).getTransactionOrder();
    Long sequenceNumber = txnResponse.getLedger();

    ParseResult result = parseOperationAndSourceAccountAndMemo(txnEnv, txnHash);
    if (result == null) return null;

    TransactionResult txResult;
    try {
      txResult = txnResponse.parseResultXdr();
    } catch (RuntimeException rex) {
      throw new LedgerDecodeException(
          "Unable to parse transaction result for hash=" + txnHash, rex);
    }
    OperationResult[] opResults = LedgerClientHelper.parseOperationResults(txResult, txnHash);
    if (opResults == null) {
      throw new LedgerException("Transaction did not succeed on ledger: " + txnHash);
    }
    List<LedgerOperation> operations =
        LedgerClientHelper.getLedgerOperations(applicationOrder, sequenceNumber, result, opResults);

    return LedgerTransaction.builder()
        .hash(txnResponse.getHash())
        .applicationOrder(applicationOrder)
        .ledger(txnResponse.getLedger())
        .sourceAccount(txnResponse.getSourceAccount())
        .envelopeXdr(txnResponse.getEnvelopeXdr())
        .memo(result.memo())
        .sequenceNumber(txnResponse.getSourceAccountSequence())
        .createdAt(Instant.parse(txnResponse.getCreatedAt()))
        .operations(operations)
        .build();
  }

  @Override
  public LedgerTransactionResponse submitTransaction(Transaction transaction) {
    SubmitTransactionAsyncResponse txnR = getServer().submitTransactionAsync(transaction, false);

    return LedgerTransactionResponse.builder()
        .hash(txnR.getHash())
        .errorResultXdr(txnR.getErrorResultXdr())
        .status(toSendTranscationStatus(txnR.getTxStatus()))
        .build();
  }

  static SendTransactionResponse.SendTransactionStatus toSendTranscationStatus(
      SubmitTransactionAsyncResponse.TransactionStatus status) {
    return switch (status) {
      case PENDING -> SendTransactionResponse.SendTransactionStatus.PENDING;
      case ERROR -> SendTransactionResponse.SendTransactionStatus.ERROR;
      case DUPLICATE -> SendTransactionResponse.SendTransactionStatus.DUPLICATE;
      case TRY_AGAIN_LATER -> SendTransactionResponse.SendTransactionStatus.TRY_AGAIN_LATER;
    };
  }

  /**
   * Convert from Horizon signer key type to XDR signer key type.
   *
   * @param type the Horizon signer key type
   * @return the XDR signer key type
   */
  static SignerKeyType getKeyTypeDiscriminant(String type) {
    return switch (type) {
      case "ed25519_public_key" -> SIGNER_KEY_TYPE_ED25519;
      case "preauth_tx" -> SIGNER_KEY_TYPE_PRE_AUTH_TX;
      case "sha256_hash" -> SIGNER_KEY_TYPE_HASH_X;
      case "ed25519_signed_payload" -> SIGNER_KEY_TYPE_ED25519_SIGNED_PAYLOAD;
      default -> throw new IllegalArgumentException("Invalid signer key type: " + type);
    };
  }
}
