package org.stellar.anchor.ledger;

import static org.stellar.sdk.xdr.LedgerEntry.*;
import static org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_ED25519;
import static org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_ED25519_SIGNED_PAYLOAD;
import static org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_HASH_X;
import static org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_PRE_AUTH_TX;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import lombok.Getter;
import lombok.SneakyThrows;
import okhttp3.OkHttpClient;
import org.stellar.anchor.api.exception.AccountNotFoundException;
import org.stellar.anchor.api.exception.LedgerDecodeException;
import org.stellar.anchor.api.exception.LedgerException;
import org.stellar.anchor.config.RpcAuthConfig;
import org.stellar.anchor.config.SecretConfig;
import org.stellar.anchor.config.StellarNetworkConfig;
import org.stellar.anchor.ledger.LedgerTransaction.LedgerTransactionResponse;
import org.stellar.sdk.*;
import org.stellar.sdk.Asset;
import org.stellar.sdk.Transaction;
import org.stellar.sdk.TrustLineAsset;
import org.stellar.sdk.requests.ClientIdentificationInterceptor;
import org.stellar.sdk.responses.sorobanrpc.*;
import org.stellar.sdk.xdr.*;
import org.stellar.sdk.xdr.LedgerKey.LedgerKeyAccount;
import org.stellar.sdk.xdr.LedgerKey.LedgerKeyTrustLine;

/** The Stellar RPC server that implements LedgerClient. */
public class StellarRpc implements LedgerClient {
  String rpcServerUrl;
  final long maxResponseBytes;
  @Getter SorobanServer sorobanServer;

  public StellarRpc(String rpcServerUrl) {
    this(rpcServerUrl, StellarNetworkConfig.DEFAULT_MAX_RESPONSE_BYTES);
  }

  /**
   * @param maxResponseBytes the largest response body the client reads; a larger answer is refused
   *     without being read into memory.
   */
  public StellarRpc(String rpcServerUrl, long maxResponseBytes) {
    this.rpcServerUrl = rpcServerUrl;
    this.maxResponseBytes = maxResponseBytes;
    sorobanServer = createSorobanServer(rpcServerUrl);
  }

  public StellarRpc(StellarNetworkConfig stellarNetworkConfig, SecretConfig secretConfig) {
    this.maxResponseBytes = stellarNetworkConfig.getMaxResponseBytes();
    RpcAuthConfig rpcAuth = stellarNetworkConfig.getRpcAuth();

    switch (rpcAuth.getType()) {
      case NONE:
        sorobanServer = createSimpleRpcServer(stellarNetworkConfig);
        break;
      case HEADER:
        sorobanServer = createHeaderAuthServer(stellarNetworkConfig, secretConfig);
        break;
      default:
        throw new IllegalStateException("Unexpected value: " + rpcAuth.getType());
    }
  }

  SorobanServer createHeaderAuthServer(
      StellarNetworkConfig stellarNetworkConfig, SecretConfig secretConfig) {
    RpcAuthConfig rpcAuth = stellarNetworkConfig.getRpcAuth();

    // Create a SorobanServer with http header
    return createSorobanServerWithHttpClient(
        stellarNetworkConfig.getRpcUrl(),
        new OkHttpClient.Builder()
            .addInterceptor(new ClientIdentificationInterceptor())
            .addInterceptor(
                chain -> {
                  okhttp3.Request request =
                      chain
                          .request()
                          .newBuilder()
                          .addHeader(
                              rpcAuth.getHeaderConfig().getName(), secretConfig.getRpcAuthSecret())
                          .build();
                  return chain.proceed(request);
                })
            .addInterceptor(new ResponseSizeLimitInterceptor(maxResponseBytes))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build());
  }

  SorobanServer createSimpleRpcServer(StellarNetworkConfig stellarNetworkConfig) {
    return createSorobanServer(stellarNetworkConfig.getRpcUrl());
  }

  SorobanServer createSorobanServer(String rpcServerUrl) {
    // The same client as SorobanServer(String) builds, plus the size limit.
    return new SorobanServer(
        rpcServerUrl,
        new OkHttpClient.Builder()
            .addInterceptor(new ClientIdentificationInterceptor())
            .addInterceptor(new ResponseSizeLimitInterceptor(maxResponseBytes))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build());
  }

  SorobanServer createSorobanServerWithHttpClient(String rpcServerUrl, OkHttpClient okHttpClient) {
    return new SorobanServer(rpcServerUrl, okHttpClient);
  }

  @Override
  public boolean hasTrustline(String account, String asset) throws LedgerException {
    return getTrustlineRpc(account, asset) != null;
  }

  @Override
  public Account getAccount(String account) throws LedgerException {
    try {
      AccountEntry ae = getAccountRpc(account);
      org.stellar.sdk.xdr.Thresholds thresholdsXdr = ae.getThresholds();
      org.stellar.sdk.xdr.Signer[] signersXdr = ae.getSigners();
      List<Signer> signers =
          new ArrayList<>(
              Arrays.stream(signersXdr)
                  .map(
                      s ->
                          Signer.builder()
                              .key(encodeSignerKey(s.getKey()))
                              .type(s.getKey().getDiscriminant().name())
                              .weight(s.getWeight().getUint32().getNumber())
                              .build())
                  .toList());
      signers.add(
          Signer.builder()
              .key(account)
              .type(SIGNER_KEY_TYPE_ED25519.name())
              .weight((long) unsignedByte(thresholdsXdr.getThresholds()[0]))
              .build());

      return Account.builder()
          .accountId(
              StrKey.encodeEd25519PublicKey(
                  ae.getAccountID().getAccountID().getEd25519().getUint256()))
          .sequenceNumber(ae.getSeqNum().getSequenceNumber().getInt64())
          .thresholds(
              new Thresholds(
                  unsignedByte(thresholdsXdr.getThresholds()[1]),
                  unsignedByte(thresholdsXdr.getThresholds()[2]),
                  unsignedByte(thresholdsXdr.getThresholds()[3])))
          .signers(signers)
          .build();
    } catch (AccountNotFoundException e) {
      throw e;
    } catch (Exception e) {
      throw new LedgerException("Error getting account: " + account, e);
    }
  }

  private static int unsignedByte(byte b) {
    return b & 0xFF;
  }

  private static String encodeSignerKey(org.stellar.sdk.xdr.SignerKey key) {
    return switch (key.getDiscriminant()) {
      case SIGNER_KEY_TYPE_ED25519 -> StrKey.encodeEd25519PublicKey(key.getEd25519().getUint256());
      case SIGNER_KEY_TYPE_PRE_AUTH_TX -> StrKey.encodePreAuthTx(key.getPreAuthTx().getUint256());
      case SIGNER_KEY_TYPE_HASH_X -> StrKey.encodeSha256Hash(key.getHashX().getUint256());
      case SIGNER_KEY_TYPE_ED25519_SIGNED_PAYLOAD -> {
        org.stellar.sdk.xdr.SignerKey.SignerKeyEd25519SignedPayload sp =
            key.getEd25519SignedPayload();
        byte[] ed25519 = sp.getEd25519().getUint256();
        byte[] payload = sp.getPayload();
        byte[] raw = new byte[36 + payload.length];
        System.arraycopy(ed25519, 0, raw, 0, 32);
        raw[32] = (byte) (payload.length >>> 24);
        raw[33] = (byte) (payload.length >>> 16);
        raw[34] = (byte) (payload.length >>> 8);
        raw[35] = (byte) payload.length;
        System.arraycopy(payload, 0, raw, 36, payload.length);
        yield StrKey.encodeSignedPayload(raw);
      }
    };
  }

  @Override
  public LedgerTransaction getTransaction(String txnHash) throws LedgerException {
    GetTransactionResponse txn;
    try {
      txn = sorobanServer.getTransaction(txnHash);
    } catch (RuntimeException ex) {
      LedgerClientHelper.throwIfResponseTooLarge(ex, txnHash);
      throw ex;
    }
    if (txn == null) {
      return null;
    }

    return switch (txn.getStatus()) {
      case NOT_FOUND -> null;
      case FAILED -> throw new LedgerException("Error getting transaction: " + txnHash);
      case SUCCESS -> fromGetTransactionResponse(txn);
    };
  }

  @Override
  @SneakyThrows
  public LedgerTransactionResponse submitTransaction(Transaction transaction) {
    SendTransactionResponse txnR = sorobanServer.sendTransaction(transaction);

    return LedgerTransactionResponse.builder()
        .hash(txnR.getHash())
        .errorResultXdr(txnR.getErrorResultXdr())
        .status(txnR.getStatus())
        .build();
  }

  private TrustLineEntry getTrustlineRpc(String accountId, String asset) throws LedgerException {
    KeyPair kp = KeyPair.fromAccountId(accountId);

    // Create ledger keys for querying account and trustline
    List<LedgerKey> ledgerKeys = new ArrayList<>();
    ledgerKeys.add(
        LedgerKey.builder()
            .trustLine(
                LedgerKeyTrustLine.builder()
                    .accountID(kp.getXdrAccountId())
                    .asset(new TrustLineAsset(Asset.create(asset)).toXdr())
                    .build())
            .discriminant(LedgerEntryType.TRUSTLINE)
            .build());

    var response = sorobanServer.getLedgerEntries(ledgerKeys);

    if (response.getEntries().isEmpty()) return null;

    try {
      return LedgerEntryData.fromXdrBase64(response.getEntries().get(0).getXdr()).getTrustLine();
    } catch (IOException e) {
      throw new LedgerException("Error parsing trustline data", e);
    }
  }

  private AccountEntry getAccountRpc(String accountId) throws IOException, LedgerException {
    KeyPair kp = KeyPair.fromAccountId(accountId);

    LedgerKey ledgerKey =
        LedgerKey.builder()
            .account(LedgerKeyAccount.builder().accountID(kp.getXdrAccountId()).build())
            .discriminant(LedgerEntryType.ACCOUNT)
            .build();

    List<LedgerKey> ledgerKeys = Collections.singletonList(ledgerKey);
    GetLedgerEntriesResponse response = sorobanServer.getLedgerEntries(ledgerKeys);

    if (response.getEntries() == null || response.getEntries().isEmpty()) {
      throw new AccountNotFoundException(accountId);
    }
    LedgerEntryData ledgerEntryData =
        LedgerEntryData.fromXdrBase64(response.getEntries().get(0).getXdr());
    return ledgerEntryData.getAccount();
  }

  /**
   * Convert a GetTransactionResponse to a LedgerTransaction.
   *
   * @param txnResponse the GetTransactionResponse to convert
   * @return the converted LedgerTransaction
   * @throws LedgerException if the transaction is null or malformed
   */
  public static LedgerTransaction fromGetTransactionResponse(GetTransactionResponse txnResponse)
      throws LedgerException {
    TransactionEnvelope txnEnv;
    try {
      txnEnv = TransactionEnvelope.fromXdrBase64(txnResponse.getEnvelopeXdr());
    } catch (IOException | RuntimeException ex) {
      throw new LedgerDecodeException(
          "Unable to parse transaction envelope for hash=" + txnResponse.getTxHash(), ex);
    }
    Integer applicationOrder = txnResponse.getApplicationOrder();
    Long sequenceNumber = txnResponse.getLedger();
    LedgerClientHelper.ParseResult parseResult =
        LedgerClientHelper.parseOperationAndSourceAccountAndMemo(txnEnv, txnResponse.getTxHash());
    if (parseResult == null) return null;

    TransactionResult txResult;
    try {
      txResult = txnResponse.parseResultXdr();
    } catch (RuntimeException rex) {
      throw new LedgerDecodeException(
          "Unable to parse transaction result for hash=" + txnResponse.getTxHash(), rex);
    }
    OperationResult[] opResults =
        LedgerClientHelper.parseOperationResults(txResult, txnResponse.getTxHash());
    List<LedgerTransaction.LedgerOperation> operations =
        LedgerClientHelper.getLedgerOperations(
            applicationOrder, sequenceNumber, parseResult, opResults);

    return LedgerTransaction.builder()
        .hash(txnResponse.getTxHash())
        .ledger(txnResponse.getLedger())
        .applicationOrder(txnResponse.getApplicationOrder())
        .sourceAccount(parseResult.sourceAccount())
        .envelopeXdr(txnResponse.getEnvelopeXdr())
        .memo(parseResult.memo())
        .sequenceNumber(sequenceNumber)
        .createdAt(Instant.ofEpochSecond(txnResponse.getCreatedAt()))
        .operations(operations)
        .build();
  }

  public SimulateTransactionResponse simulateTransaction(Transaction transaction) {
    return sorobanServer.simulateTransaction(transaction, null, null, false);
  }

  public GetLatestLedgerResponse getLatestLedger() {
    return sorobanServer.getLatestLedger();
  }
}
