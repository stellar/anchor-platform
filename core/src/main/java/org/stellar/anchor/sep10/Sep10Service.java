package org.stellar.anchor.sep10;

import static java.lang.String.format;
import static org.stellar.anchor.util.Log.*;
import static org.stellar.anchor.util.MemoHelper.makeMemoId;
import static org.stellar.anchor.util.MetricConstants.SEP10_CHALLENGE_CREATED;
import static org.stellar.anchor.util.MetricConstants.SEP10_CHALLENGE_VALIDATED;
import static org.stellar.anchor.util.StringHelper.isEmpty;
import static org.stellar.sdk.Network.TESTNET;
import static org.stellar.sdk.xdr.SignerKeyType.SIGNER_KEY_TYPE_ED25519;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.sep.sep10.ChallengeRequest;
import org.stellar.anchor.api.sep.sep10.ChallengeResponse;
import org.stellar.anchor.api.sep.sep10.ValidationRequest;
import org.stellar.anchor.api.sep.sep10.ValidationResponse;
import org.stellar.anchor.auth.JwtService;
import org.stellar.anchor.auth.NonceManager;
import org.stellar.anchor.auth.Sep10Jwt;
import org.stellar.anchor.client.ClientFinder;
import org.stellar.anchor.config.SecretConfig;
import org.stellar.anchor.config.Sep10Config;
import org.stellar.anchor.config.StellarNetworkConfig;
import org.stellar.anchor.ledger.LedgerClient;
import org.stellar.anchor.util.ClientDomainHelper;
import org.stellar.anchor.util.Log;
import org.stellar.sdk.*;
import org.stellar.sdk.Sep10Challenge.ChallengeTransaction;
import org.stellar.sdk.exception.InvalidSep10ChallengeException;
import org.stellar.sdk.operations.ManageDataOperation;
import org.stellar.sdk.operations.Operation;
import org.stellar.sdk.xdr.DecoratedSignature;

/** The Sep-10 protocol service. */
public class Sep10Service implements ISep10Service {
  // How long a claimed nonce is retained, at minimum, past the moment it's claimed -- one of two
  // floors combined at the claim site (see generateWebAuthJwt); only needs to outlast how long a
  // single /auth validation can plausibly still be in flight (ledger lookups, JWT signing), not
  // the challenge's own signed max_time or sep10Config.getAuthTimeout() (that's the other floor).
  private static final int SEP10_NONCE_CLAIM_MIN_RETENTION_SECONDS = 3600;

  /** A memo id is a uint64: at most 20 digits ({@code 18446744073709551615}). */
  private static final int MAX_MEMO_LENGTH = 20;

  /**
   * The longest home_domain or client_domain that is looked at: a 253-character host (the longest
   * the matcher accepts), a scheme and ":port" come to 267. Same bound as SEP-45.
   */
  private static final int MAX_DOMAIN_LENGTH = 300;

  /** A G address is 56 characters and a muxed M address 69; no longer string is an account. */
  private static final int MAX_ACCOUNT_LENGTH = 69;

  final StellarNetworkConfig stellarNetworkConfig;
  final SecretConfig secretConfig;
  final Sep10Config sep10Config;
  final LedgerClient ledgerClient;
  final JwtService jwtService;
  final ClientFinder clientFinder;
  final NonceManager nonceManager;
  final String serverAccountId;
  final Counter sep10ChallengeCreatedCounter = Metrics.counter(SEP10_CHALLENGE_CREATED);
  final Counter sep10ChallengeValidatedCounter = Metrics.counter(SEP10_CHALLENGE_VALIDATED);

  public Sep10Service(
      StellarNetworkConfig stellarNetworkConfig,
      SecretConfig secretConfig,
      Sep10Config sep10Config,
      LedgerClient ledgerClient,
      JwtService jwtService,
      ClientFinder clientFinder,
      NonceManager nonceManager) {
    debug("appConfig:", stellarNetworkConfig);
    debug("sep10Config:", sep10Config);
    this.stellarNetworkConfig = stellarNetworkConfig;
    this.secretConfig = secretConfig;
    this.sep10Config = sep10Config;
    this.ledgerClient = ledgerClient;
    this.jwtService = jwtService;
    this.clientFinder = clientFinder;
    this.nonceManager = nonceManager;
    this.serverAccountId =
        KeyPair.fromSecretSeed(secretConfig.getSep10SigningSeed()).getAccountId();
    Log.info("Sep10Service initialized.");
  }

  public ChallengeResponse createChallenge(
      @NotNull ChallengeRequest request, @Nullable String authorization)
      throws SepException, BadRequestException {
    info("Creating SEP-10 challenge.");

    // Refuse values longer than any valid one before they are validated, logged or copied
    validateChallengeRequestLengths(request);
    // pre validation to be defined by the anchor
    preChallengeRequestValidation(request);
    // Basic request validation, including null, account format, etc
    validateChallengeRequestFormat(request);
    // validate client_attribution, custodial/non-custodial wallet, etc
    validateChallengeRequestClient(request);
    // Validate the validity of the memo
    Memo memo = validateChallengeRequestMemo(request);

    // Non-custodial case
    if (!isEmpty(request.getClientDomain())) {
      debugF("Fetching SIGNING_KEY from client_domain: {}", request.getClientDomain());
      String clientDomainSigningKey =
          fetchSigningKeyFromClientDomainBounded(request.getClientDomain());
      debugF("SIGNING_KEY from client_domain fetched: {}", clientDomainSigningKey);

      // Check authorization
      validateAuthorization(request, authorization, clientDomainSigningKey);
      // post validations to be defined by the anchor
      postChallengeRequestValidation(request);
      // increment counter
      incrementChallengeRequestCreatedCounter();
      // Create the challenge
      return createChallengeResponse(request, memo, clientDomainSigningKey);
    }
    // Custodial case
    else {
      // Check authorization
      validateAuthorization(request, authorization, null);
      // post validations to be defined by the anchor
      postChallengeRequestValidation(request);
      // increment counter
      incrementChallengeRequestCreatedCounter();
      // Create the challenge
      return createChallengeResponse(request, memo, null);
    }
  }

  public ValidationResponse validateChallenge(ValidationRequest request) throws SepException {
    info("Validating SEP-10 challenge.");

    ChallengeTransaction challenge = parseChallenge(request);

    // pre validation to be defined by the anchor
    preValidateRequestValidation(request, challenge);

    String homeDomain = validateChallengeTransactionHomeDomain(challenge);

    // fetch the client domain from the transaction
    String clientDomain = fetchClientDomain(challenge);
    // fetch the account response from the ledger
    LedgerClient.Account account = fetchAccount(request, challenge, clientDomain);

    if (account == null) {
      // The account does not exist from Horizon, using the client's master key to verify.
      return ValidationResponse.of(generateWebAuthJwt(challenge, clientDomain, homeDomain));
    }
    // Since the account exists, we should check the signers and the client domain
    validateChallengeRequest(request, account, clientDomain);
    // Generate the JWT token
    return ValidationResponse.of(generateWebAuthJwt(challenge, clientDomain, homeDomain));
  }

  @Override
  public String validateChallengeTransactionHomeDomain(ChallengeTransaction challenge)
      throws SepValidationException {
    String homeDomain;
    try {
      homeDomain = challenge.getMatchedHomeDomain();
    } catch (Throwable e) {
      throw new SepValidationException("Invalid challenge transaction.");
    }

    if (!ClientDomainHelper.isDomainNameMatch(sep10Config.getHomeDomains(), homeDomain)) {
      throw new SepValidationException(format("Invalid home_domain. %s", homeDomain));
    }

    return homeDomain;
  }

  @Override
  public ChallengeResponse createChallengeResponse(
      ChallengeRequest request, Memo memo, String clientSigningKey) throws SepException {
    try {
      // create challenge transaction
      Transaction txn = newChallenge(request, clientSigningKey, memo);

      // Convert the challenge to response
      trace("SEP-10 challenge txn:", txn);
      ChallengeResponse challengeResponse =
          ChallengeResponse.of(
              txn.toEnvelopeXdrBase64(), stellarNetworkConfig.getStellarNetworkPassphrase());
      trace("challengeResponse:", challengeResponse);
      return challengeResponse;
    } catch (InvalidSep10ChallengeException ex) {
      warnEx(ex);
      throw new SepException("Failed to create the sep-10 challenge.", ex);
    }
  }

  Transaction newChallenge(ChallengeRequest request, String clientSigningKey, Memo memo) {

    KeyPair signer = KeyPair.fromSecretSeed(secretConfig.getSep10SigningSeed());
    long now = Instant.now().getEpochSecond();

    return Sep10ChallengeWrapper.instance()
        .newChallenge(
            signer,
            new Network(stellarNetworkConfig.getStellarNetworkPassphrase()),
            request.getAccount(),
            request.getHomeDomain(),
            sep10Config.getWebAuthDomain(),
            new TimeBounds(now, now + sep10Config.getAuthTimeout()),
            (request.getClientDomain() == null) ? "" : request.getClientDomain(),
            (clientSigningKey == null) ? "" : clientSigningKey,
            memo);
  }

  void validateChallengeRequestLengths(ChallengeRequest request) throws SepValidationException {
    refuseIfLonger("account", request.getAccount(), MAX_ACCOUNT_LENGTH);
    refuseIfLonger("memo", request.getMemo(), MAX_MEMO_LENGTH);
    refuseIfLonger("home_domain", request.getHomeDomain(), MAX_DOMAIN_LENGTH);
    refuseIfLonger("client_domain", request.getClientDomain(), MAX_DOMAIN_LENGTH);
  }

  private static void refuseIfLonger(String name, String value, int max)
      throws SepValidationException {
    if (value != null && value.length() > max) {
      infoF("SEP-10 challenge request refused: {} is too long, length={}", name, value.length());
      throw new SepValidationException(name + " is too long.");
    }
  }

  @Override
  public Memo validateChallengeRequestMemo(ChallengeRequest request) throws SepException {
    // Validate memo. It should be a positive uint64 integer if not null.
    try {
      if (request.getMemo() != null) {
        return makeMemoId(request.getMemo());
      } else {
        return null;
      }
    } catch (NumberFormatException e) {
      infoF(
          "invalid memo format, length={}. Only MEMO_ID is supported", request.getMemo().length());
      throw new SepValidationException("Invalid memo format. Only MEMO_ID is supported");
    }
  }

  @Override
  public void validateChallengeRequestClient(ChallengeRequest request) throws SepException {
    boolean custodialWallet = false;
    if (sep10Config.getKnownCustodialAccountList() != null) {
      custodialWallet =
          sep10Config.getKnownCustodialAccountList().contains(request.getAccount().trim());
    }

    if (custodialWallet && request.getClientDomain() != null) {
      throw new SepValidationException(
          "client_domain must not be specified if the account is an custodial-wallet account");
    }

    if (!custodialWallet && sep10Config.isClientAttributionRequired()) {
      if (request.getClientDomain() == null) {
        info("client_domain is required but not provided");
        throw new SepValidationException("client_domain is required");
      }

      List<String> allowList = sep10Config.getAllowedClientDomains();
      if (!allowList.contains(request.getClientDomain())) {
        infoF(
            "client_domain provided is not in the configured allow list, length={}",
            request.getClientDomain().length());
        throw new SepNotAuthorizedException("unable to process");
      }
    } else if (!custodialWallet
        && request.getClientDomain() != null
        && sep10Config.getClientAllowList() != null
        && !sep10Config.getClientAllowList().isEmpty()) {
      List<String> allowList = sep10Config.getAllowedClientDomains();
      if (!allowList.contains(request.getClientDomain())) {
        infoF(
            "client_domain provided is not in the configured allow list, length={}",
            request.getClientDomain().length());
        throw new SepNotAuthorizedException("unable to process");
      }
    }
  }

  @Override
  public void validateChallengeRequestFormat(ChallengeRequest request) throws SepException {
    // Make sure the request is requested for the correct home domain
    validateHomeDomain(request);
    // Validate request account format
    validateAccountFormat(request);
  }

  @Override
  public void preChallengeRequestValidation(ChallengeRequest request) {
    // NOOP. To be overridden.
  }

  @Override
  public void postChallengeRequestValidation(ChallengeRequest request) {
    // NOOP. To be overridden.
  }

  @Override
  public void incrementChallengeRequestCreatedCounter() {
    sep10ChallengeCreatedCounter.increment();
  }

  @Override
  public void preValidateRequestValidation(
      ValidationRequest request, ChallengeTransaction challenge) {
    // NOOP. To be overridden.
  }

  @Override
  public void incrementValidationRequestValidatedCounter() {
    sep10ChallengeValidatedCounter.increment();
  }

  String fetchSigningKeyFromClientDomainBounded(String clientDomain) throws SepException {
    return ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(
        clientDomain,
        !stellarNetworkConfig
            .getStellarNetworkPassphrase()
            .equals(Network.PUBLIC.getNetworkPassphrase()));
  }

  void validateAuthorization(
      @NotNull ChallengeRequest request,
      @Nullable String authorization,
      @Nullable String clientSigningKey)
      throws SepException {
    if (authorization == null || authorization.isEmpty()) {
      if (sep10Config.isRequireAuthHeader()) {
        throw new SepMissingAuthHeaderException("Authorization header is required");
      }

      return;
    }

    if (!authorization.startsWith("Bearer")) {
      throw new SepValidationException("Invalid JWT token");
    }

    String token = authorization.replaceAll("^Bearer", "").stripLeading();

    Jws<Claims> jwt;

    // Non-custodial
    if (request.getClientDomain() != null) {
      jwt = jwtService.getHeaderJwt(clientSigningKey, token);
    } else {
      // Custodial
      jwt = jwtService.getHeaderJwt(request.getAccount(), token);
    }

    Claims payload = jwt.getPayload();

    try {
      if (payload.get("exp") == null) {
        throw new SepValidationException("Missing expiration time (exp) in JWT");
      }

      if (Instant.ofEpochSecond(Long.parseLong(payload.get("exp").toString()))
          .isBefore(Instant.now())) {
        throw new SepValidationException("JWT token has expired");
      }
    } catch (NumberFormatException e) {
      throw new SepValidationException("Invalid expiration format: must be UNIX epoch second");
    }

    if (claimNotEqual(payload.get("web_auth_endpoint"), authUrl())) {
      if (stellarNetworkConfig
          .getStellarNetworkPassphrase()
          .equals(TESTNET.getNetworkPassphrase())) {
        // Allow http for testnet
        if (claimNotEqual(payload.get("web_auth_endpoint"), authUrl().replace("https", "http"))) {
          throw new SepValidationException("Invalid web_auth_endpoint in the signed header");
        }
      } else {
        throw new SepValidationException("Invalid web_auth_endpoint in the signed header");
      }
    }

    validateQueryParam(payload, "account", request.getAccount());
    validateQueryParam(payload, "memo", request.getMemo());
    validateQueryParam(payload, "home_domain", request.getHomeDomain());
    validateQueryParam(payload, "client_domain", request.getClientDomain());

    // Validate that client is allowed
    clientFinder.getClientName(request.getClientDomain(), request.getAccount());
  }

  private boolean claimNotEqual(Object claim, String string) {
    return !StringUtils.equals(claim == null ? null : claim.toString(), string);
  }

  void validateQueryParam(Claims payload, String name, String requestParam)
      throws SepValidationException {
    if (claimNotEqual(payload.get(name), requestParam)) {
      throw new SepValidationException(
          "Request query parameter " + name + " doesn't match signed URL query parameter");
    }
  }

  void validateHomeDomain(ChallengeRequest request) throws SepValidationException {
    String homeDomain = request.getHomeDomain();
    String defaultHomeDomain =
        ClientDomainHelper.getDefaultDomainName(sep10Config.getHomeDomains());

    if (homeDomain == null && defaultHomeDomain == null) {
      info("home_domain is required but not provided");
      throw new SepValidationException("home_domain is required");
    } else if (homeDomain == null && !isEmpty(defaultHomeDomain)) {
      debugF("home_domain is not specified. Will use the default: {}", defaultHomeDomain);
      request.setHomeDomain(defaultHomeDomain);
    } else if (!ClientDomainHelper.isDomainNameMatch(sep10Config.getHomeDomains(), homeDomain)) {
      infoF("Bad home_domain, length={}", homeDomain.length());
      throw new SepValidationException("home_domain is not supported.");
    }
  }

  void validateAccountFormat(ChallengeRequest request) throws SepException {
    // Validate account
    if (isEmpty(request.getAccount())) {
      info("client wallet account is required");
      throw new SepValidationException("Invalid account.");
    }
    try {
      KeyPair.fromAccountId(request.getAccount());
    } catch (IllegalArgumentException ex) {
      infoF("client wallet account is invalid, length={}", request.getAccount().length());
      throw new SepValidationException("Invalid account.");
    }
  }

  void validateChallengeRequest(
      ValidationRequest request, LedgerClient.Account account, String clientDomain)
      throws SepValidationException {
    // fetch the signers from the transaction
    Set<Sep10Challenge.Signer> signers = fetchSigners(account);
    // the signatures must be greater than the medium threshold of the account.
    int threshold = account.getThresholds().getMedium();
    Network network = new Network(stellarNetworkConfig.getStellarNetworkPassphrase());
    String homeDomain = extractHomeDomainFromChallengeXdr(request.getTransaction(), network);
    // Before any signature is checked: the SDK checks each signature against every signer that
    // shares its hint, so colliding hints multiply the work of one unauthenticated request.
    rejectCollidingSignatureHints(
        request.getTransaction(), network, signers, account.getAccountId());

    infoF(
        "Verifying challenge threshold. server_account={}, client_domain={}, threshold={}, signers={}",
        shorter(serverAccountId),
        clientDomain,
        threshold,
        signers.size());
    Set<String> verifiedSigners =
        Sep10ChallengeWrapper.instance()
            .verifyChallengeTransactionThreshold(
                request.getTransaction(),
                serverAccountId,
                network,
                homeDomain,
                sep10Config.getWebAuthDomain(),
                threshold,
                signers);
    // The SDK counts the client_domain signer as a client signer for its "signed by a client
    // signer" check and removes it from the returned set afterwards. A medium threshold of 0 is
    // then met by an empty set, so SEP-10's requirement of at least one signature from a signer of
    // the client account must be enforced here.
    validateVerifiedSignersWeight(verifiedSigners, signers, clientDomain, account.getAccountId());
  }

  /**
   * Refuses a challenge whose signatures and account signers share more 4-byte hints than an
   * ordinary login could. The SDK verifies every signature against every signer whose public key
   * ends in the signature's hint, so 19 signatures carrying the hint of 20 signers cost 380 failed
   * checks. An ordinary login has one (signature, signer) pair per client signature and none for
   * the server's signature; the work the SDK may do is therefore bounded by the number of
   * signatures plus one pair of slack, which lets through the one accidental 32-bit collision
   * between two real signers of an account.
   *
   * @param challengeXdr the challenge transaction envelope in base64.
   * @param network the network of the challenge.
   * @param signers the account signers that will be handed to the SDK.
   * @param accountId the client account, for the error message.
   * @throws InvalidSep10ChallengeException if the pairs exceed the signatures plus one.
   */
  void rejectCollidingSignatureHints(
      String challengeXdr, Network network, Set<Sep10Challenge.Signer> signers, String accountId)
      throws InvalidSep10ChallengeException {
    List<DecoratedSignature> signatures =
        AbstractTransaction.fromEnvelopeXdr(challengeXdr, network).getSignatures();

    Map<Integer, Integer> signersByHint = new HashMap<>();
    for (Sep10Challenge.Signer signer : signers) {
      byte[] publicKey = KeyPair.fromAccountId(signer.getKey()).getPublicKey();
      signersByHint.merge(hintOf(publicKey, publicKey.length - 4), 1, Integer::sum);
    }

    long pairs = 0;
    for (DecoratedSignature signature : signatures) {
      pairs += signersByHint.getOrDefault(hintOf(signature.getHint().getSignatureHint(), 0), 0);
    }

    if (pairs > (long) signatures.size() + 1) {
      infoF(
          "Refusing challenge with colliding signature hints. account={}, signatures={}, signers={}, hint_pairs={}",
          shorter(accountId),
          signatures.size(),
          signers.size(),
          pairs);
      throw new InvalidSep10ChallengeException(
          format(
              "Invalid SEP 10 challenge. Too many signatures share a hint with the account's signers. account_id=%s",
              accountId));
    }
  }

  private static int hintOf(byte[] bytes, int offset) {
    return ((bytes[offset] & 0xff) << 24)
        | ((bytes[offset + 1] & 0xff) << 16)
        | ((bytes[offset + 2] & 0xff) << 8)
        | (bytes[offset + 3] & 0xff);
  }

  void validateVerifiedSignersWeight(
      Set<String> verifiedSigners,
      Set<Sep10Challenge.Signer> signers,
      String clientDomain,
      String accountId)
      throws InvalidSep10ChallengeException {
    long totalWeight = 0;
    if (verifiedSigners != null) {
      Map<String, Integer> weights = new HashMap<>();
      signers.forEach(s -> weights.merge(s.getKey(), s.getWeight(), Math::max));
      for (String key : new HashSet<>(verifiedSigners)) {
        totalWeight += Math.max(weights.getOrDefault(key, 0), 0);
      }
    }
    if (totalWeight <= 0) {
      String errorMessage =
          String.format(
              "Invalid SEP 10 challenge. The challenge is not signed by a client account signer with positive weight. account_id=%s",
              accountId);
      infoF("{} client_domain={}", errorMessage, clientDomain);
      throw new InvalidSep10ChallengeException(errorMessage);
    }
  }

  Set<Sep10Challenge.Signer> fetchSigners(LedgerClient.Account account) {
    // Find the signers of the client account. A signer with weight 0 (e.g. a revoked master key)
    // carries no authority and must not satisfy a medium threshold of 0.
    return account.getSigners().stream()
        .filter(as -> as.getType().equals(SIGNER_KEY_TYPE_ED25519.name()))
        .filter(as -> as.getWeight() > 0)
        .map(as -> new Sep10Challenge.Signer(as.getKey(), as.getWeight().intValue()))
        .collect(Collectors.toSet());
  }

  LedgerClient.Account fetchAccount(
      ValidationRequest request, ChallengeTransaction challenge, String clientDomain)
      throws SepValidationException {
    // Check the client's account
    LedgerClient.Account account;
    try {
      infoF("Checking if {} exists in the Stellar network", challenge.getClientAccountId());
      account = ledgerClient.getAccount(challenge.getClientAccountId());
      traceF("challenge account: {}", account);
      return account;
    } catch (AccountNotFoundException ex) {
      infoF("Account {} does not exist in the Stellar Network", challenge.getClientAccountId());
      Set<String> signers = new HashSet<>();
      signers.add(challenge.getClientAccountId());

      infoF(
          "Verifying challenge threshold. server_account={}, client_domain={}, signers={}",
          shorter(serverAccountId),
          clientDomain,
          signers.size());

      if (clientDomain != null && challenge.getTransaction().getSignatures().size() != 3) {
        String errorMessage =
            String.format(
                "Invalid SEP 10 challenge. The client_domain is present and 3 signatures (server, client, and client domain) are expected but %s were found. client_domain=%s, account_id=%s",
                challenge.getTransaction().getSignatures().size(),
                clientDomain,
                challenge.getClientAccountId());
        info(errorMessage);
        throw new InvalidSep10ChallengeException(errorMessage);
      }

      if ((clientDomain == null && challenge.getTransaction().getSignatures().size() != 2)) {
        String errorMessage =
            String.format(
                "Invalid SEP 10 challenge. 2 signatures are expected (server and client) but %s were found. account_id=%s",
                challenge.getTransaction().getSignatures().size(), challenge.getClientAccountId());
        info(errorMessage);
        throw new InvalidSep10ChallengeException(errorMessage);
      }

      Network network = new Network(stellarNetworkConfig.getStellarNetworkPassphrase());
      String homeDomain = extractHomeDomainFromChallengeXdr(request.getTransaction(), network);

      debug("Calling Sep10Challenge.verifyChallengeTransactionSigners");
      Sep10ChallengeWrapper.instance()
          .verifyChallengeTransactionSigners(
              request.getTransaction(),
              serverAccountId,
              network,
              homeDomain,
              sep10Config.getWebAuthDomain(),
              signers);
    } catch (LedgerException ex) {
      throw new SepValidationException("Failed to fetch account: " + ex.getMessage(), ex);
    }
    return null;
  }

  String fetchClientDomain(ChallengeTransaction challenge) {
    String clientDomain = null;
    Operation operation =
        Arrays.stream(challenge.getTransaction().getOperations())
            .filter(
                op ->
                    (op instanceof ManageDataOperation
                        && ((ManageDataOperation) op).getName().equals("client_domain")))
            .findFirst()
            .orElse(null);

    trace("Challenge operation:", operation);
    if (operation != null) {
      clientDomain = new String(((ManageDataOperation) operation).getValue());
    }
    debugF("client_domain: {}", clientDomain);

    return clientDomain;
  }

  ChallengeTransaction parseChallenge(ValidationRequest request) throws SepValidationException {

    if (request == null || isEmpty(request.getTransaction())) {
      throw new SepValidationException("{transaction} is required.");
    }

    if (request.getTransaction().length() > 50_000) {
      throw new SepValidationException("transaction exceeds maximum allowed size");
    }

    String transaction = request.getTransaction();
    Network network = new Network(stellarNetworkConfig.getStellarNetworkPassphrase());
    String homeDomain = extractHomeDomainFromChallengeXdr(transaction, network);

    debug("Parse challenge string.");
    ChallengeTransaction challenge =
        Sep10ChallengeWrapper.instance()
            .readChallengeTransaction(
                transaction,
                serverAccountId,
                new Network(stellarNetworkConfig.getStellarNetworkPassphrase()),
                homeDomain,
                sep10Config.getWebAuthDomain());

    debugF(
        "Challenge parsed. account={}, home_domain={}",
        shorter(challenge.getClientAccountId()),
        challenge.getMatchedHomeDomain());

    trace("challenge:", challenge);

    return challenge;
  }

  String generateWebAuthJwt(ChallengeTransaction challenge, String clientDomain, String homeDomain)
      throws SepException {
    long issuedAt = challenge.getTransaction().getTimeBounds().getMinTime().longValue();
    Memo memo = challenge.getTransaction().getMemo();
    String hash = challenge.getTransaction().hashHex();
    Sep10Jwt webAuthJwt =
        Sep10Jwt.of(
            authUrl(),
            (memo == null || memo instanceof MemoNone)
                ? challenge.getClientAccountId()
                : challenge.getClientAccountId() + ":" + memo,
            issuedAt,
            issuedAt + sep10Config.getJwtTimeout(),
            hash,
            clientDomain,
            homeDomain);

    // Resolve the client name (which itself can fail authorization, e.g. SepNotAuthorizedException)
    // before claiming the nonce below.
    webAuthJwt.setClientName(
        clientFinder.getClientName(clientDomain, challenge.getClientAccountId()));

    // Encode the token before claiming the nonce: encoding is pure (no shared state), so if it
    // fails (e.g. a signing error) the challenge is untouched and a retry can still succeed. Once
    // the nonce is claimed below, that's irreversible -- a failure after that point would burn the
    // challenge without ever handing the client a token.
    debug("jwtToken:", webAuthJwt);
    String token = jwtService.encode(webAuthJwt);

    // Claim the challenge's transaction hash as a nonce only now, immediately before returning the
    // token -- not earlier in this method or in validateChallenge(). Everything above (home
    // domain, account, signers, threshold, client name resolution, and JWT encoding) must succeed
    // first, so that a submission that fails for an unrelated reason doesn't burn the nonce and
    // cause a subsequent, correctly signed retry of the same challenge to be wrongly rejected as a
    // replay.
    //
    // The hash isn't pre-registered when the challenge is created (unlike SEP-45's nonces): it's
    // derivable independently by anyone holding the challenge, so the first successful validation
    // simply claims it directly as used. This avoids an unauthenticated DB write on every
    // GET /auth, and avoids a replay window across a rolling deploy where an old-code replica
    // would otherwise create a challenge with no nonce row for a new-code replica to find.
    //
    // The claim's retention takes the later of two floors -- neither alone is sufficient:
    //
    // 1) A fixed window from the moment of this claim (SEP10_NONCE_CLAIM_MIN_RETENTION_SECONDS).
    //    Anchoring retention only to the challenge's own signed max_time was tried and leaves a
    //    gap: two near-simultaneous submissions of the same challenge can both pass validation up
    //    to this point, and if the first claims the hash and cleanup then removes that row (because
    //    it was retained only until a deadline computed from the challenge's own timing) while the
    //    second is still validating -- a slow ledger lookup or JWT encode is enough -- the second
    //    claim succeeds too, minting a second token for one challenge.
    //
    // 2) The challenge's own signed max_time (plus a second for the SDK's whole-second truncation
    //    of "now" when it checks max_time). Relying only on the fixed window above is *also*
    //    insufficient on its own: sep10.auth_timeout is anchor-configurable with no enforced
    //    ceiling (PropertySep10Config only requires it to be positive), and it determines the
    //    challenge's max_time -- so a longer-than-default auth_timeout can leave the challenge
    //    still validly within its own time bounds well after the fixed window alone would have
    //    let cleanup remove the claim, letting the same hash be claimed again for a second token.
    //
    // Together, the claim can never be removed before both the in-flight-validation window has
    // passed AND the challenge's own signed validity has ended, regardless of how auth_timeout is
    // configured.
    long maxTimeEpochSecond = challenge.getTransaction().getTimeBounds().getMaxTime().longValue();
    Instant challengeNotBefore = Instant.ofEpochSecond(maxTimeEpochSecond).plusSeconds(1);
    if (!nonceManager.claim(hash, SEP10_NONCE_CLAIM_MIN_RETENTION_SECONDS, challengeNotBefore)) {
      throw new SepValidationException("Challenge has already been used or has expired.");
    }

    // Only count a challenge as validated once it's actually going to be redeemed for a JWT --
    // incrementing any earlier (e.g. right after the account/signers are confirmed) would inflate
    // this counter for a challenge that's later rejected as a replay.
    incrementValidationRequestValidatedCounter();

    return token;
  }

  private String authUrl() {
    return "https://" + sep10Config.getWebAuthDomain() + "/auth";
  }

  /**
   * Extracts the home domain from a Stellar SEP-10 challenge transaction represented in XDR format.
   *
   * @param challengeXdr SEP-10 transaction challenge transaction in base64.
   * @param network The network to connect to for verifying and retrieving.
   * @return The extracted home domain from the Manage Data operation within the SEP-10 challenge
   *     transaction.
   * @throws SepValidationException If the transaction is not a valid SEP-10 challenge transaction.
   */
  String extractHomeDomainFromChallengeXdr(String challengeXdr, Network network)
      throws SepValidationException {
    AbstractTransaction parsed;
    try {
      parsed = Transaction.fromEnvelopeXdr(challengeXdr, network);
    } catch (IllegalArgumentException e) {
      throw new SepValidationException("Invalid challenge transaction.");
    }

    if (!(parsed instanceof Transaction)) {
      throw new SepValidationException("Transaction cannot be a fee bump transaction");
    }

    Transaction transaction = (Transaction) parsed;
    if (transaction.getOperations().length < 1) {
      throw new SepValidationException("Transaction requires at least one ManageData operation.");
    }

    // verify that the first operation in the transaction is a Manage Data operation
    Operation operation = transaction.getOperations()[0];
    if (!(operation instanceof ManageDataOperation)) {
      throw new SepValidationException("Operation type should be ManageData.");
    }

    ManageDataOperation manageDataOperation = (ManageDataOperation) operation;
    String homeDomain = manageDataOperation.getName().split(" ")[0];
    if (!ClientDomainHelper.isDomainNameMatch(sep10Config.getHomeDomains(), homeDomain)) {
      throw new SepValidationException(
          "The transaction's operation key name does not include one of the expected home domains.");
    }

    return homeDomain;
  }
}

class Sep10ChallengeWrapper {
  static Sep10ChallengeWrapper instance = new Sep10ChallengeWrapper();

  public static Sep10ChallengeWrapper instance() {
    return instance;
  }

  public synchronized Transaction newChallenge(
      KeyPair signer,
      Network network,
      String clientAccountId,
      String domainName,
      String webAuthDomain,
      TimeBounds timebounds,
      String clientDomain,
      String clientSigningKey,
      Memo memo) {
    return Sep10Challenge.newChallenge(
        signer,
        network,
        clientAccountId,
        domainName,
        webAuthDomain,
        timebounds,
        clientDomain,
        clientSigningKey,
        memo);
  }

  public synchronized ChallengeTransaction readChallengeTransaction(
      String challengeXdr,
      String serverAccountId,
      Network network,
      String domainName,
      String webAuthDomain) {
    return Sep10Challenge.readChallengeTransaction(
        challengeXdr, serverAccountId, network, domainName, webAuthDomain);
  }

  public synchronized void verifyChallengeTransactionSigners(
      String challengeXdr,
      String serverAccountId,
      Network network,
      String domainName,
      String webAuthDomain,
      Set<String> signers) {
    Sep10Challenge.verifyChallengeTransactionSigners(
        challengeXdr, serverAccountId, network, domainName, webAuthDomain, signers);
  }

  public synchronized Set<String> verifyChallengeTransactionThreshold(
      String challengeXdr,
      String serverAccountId,
      Network network,
      String domainName,
      String webAuthDomain,
      int threshold,
      Set<Sep10Challenge.Signer> signers) {
    return Sep10Challenge.verifyChallengeTransactionThreshold(
        challengeXdr, serverAccountId, network, domainName, webAuthDomain, threshold, signers);
  }
}
