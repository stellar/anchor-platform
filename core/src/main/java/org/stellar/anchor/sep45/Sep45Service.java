package org.stellar.anchor.sep45;

import static org.stellar.anchor.util.StringHelper.isEmpty;
import static org.stellar.sdk.Auth.authorizeEntry;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import lombok.AllArgsConstructor;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.exception.rpc.InvalidRequestException;
import org.stellar.anchor.api.sep.sep45.ChallengeRequest;
import org.stellar.anchor.api.sep.sep45.ChallengeResponse;
import org.stellar.anchor.api.sep.sep45.ValidationRequest;
import org.stellar.anchor.api.sep.sep45.ValidationResponse;
import org.stellar.anchor.auth.JwtService;
import org.stellar.anchor.auth.NonceManager;
import org.stellar.anchor.auth.Sep45Jwt;
import org.stellar.anchor.client.ClientFinder;
import org.stellar.anchor.config.SecretConfig;
import org.stellar.anchor.config.Sep45Config;
import org.stellar.anchor.config.StellarNetworkConfig;
import org.stellar.anchor.ledger.ResponseSizeLimitInterceptor;
import org.stellar.anchor.ledger.StellarRpc;
import org.stellar.anchor.util.ClientDomainHelper;
import org.stellar.sdk.*;
import org.stellar.sdk.Transaction;
import org.stellar.sdk.operations.InvokeHostFunctionOperation;
import org.stellar.sdk.responses.sorobanrpc.SimulateTransactionResponse;
import org.stellar.sdk.scval.Scv;
import org.stellar.sdk.xdr.*;

@AllArgsConstructor
public class Sep45Service {
  private static final int MAX_AUTH_ENTRIES_DECODE_DEPTH = 16;
  private static final String WEB_AUTH_VERIFY_FN = "web_auth_verify";
  private static final String SIMULATE_FAILED = "Failed to simulate transaction";
  private static final String KEY_ACCOUNT = "account";
  private static final String KEY_HOME_DOMAIN = "home_domain";

  /**
   * The longest client-supplied home domain that is looked at: a 253-character host (the longest
   * the matcher accepts), "https://" and ":port" come to 267. Case conversion is quadratic for some
   * strings, so a longer value is refused before it is converted.
   */
  private static final int MAX_HOME_DOMAIN_LENGTH = 300;

  private static final String KEY_CLIENT_DOMAIN = "client_domain";
  private static final String KEY_CLIENT_DOMAIN_ACCOUNT = "client_domain_account";
  private static final String KEY_WEB_AUTH_DOMAIN = "web_auth_domain";
  private static final String KEY_WEB_AUTH_DOMAIN_ACCOUNT = "web_auth_domain_account";
  private static final String KEY_NONCE = "nonce";
  private static final String CLIENT_DOMAIN_IS_SERVER_KEY =
      "client_domain must not use the server signing key";
  private final StellarNetworkConfig stellarNetworkConfig;
  private final SecretConfig secretConfig;
  private final Sep45Config sep45Config;
  private final StellarRpc stellarRpc;
  private final NonceManager nonceManager;
  private final JwtService jwtService;
  private final ClientFinder clientFinder;

  public ChallengeResponse getChallenge(ChallengeRequest request) throws AnchorException {
    if (request == null || isEmpty(request.getAccount())) {
      throw new BadRequestException("account is required");
    }
    if (!StrKey.isValidContract(request.getAccount())) {
      throw new BadRequestException("account must be a contract address");
    }
    if (isEmpty(request.getHomeDomain())) {
      throw new BadRequestException("home_domain is required");
    }
    if (!isHomeDomainAllowed(request.getHomeDomain())) {
      throw new BadRequestException("Invalid home domain");
    }

    KeyPair signingKeypair = KeyPair.fromSecretSeed(secretConfig.getSep10SigningSeed());
    // Transaction simulation does not require a real account, but it does need to be different from
    // the SEP-10 account to generate the correct auth entries
    KeyPair simulatingKeypair = KeyPair.random();
    Network network = new Network(stellarNetworkConfig.getStellarNetworkPassphrase());

    String nonceId = UUID.randomUUID().toString();
    SCVal[] args = createArgsFromRequest(request, nonceId);

    // Simulate the transaction in recording mode to get the authorization entries
    InvokeHostFunctionOperation operation =
        InvokeHostFunctionOperation.invokeContractFunctionOperationBuilder(
                sep45Config.getWebAuthContractId(), WEB_AUTH_VERIFY_FN, Arrays.asList(args))
            .sourceAccount(simulatingKeypair.getAccountId())
            .build();

    Transaction transaction =
        new TransactionBuilder(new Account(simulatingKeypair.getAccountId(), 0L), network)
            .addOperation(operation)
            .setTimeout(300)
            .setBaseFee(Transaction.MIN_BASE_FEE)
            .build();

    SimulateTransactionResponse simulateTransactionResponse =
        simulate(transaction, () -> new InternalServerErrorException(SIMULATE_FAILED));

    List<SorobanAuthorizationEntry> authEntries = new ArrayList<>();
    if (simulateTransactionResponse.getError() != null) {
      throw new InternalServerErrorException(SIMULATE_FAILED);
    } else {

      List<String> xdrs = simulateTransactionResponse.getResults().get(0).getAuth();
      int serverEntryIndex = -1;
      for (int i = 0; i < xdrs.size(); i++) {
        try {
          SorobanAuthorizationEntry entry = SorobanAuthorizationEntry.fromXdrBase64(xdrs.get(i));
          if (hasAccountCredentials(entry) && matchesKeypairAccount(entry, signingKeypair)) {
            // The server signs only the one entry of web_auth_domain_account: a second entry
            // for its key would be another require_auth its signature must not satisfy.
            if (serverEntryIndex != -1) {
              throw new InternalServerErrorException("Failed to build the challenge");
            }
            serverEntryIndex = i;
          }
          authEntries.add(entry);
        } catch (IOException e) {
          throw new InternalServerErrorException("Failed to decode auth xdr");
        }
      }

      // Sign the authorization entry belonging to the server
      if (serverEntryIndex != -1) {
        long sequenceNumber = stellarRpc.getLatestLedger().getSequence().longValue();
        authEntries.set(
            serverEntryIndex,
            authorizeEntry(
                xdrs.get(serverEntryIndex), signingKeypair, sequenceNumber + 10, network));
      }
    }

    String authEntriesXdr;
    try {
      authEntriesXdr =
          new SorobanAuthorizationEntries(authEntries.toArray(SorobanAuthorizationEntry[]::new))
              .toXdrBase64();
    } catch (IOException e) {
      throw new InternalServerErrorException("Failed to encode auth entries");
    }

    String networkPassphrase = stellarRpc.getSorobanServer().getNetwork().getPassphrase();
    nonceManager.createWithId(nonceId, sep45Config.getAuthTimeout());

    return ChallengeResponse.builder()
        .authorizationEntries(authEntriesXdr)
        .networkPassphrase(networkPassphrase)
        .build();
  }

  /**
   * Creates the arguments for the web_auth_verify function from a challenge request.
   *
   * @param request the challenge request to create the arguments from
   * @param nonceId the id of the nonce to embed in the arguments
   * @return the arguments for the web_auth_verify function
   * @throws SepException if the client domain is invalid
   * @throws BadRequestException if the client domain's signing key is the server's signing key
   */
  private SCVal[] createArgsFromRequest(ChallengeRequest request, String nonceId)
      throws SepException, BadRequestException {
    LinkedHashMap<String, String> argsMap = new LinkedHashMap<>();
    argsMap.put(KEY_ACCOUNT, request.getAccount());
    argsMap.put(KEY_HOME_DOMAIN, request.getHomeDomain());
    argsMap.put(
        KEY_WEB_AUTH_DOMAIN_ACCOUNT,
        KeyPair.fromSecretSeed(secretConfig.getSep10SigningSeed()).getAccountId());
    argsMap.put(KEY_WEB_AUTH_DOMAIN, sep45Config.getWebAuthDomain());
    if (!isEmpty(request.getClientDomain())) {
      validateClientDomainAllowed(request.getClientDomain());
      boolean allowHttpRetry =
          !stellarNetworkConfig
              .getStellarNetworkPassphrase()
              .equals(Network.PUBLIC.getNetworkPassphrase());
      String clientDomainSigner =
          ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(
              request.getClientDomain(), allowHttpRetry);
      // The server's signature must never stand in for the client domain's: with the same key,
      // the contract asks the server's address twice and the server would sign both entries.
      if (argsMap.get(KEY_WEB_AUTH_DOMAIN_ACCOUNT).equals(clientDomainSigner)) {
        throw new BadRequestException(CLIENT_DOMAIN_IS_SERVER_KEY);
      }
      argsMap.put(KEY_CLIENT_DOMAIN, request.getClientDomain());
      argsMap.put(KEY_CLIENT_DOMAIN_ACCOUNT, clientDomainSigner);
    }

    argsMap.put(KEY_NONCE, nonceId);
    return createArguments(argsMap);
  }

  /**
   * Transactions a map of arguments to a SCVal.
   *
   * @param args the map of arguments
   * @return the SCVal
   */
  private SCVal[] createArguments(LinkedHashMap<String, String> args) {
    SCMapEntry[] entries =
        args.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(
                entry ->
                    SCMapEntry.builder()
                        .key(Scv.toSymbol(entry.getKey()))
                        .val(Scv.toString(entry.getValue()))
                        .build())
            .toArray(SCMapEntry[]::new);
    SCMap scMap = new SCMap(entries);

    return new SCVal[] {SCVal.builder().discriminant(SCValType.SCV_MAP).map(scMap).build()};
  }

  public ValidationResponse validate(ValidationRequest request) throws AnchorException {
    KeyPair signingKeypair = KeyPair.fromSecretSeed(secretConfig.getSep10SigningSeed());
    KeyPair simulatingKeypair = KeyPair.random();
    Network network = new Network(stellarNetworkConfig.getStellarNetworkPassphrase());

    if (request == null || isEmpty(request.getAuthorizationEntries())) {
      throw new BadRequestException("authorization_entries is required");
    }

    if (request.getAuthorizationEntries().length() > 50_000) {
      throw new BadRequestException("authorization_entries exceeds maximum allowed size");
    }

    SorobanAuthorizationEntries authEntries;
    try {
      byte[] xdr = Base64Factory.getInstance().decode(request.getAuthorizationEntries());
      authEntries =
          SorobanAuthorizationEntries.decode(
              new XdrDataInputStream(new ByteArrayInputStream(xdr)), MAX_AUTH_ENTRIES_DECODE_DEPTH);
    } catch (IOException | IllegalArgumentException e) {
      // a value that is not base64 at all fails with IllegalArgumentException, not IOException
      throw new BadRequestException("Failed to decode auth entries");
    }
    SorobanAuthorizationEntry[] entries = authEntries.getSorobanAuthorizationEntries();
    if (entries == null || entries.length == 0) {
      throw new BadRequestException("authorization_entries must contain at least one entry");
    }

    // Verify that all entries have the same arguments and that the arguments are valid
    SCVal[] firstEntryArgs = {};
    int serverEntries = 0;
    for (SorobanAuthorizationEntry entry : authEntries.getSorobanAuthorizationEntries()) {
      if (firstEntryArgs.length == 0) {
        firstEntryArgs = entry.getRootInvocation().getFunction().getContractFn().getArgs();
        verifyArguments(firstEntryArgs[0].getMap().getSCMap());
      } else {
        SCVal[] entryArgs = entry.getRootInvocation().getFunction().getContractFn().getArgs();
        if (!Arrays.equals(firstEntryArgs, entryArgs)) {
          throw new BadRequestException("Mismatched arguments in authorization entry");
        }
      }

      // If the entry is signed by the server, verify the signature
      if (hasAccountCredentials(entry) && matchesKeypairAccount(entry, signingKeypair)) {
        verifyServerSignature(entry, signingKeypair);
        serverEntries++;
      }
    }
    // The server signs one entry; a second one would let its signature satisfy another
    // require_auth for its key.
    if (serverEntries > 1) {
      throw new BadRequestException("Invalid number of server authorization entries");
    }

    Map<String, String> argsMap = extractArgs(firstEntryArgs[0].getMap().getSCMap());
    String nonceId = argsMap.get(KEY_NONCE);

    InvokeHostFunctionOperation operation =
        InvokeHostFunctionOperation.invokeContractFunctionOperationBuilder(
                sep45Config.getWebAuthContractId(),
                WEB_AUTH_VERIFY_FN,
                Arrays.asList(firstEntryArgs))
            .sourceAccount(simulatingKeypair.getAccountId())
            .auth(Arrays.asList(authEntries.getSorobanAuthorizationEntries()))
            .build();

    Transaction transaction =
        new TransactionBuilder(new Account(simulatingKeypair.getAccountId(), 0L), network)
            .setBaseFee(Transaction.MIN_BASE_FEE)
            .addOperation(operation)
            .setTimeout(300)
            .build();

    SimulateTransactionResponse simulateTransactionResponse =
        simulate(transaction, () -> new InvalidRequestException(SIMULATE_FAILED));
    if (simulateTransactionResponse.getError() != null) {
      throw new InvalidRequestException(SIMULATE_FAILED);
    }

    if (!nonceManager.verifyAndUse(nonceId)) {
      throw new SepValidationException("Invalid nonce");
    }

    // Construct the JWT token
    long issuedAt = Instant.now().getEpochSecond();
    String account = argsMap.get(KEY_ACCOUNT);
    String homeDomain = normalizeHomeDomain(argsMap.get(KEY_HOME_DOMAIN));
    String clientDomain = argsMap.get(KEY_CLIENT_DOMAIN);

    String hashHex;
    try {
      hashHex =
          Util.bytesToHex(
              Util.hash(
                  authEntries
                      .getSorobanAuthorizationEntries()[0]
                      .getRootInvocation()
                      .toXdrByteArray()));
    } catch (IOException e) {
      throw new InternalServerErrorException("Unable to decode invocation");
    }

    Sep45Jwt jwt =
        Sep45Jwt.of(
            homeDomain,
            account,
            issuedAt,
            issuedAt + sep45Config.getJwtTimeout(),
            hashHex,
            clientDomain,
            homeDomain);
    jwt.setClientName(clientFinder.getClientName(clientDomain, account));

    return ValidationResponse.builder().token(jwtService.encode(jwt)).build();
  }

  /**
   * Simulates the transaction on the RPC. An answer the client refused for its size (the contract
   * simulated can be the caller's own) is reported as {@code onRefusal}; any other failure is
   * propagated unchanged.
   */
  private SimulateTransactionResponse simulate(
      Transaction transaction, Supplier<AnchorException> onRefusal) throws AnchorException {
    try {
      return stellarRpc.simulateTransaction(transaction);
    } catch (RuntimeException e) {
      if (ResponseSizeLimitInterceptor.findRefusal(e) != null) {
        throw onRefusal.get();
      }
      throw e;
    }
  }

  /**
   * Verifies an auth entry has been signed by a particular keypair.
   *
   * @param entry entry to verify
   * @param keyPair keypair to verify the signature with
   * @throws BadRequestException if the signature is invalid
   * @throws InternalServerErrorException if the preimage cannot be hashed
   */
  private void verifyServerSignature(SorobanAuthorizationEntry entry, KeyPair keyPair)
      throws BadRequestException, InternalServerErrorException {
    SCVal[] signatures = entry.getCredentials().getAddress().getSignature().getVec().getSCVec();
    if (signatures.length != 1) {
      throw new BadRequestException("Invalid number of signatures");
    }
    HashIDPreimage preimage =
        HashIDPreimage.builder()
            .discriminant(EnvelopeType.ENVELOPE_TYPE_SOROBAN_AUTHORIZATION)
            .sorobanAuthorization(
                HashIDPreimage.HashIDPreimageSorobanAuthorization.builder()
                    .networkID(
                        new Hash(
                            new Network(stellarNetworkConfig.getStellarNetworkPassphrase())
                                .getNetworkId()))
                    .nonce(entry.getCredentials().getAddress().getNonce())
                    .invocation(entry.getRootInvocation())
                    .signatureExpirationLedger(
                        entry.getCredentials().getAddress().getSignatureExpirationLedger())
                    .build())
            .build();
    byte[] payload;
    try {
      payload = Util.hash(preimage.toXdrByteArray());
      // Extract and verify the signature
      if (!keyPair.verify(
          payload, signatures[0].getMap().getSCMap()[1].getVal().getBytes().getSCBytes())) {
        throw new BadRequestException("Invalid server signature");
      }
    } catch (IOException e) {
      throw new InternalServerErrorException("Failed to hash preimage");
    }
  }

  /**
   * Checks if an authorization entry has account credentials.
   *
   * @param entry entry to check
   * @return true if the entry has account credentials, false otherwise
   */
  private boolean hasAccountCredentials(SorobanAuthorizationEntry entry) {
    SorobanCredentials credentials = entry.getCredentials();
    if (credentials == null
        || credentials.getDiscriminant() != SorobanCredentialsType.SOROBAN_CREDENTIALS_ADDRESS
        || credentials.getAddress() == null) {
      return false;
    }
    return credentials
        .getAddress()
        .getAddress()
        .getDiscriminant()
        .equals(SCAddressType.SC_ADDRESS_TYPE_ACCOUNT);
  }

  /**
   * Checks if an authorization entry matches a keypair.
   *
   * @param entry entry to check
   * @param keyPair keypair to check
   * @return true if the entry matches the keypair, false otherwise
   */
  private boolean matchesKeypairAccount(SorobanAuthorizationEntry entry, KeyPair keyPair) {
    SCAddress scAddress = entry.getCredentials().getAddress().getAddress();
    AccountID accountID = scAddress.getAccountId();
    KeyPair accountKeyPair = KeyPair.fromXdrPublicKey(accountID.getAccountID());

    return accountKeyPair.getAccountId().equals(keyPair.getAccountId());
  }

  /**
   * Extracts the arguments from a list of map entries.
   *
   * @param entries list of map entries
   * @return map of arguments
   */
  private Map<String, String> extractArgs(SCMapEntry[] entries) {
    return Arrays.stream(entries)
        .map(
            entry ->
                Map.entry(
                    entry.getKey().getSym().getSCSymbol().toString(),
                    entry.getVal().getStr().getSCString().toString()))
        .collect(HashMap::new, (m, v) -> m.put(v.getKey(), v.getValue()), HashMap::putAll);
  }

  /**
   * Verifies that the arguments have the expected values.
   *
   * @param entries list of map entries
   * @throws BadRequestException if the arguments are invalid
   * @throws SepException if the client domain is invalid
   */
  private void verifyArguments(SCMapEntry[] entries) throws BadRequestException, SepException {
    Map<String, String> argsMap = extractArgs(entries);

    if (!isHomeDomainAllowed(argsMap.get(KEY_HOME_DOMAIN))) {
      throw new BadRequestException("Invalid home domain");
    }

    KeyPair keyPair = KeyPair.fromSecretSeed(secretConfig.getSep10SigningSeed());
    if (!keyPair.getAccountId().equals(argsMap.get(KEY_WEB_AUTH_DOMAIN_ACCOUNT))) {
      throw new BadRequestException("Invalid home domain address");
    }

    if (!sep45Config.getWebAuthDomain().equals(argsMap.get(KEY_WEB_AUTH_DOMAIN))) {
      throw new BadRequestException("Invalid web auth domain");
    }

    if (keyPair.getAccountId().equals(argsMap.get(KEY_CLIENT_DOMAIN_ACCOUNT))) {
      throw new BadRequestException(CLIENT_DOMAIN_IS_SERVER_KEY);
    }

    if (argsMap.containsKey(KEY_CLIENT_DOMAIN)) {
      validateClientDomainAllowed(argsMap.get(KEY_CLIENT_DOMAIN));
      boolean allowHttpRetry =
          !stellarNetworkConfig
              .getStellarNetworkPassphrase()
              .equals(Network.PUBLIC.getNetworkPassphrase());
      String clientDomainSigner =
          ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(
              argsMap.get(KEY_CLIENT_DOMAIN), allowHttpRetry);
      if (!clientDomainSigner.equals(argsMap.get(KEY_CLIENT_DOMAIN_ACCOUNT))) {
        throw new BadRequestException("Invalid client domain address");
      }
    }
  }

  /**
   * Lower-cases a home domain and drops one leading http(s):// so equivalent spellings compare
   * equal.
   *
   * @param homeDomain the home domain as configured or as supplied by a client
   * @return the normalized home domain, or null if none was given
   */
  private static String normalizeHomeDomain(String homeDomain) {
    return homeDomain == null
        ? null
        : homeDomain.toLowerCase(Locale.ROOT).replaceFirst("^https?://", "");
  }

  /**
   * Checks a home domain against the configured home domains with the matcher SEP-10 uses, on
   * normalized values.
   *
   * @param homeDomain the home domain supplied by a client, or null if it is missing
   * @return true if the home domain is not empty and is exactly a configured domain or matches a
   *     configured wildcard
   */
  private boolean isHomeDomainAllowed(String homeDomain) {
    if (homeDomain == null || homeDomain.length() > MAX_HOME_DOMAIN_LENGTH) {
      return false;
    }
    String normalized = normalizeHomeDomain(homeDomain);
    if (normalized.isEmpty()) {
      return false;
    }
    List<String> configured =
        sep45Config.getHomeDomains().stream().map(Sep45Service::normalizeHomeDomain).toList();
    return ClientDomainHelper.isDomainNameMatch(configured, normalized);
  }

  private void validateClientDomainAllowed(String clientDomain) throws SepNotAuthorizedException {
    List<String> clientAllowList = sep45Config.getClientAllowList();
    if (clientAllowList != null && !clientAllowList.isEmpty()) {
      List<String> allowList = sep45Config.getAllowedClientDomains();
      if (!allowList.contains(clientDomain)) {
        throw new SepNotAuthorizedException("client_domain is not allow-listed");
      }
    }
  }
}
