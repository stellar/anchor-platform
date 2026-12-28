package org.stellar.anchor.sep6;

import static io.micrometer.core.instrument.Metrics.counter;
import static org.stellar.anchor.util.AssetHelper.isDepositEnabled;
import static org.stellar.anchor.util.AssetHelper.isWithdrawEnabled;
import static org.stellar.anchor.util.Log.debug;
import static org.stellar.anchor.util.Log.infoF;
import static org.stellar.anchor.util.MemoHelper.*;
import static org.stellar.anchor.util.SepHelper.*;
import static org.stellar.anchor.util.SepHelper.AccountType.Contract;
import static org.stellar.anchor.util.SepHelper.accountType;
import static org.stellar.anchor.util.SepLanguageHelper.validateLanguage;

import com.google.common.collect.ImmutableMap;
import io.micrometer.core.instrument.Counter;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.*;
import org.stellar.anchor.MoreInfoUrlConstructor;
import org.stellar.anchor.api.asset.AssetInfo;
import org.stellar.anchor.api.asset.StellarAssetInfo;
import org.stellar.anchor.api.event.AnchorEvent;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.sep.SepTransactionStatus;
import org.stellar.anchor.api.sep.sep6.*;
import org.stellar.anchor.api.sep.sep6.InfoResponse.*;
import org.stellar.anchor.api.shared.FeeDetails;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.WebAuthJwt;
import org.stellar.anchor.config.LanguageConfig;
import org.stellar.anchor.config.Sep6Config;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.util.*;
import org.stellar.anchor.util.ExchangeAmountsCalculator.Amounts;
import org.stellar.sdk.Memo;

public class Sep6Service {
  /** The size of the {@code location_id} column. */
  static final int MAX_LOCATION_ID_LENGTH = 255;

  private final LanguageConfig languageConfig;
  private final Sep6Config sep6Config;
  private final AssetService assetService;
  private final SepRequestValidator requestValidator;
  private final Sep6TransactionStore txnStore;
  private final ExchangeAmountsCalculator exchangeAmountsCalculator;
  private final EventService.Session eventSession;
  private final InfoResponse infoResponse;
  private final MoreInfoUrlConstructor moreInfoUrlConstructor;
  private final Counter sep6TransactionRequestedCounter =
      counter(MetricConstants.SEP6_TRANSACTION_REQUESTED);
  private final Counter sep6TransactionQueriedCounter =
      counter(MetricConstants.SEP6_TRANSACTION_QUERIED);
  private final Counter sep6TransactionPatchedCounter =
      counter(MetricConstants.SEP6_TRANSACTION_PATCHED);
  private final Counter sep6WithdrawalCounter =
      counter(
          MetricConstants.SEP6_TRANSACTION_CREATED,
          MetricConstants.TYPE,
          MetricConstants.TV_SEP6_WITHDRAWAL);
  private final Counter sep6WithdrawalExchangeCounter =
      counter(
          MetricConstants.SEP6_TRANSACTION_CREATED,
          MetricConstants.TYPE,
          MetricConstants.TV_SEP6_WITHDRAWAL_EXCHANGE);
  private final Counter sep6DepositCounter =
      counter(
          MetricConstants.SEP6_TRANSACTION_CREATED,
          MetricConstants.TYPE,
          MetricConstants.TV_SEP6_DEPOSIT);
  private final Counter sep6DepositExchangeCounter =
      counter(
          MetricConstants.SEP6_TRANSACTION_CREATED,
          MetricConstants.TYPE,
          MetricConstants.TV_SEP6_DEPOSIT_EXCHANGE);

  public Sep6Service(
      LanguageConfig languageConfig,
      Sep6Config sep6Config,
      AssetService assetService,
      SepRequestValidator requestValidator,
      Sep6TransactionStore txnStore,
      ExchangeAmountsCalculator exchangeAmountsCalculator,
      EventService eventService,
      MoreInfoUrlConstructor moreInfoUrlConstructor) {
    this.languageConfig = languageConfig;
    this.sep6Config = sep6Config;
    this.assetService = assetService;
    this.requestValidator = requestValidator;
    this.txnStore = txnStore;
    this.exchangeAmountsCalculator = exchangeAmountsCalculator;
    this.eventSession =
        eventService.createSession(this.getClass().getName(), EventService.EventQueue.TRANSACTION);
    this.infoResponse = buildInfoResponse();
    this.moreInfoUrlConstructor = moreInfoUrlConstructor;
  }

  public InfoResponse getInfo() {
    return infoResponse;
  }

  /**
   * Builds the transaction memo for a deposit/deposit-exchange request. When the caller omits both
   * `account` and `memo` -- falling back entirely to the JWT's own identity -- and the JWT carries
   * a legacy `G...:memo` subject (accountMemo is only ever set for that form, never for a muxed
   * subject, since a muxed M-address already carries its own sub-account identifier), default the
   * memo to that accountMemo (type "id"). Otherwise the created deposit would be addressed to the
   * shared base account with no memo distinguishing this JWT's specific sub-account.
   */
  private Memo resolveDepositMemo(
      WebAuthJwt token, String requestAccount, String requestMemo, String requestMemoType)
      throws AnchorException {
    if (StringHelper.isEmpty(requestAccount)
        && StringHelper.isEmpty(requestMemo)
        && token.getAccountMemo() != null) {
      return makeMemo(token.getAccountMemo(), "id");
    }
    return makeMemo(requestMemo, requestMemoType);
  }

  public StartDepositResponse deposit(WebAuthJwt token, StartDepositRequest request)
      throws AnchorException {
    sep6TransactionRequestedCounter.increment();

    // Pre-validation
    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }

    StellarAssetInfo asset = requestValidator.getDepositAsset(request.getAssetCode());
    String fundingMethod =
        request.getFundingMethod() != null ? request.getFundingMethod() : request.getType();
    requestValidator.validateTypes(
        fundingMethod, asset.getCode(), asset.getSep6().getDeposit().getMethods());

    if (request.getAmount() != null) {
      requestValidator.validateAmount(
          request.getAmount(),
          asset.getCode(),
          asset.getSignificantDecimals(),
          asset.getSep6().getDeposit().getMinAmount(),
          asset.getSep6().getDeposit().getMaxAmount());
    }
    // When omitted, the account established by the JWT is used -- getOwnerAccount() prefers the
    // muxed (M...) address over the demuxed base account, matching webAuthAccount below, so a
    // muxed JWT's sub-account destination isn't silently lost when the caller omits `account`.
    String destinationAccount =
        StringHelper.isEmpty(request.getAccount()) ? token.getOwnerAccount() : request.getAccount();
    requestValidator.validateDestinationAccount(token, destinationAccount);
    validateLocationId(request.getLocationId());

    String id = generateSepTransactionId();
    Sep6TransactionBuilder builder =
        new Sep6TransactionBuilder(txnStore)
            .id(id)
            .transactionId(id)
            .status(SepTransactionStatus.INCOMPLETE.toString())
            .kind(Sep6Transaction.Kind.DEPOSIT.toString())
            .type(fundingMethod)
            .assetCode(request.getAssetCode())
            .assetIssuer(asset.getIssuer())
            .amountExpected(request.getAmount())
            .startedAt(Instant.now())
            .userActionRequiredBy(
                sep6Config.getInitialUserDeadlineSeconds() == null
                    ? null
                    : Instant.now().plusSeconds(sep6Config.getInitialUserDeadlineSeconds()))
            .webAuthAccount(Objects.requireNonNullElse(token.getMuxedAccount(), token.getAccount()))
            .webAuthAccountMemo(token.getAccountMemo())
            .toAccount(destinationAccount)
            .clientDomain(token.getClientDomain())
            .clientName(token.getClientName())
            .locationId(request.getLocationId())
            .requestClientIpAddress(request.getRequestClientIpAddress());

    if (accountType(token.getAccount()) == Contract) {
      if (request.getMemoType() != null && !request.getMemoType().equalsIgnoreCase("id")) {
        infoF(
            "If the request account:{} is a C-account, the memo_type must be set to 'id'",
            token.getAccount());
        throw new SepValidationException(
            "C-account requires 'memo_type' to be set to 'id' in the request");
      }
    }

    Memo memo =
        resolveDepositMemo(token, request.getAccount(), request.getMemo(), request.getMemoType());

    if (memo != null) {
      debug("Set the transaction memo.", memo);
      builder.memo(memo.toString());
      builder.memoType(memoTypeString(memoType(memo)));
    }

    Sep6Transaction txn = builder.build();
    txnStore.save(txn);

    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("6")
            .type(AnchorEvent.Type.TRANSACTION_CREATED)
            .transaction(TransactionMapper.toGetTransactionResponse(txn, assetService))
            .build());

    sep6DepositCounter.increment();
    return StartDepositResponse.builder()
        .how("Check the transaction for more information about how to deposit.")
        .id(txn.getId())
        .build();
  }

  @Transactional(rollbackOn = {AnchorException.class, RuntimeException.class})
  public StartDepositResponse depositExchange(WebAuthJwt token, StartDepositExchangeRequest request)
      throws AnchorException {
    sep6TransactionRequestedCounter.increment();

    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }

    AssetInfo sellAsset = assetService.getAssetById(request.getSourceAsset());
    if (sellAsset == null) {
      throw new SepValidationException(
          String.format("invalid operation for asset %s", request.getSourceAsset()));
    }

    StellarAssetInfo buyAsset = requestValidator.getDepositAsset(request.getDestinationAsset());
    String fundingMethod =
        request.getFundingMethod() != null ? request.getFundingMethod() : request.getType();
    requestValidator.validateTypes(
        fundingMethod, buyAsset.getCode(), buyAsset.getSep6().getDeposit().getMethods());
    requestValidator.validateAmount(
        request.getAmount(), sellAsset.getCode(), sellAsset.getSignificantDecimals(), null, null);
    // See deposit() above for why getOwnerAccount() (not getAccount()) is the correct fallback.
    String destinationAccount =
        StringHelper.isEmpty(request.getAccount()) ? token.getOwnerAccount() : request.getAccount();
    requestValidator.validateDestinationAccount(token, destinationAccount);
    validateLocationId(request.getLocationId());

    Amounts amounts;
    if (request.getQuoteId() != null) {
      amounts =
          exchangeAmountsCalculator.calculateFromQuote(
              request.getQuoteId(),
              token,
              sellAsset,
              buyAsset,
              request.getAmount(),
              fundingMethod,
              null);
      requestValidator.validateAmount(
          amounts.getAmountOut(),
          buyAsset.getCode(),
          buyAsset.getSignificantDecimals(),
          buyAsset.getSep6().getDeposit().getMinAmount(),
          buyAsset.getSep6().getDeposit().getMaxAmount());
    } else {
      // TODO(philip): remove this
      // If a quote is not provided, set the fee and out amounts to 0.
      // The business server should use the request_offchain_funds RPC to update the amounts.
      amounts =
          Amounts.builder()
              .amountIn(request.getAmount())
              .amountInAsset(sellAsset.getId())
              .amountOut("0")
              .amountOutAsset(buyAsset.getId())
              .feeDetails(new FeeDetails("0", sellAsset.getId(), null))
              .build();
    }

    Memo memo =
        resolveDepositMemo(token, request.getAccount(), request.getMemo(), request.getMemoType());
    String id = generateSepTransactionId();

    Sep6TransactionBuilder builder =
        new Sep6TransactionBuilder(txnStore)
            .id(id)
            .transactionId(id)
            .status(SepTransactionStatus.INCOMPLETE.toString())
            .kind(Sep6Transaction.Kind.DEPOSIT_EXCHANGE.toString())
            .type(fundingMethod)
            .assetCode(buyAsset.getCode())
            .assetIssuer(buyAsset.getIssuer())
            .amountIn(amounts.getAmountIn())
            .amountInAsset(amounts.getAmountInAsset())
            .amountOut(amounts.getAmountOut())
            .amountOutAsset(amounts.getAmountOutAsset())
            .feeDetails(amounts.getFeeDetails())
            .amountExpected(request.getAmount())
            .startedAt(Instant.now())
            .userActionRequiredBy(
                sep6Config.getInitialUserDeadlineSeconds() == null
                    ? null
                    : Instant.now().plusSeconds(sep6Config.getInitialUserDeadlineSeconds()))
            .webAuthAccount(Objects.requireNonNullElse(token.getMuxedAccount(), token.getAccount()))
            .webAuthAccountMemo(token.getAccountMemo())
            .toAccount(destinationAccount)
            .clientDomain(token.getClientDomain())
            .clientName(token.getClientName())
            .quoteId(request.getQuoteId())
            .locationId(request.getLocationId())
            .requestClientIpAddress(request.getRequestClientIpAddress());

    if (memo != null) {
      debug("Set the transaction memo.", memo);
      builder.memo(memo.toString());
      builder.memoType(memoTypeString(memoType(memo)));
    }

    Sep6Transaction txn = builder.build();
    txnStore.save(txn);

    if (request.getQuoteId() != null) {
      exchangeAmountsCalculator.bindQuoteToTransaction(request.getQuoteId(), id);
    }

    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("6")
            .type(AnchorEvent.Type.TRANSACTION_CREATED)
            .transaction(TransactionMapper.toGetTransactionResponse(txn, assetService))
            .build());

    sep6DepositExchangeCounter.increment();
    return StartDepositResponse.builder()
        .how("Check the transaction for more information about how to deposit.")
        .id(id)
        .build();
  }

  public StartWithdrawResponse withdraw(WebAuthJwt token, StartWithdrawRequest request)
      throws AnchorException {
    sep6TransactionRequestedCounter.increment();

    // Pre-validation
    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }

    StellarAssetInfo asset = requestValidator.getWithdrawAsset(request.getAssetCode());
    String fundingMethod =
        request.getFundingMethod() != null ? request.getFundingMethod() : request.getType();
    requestValidator.validateTypes(
        fundingMethod, asset.getCode(), asset.getSep6().getWithdraw().getMethods());

    if (request.getAmount() != null) {
      requestValidator.validateAmount(
          request.getAmount(),
          asset.getCode(),
          asset.getSignificantDecimals(),
          asset.getSep6().getWithdraw().getMinAmount(),
          asset.getSep6().getWithdraw().getMaxAmount());
    }
    // See deposit() above for why getOwnerAccount() (not getAccount()) is the correct fallback.
    String sourceAccount =
        StringHelper.isEmpty(request.getAccount()) ? token.getOwnerAccount() : request.getAccount();
    requestValidator.validateDestinationAccount(token, sourceAccount);
    validateRefundMemo(request.getRefundMemo(), request.getRefundMemoType());
    validateLocationId(request.getLocationId());

    String id = generateSepTransactionId();

    Sep6TransactionBuilder builder =
        new Sep6TransactionBuilder(txnStore)
            .id(id)
            .transactionId(id)
            .status(SepTransactionStatus.INCOMPLETE.toString())
            .kind(Sep6Transaction.Kind.WITHDRAWAL.toString())
            .type(fundingMethod)
            .assetCode(request.getAssetCode())
            .assetIssuer(asset.getIssuer())
            .amountIn(request.getAmount())
            .amountInAsset(asset.getId())
            .amountExpected(request.getAmount())
            .startedAt(Instant.now())
            .userActionRequiredBy(
                sep6Config.getInitialUserDeadlineSeconds() == null
                    ? null
                    : Instant.now().plusSeconds(sep6Config.getInitialUserDeadlineSeconds()))
            .webAuthAccount(Objects.requireNonNullElse(token.getMuxedAccount(), token.getAccount()))
            .webAuthAccountMemo(token.getAccountMemo())
            .fromAccount(sourceAccount)
            .clientDomain(token.getClientDomain())
            .clientName(token.getClientName())
            .refundMemo(request.getRefundMemo())
            .refundMemoType(request.getRefundMemoType())
            .locationId(request.getLocationId())
            .requestClientIpAddress(request.getRequestClientIpAddress());

    Sep6Transaction txn = builder.build();
    txnStore.save(txn);

    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("6")
            .type(AnchorEvent.Type.TRANSACTION_CREATED)
            .transaction(TransactionMapper.toGetTransactionResponse(txn, assetService))
            .build());

    sep6WithdrawalCounter.increment();
    return StartWithdrawResponse.builder().id(txn.getId()).build();
  }

  @Transactional(rollbackOn = {AnchorException.class, RuntimeException.class})
  public StartWithdrawResponse withdrawExchange(
      WebAuthJwt token, StartWithdrawExchangeRequest request) throws AnchorException {
    sep6TransactionRequestedCounter.increment();

    // Pre-validation
    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }

    AssetInfo buyAsset = assetService.getAssetById(request.getDestinationAsset());
    if (buyAsset == null) {
      throw new SepValidationException(
          String.format("invalid operation for asset %s", request.getDestinationAsset()));
    }

    StellarAssetInfo sellAsset = requestValidator.getWithdrawAsset(request.getSourceAsset());
    String fundingMethod =
        request.getFundingMethod() != null ? request.getFundingMethod() : request.getType();
    requestValidator.validateTypes(
        fundingMethod, sellAsset.getCode(), sellAsset.getSep6().getWithdraw().getMethods());
    requestValidator.validateAmount(
        request.getAmount(),
        sellAsset.getCode(),
        sellAsset.getSignificantDecimals(),
        sellAsset.getSep6().getWithdraw().getMinAmount(),
        sellAsset.getSep6().getWithdraw().getMaxAmount());
    // See deposit() above for why getOwnerAccount() (not getAccount()) is the correct fallback.
    String sourceAccount =
        StringHelper.isEmpty(request.getAccount()) ? token.getOwnerAccount() : request.getAccount();
    requestValidator.validateDestinationAccount(token, sourceAccount);
    validateRefundMemo(request.getRefundMemo(), request.getRefundMemoType());
    validateLocationId(request.getLocationId());

    String id = generateSepTransactionId();

    Amounts amounts;
    if (request.getQuoteId() != null) {
      amounts =
          exchangeAmountsCalculator.calculateFromQuote(
              request.getQuoteId(),
              token,
              sellAsset,
              buyAsset,
              request.getAmount(),
              null,
              fundingMethod);
    } else {
      // TODO(philip): remove this
      // If a quote is not provided, set the fee and out amounts to 0.
      // The business server should use the request_onchain_funds RPC to update the amounts.
      amounts =
          Amounts.builder()
              .amountIn(request.getAmount())
              .amountInAsset(sellAsset.getId())
              .amountOut("0")
              .amountOutAsset(buyAsset.getId())
              .feeDetails(new FeeDetails("0", sellAsset.getId(), null))
              .build();
    }

    Sep6TransactionBuilder builder =
        new Sep6TransactionBuilder(txnStore)
            .id(id)
            .transactionId(id)
            .status(SepTransactionStatus.INCOMPLETE.toString())
            .kind(Sep6Transaction.Kind.WITHDRAWAL_EXCHANGE.toString())
            .type(fundingMethod)
            .assetCode(sellAsset.getCode())
            .assetIssuer(sellAsset.getIssuer())
            .amountIn(amounts.getAmountIn())
            .amountInAsset(amounts.getAmountInAsset())
            .amountOut(amounts.getAmountOut())
            .amountOutAsset(amounts.getAmountOutAsset())
            .feeDetails(amounts.getFeeDetails())
            .amountExpected(request.getAmount())
            .startedAt(Instant.now())
            .userActionRequiredBy(
                sep6Config.getInitialUserDeadlineSeconds() == null
                    ? null
                    : Instant.now().plusSeconds(sep6Config.getInitialUserDeadlineSeconds()))
            .webAuthAccount(Objects.requireNonNullElse(token.getMuxedAccount(), token.getAccount()))
            .webAuthAccountMemo(token.getAccountMemo())
            .fromAccount(sourceAccount)
            .clientDomain(token.getClientDomain())
            .clientName(token.getClientName())
            .refundMemo(request.getRefundMemo())
            .refundMemoType(request.getRefundMemoType())
            .locationId(request.getLocationId())
            .quoteId(request.getQuoteId())
            .requestClientIpAddress(request.getRequestClientIpAddress());

    Sep6Transaction txn = builder.build();
    txnStore.save(txn);

    if (request.getQuoteId() != null) {
      exchangeAmountsCalculator.bindQuoteToTransaction(request.getQuoteId(), id);
    }

    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("6")
            .type(AnchorEvent.Type.TRANSACTION_CREATED)
            .transaction(TransactionMapper.toGetTransactionResponse(txn, assetService))
            .build());

    sep6WithdrawalExchangeCounter.increment();
    return StartWithdrawResponse.builder().id(txn.getId()).build();
  }

  // Validates the refund_memo/refund_memo_type pair the same way Sep31Service does: both must be
  // specified together, or both omitted. The presence check is done explicitly (with the correct
  // field names) rather than relying on makeMemo's own message, which assumes a "memo_type" field
  // that doesn't exist on this endpoint. makeMemo is still used to validate the type/value
  // combination once both are known to be present.
  private void validateRefundMemo(String refundMemo, String refundMemoType)
      throws SepValidationException {
    if (StringHelper.isEmpty(refundMemo) != StringHelper.isEmpty(refundMemoType)) {
      throw new SepValidationException(
          "refund_memo and refund_memo_type must both be specified or both be omitted");
    }
    // makeMemo doesn't consistently report malformed values as SepValidationException (some
    // failures surface as a plain SepException or IllegalArgumentException, both of which the
    // global exception handler maps to 500 instead of the 400 required for bad request input) —
    // preserve an existing validation exception as-is, and wrap anything else as one.
    try {
      makeMemo(refundMemo, refundMemoType);
    } catch (SepValidationException e) {
      throw e;
    } catch (SepException | IllegalArgumentException e) {
      throw new SepValidationException(
          String.format("Invalid refund_memo/refund_memo_type: %s", e.getMessage()), e);
    }
  }

  // The anchor owns the catalog of locations, so the value is only checked against what the
  // location_id column can store.
  private void validateLocationId(String locationId) throws SepValidationException {
    if (locationId == null) {
      return;
    }
    if (locationId.length() > MAX_LOCATION_ID_LENGTH) {
      throw new SepValidationException(
          String.format("location_id exceeds %d characters", MAX_LOCATION_ID_LENGTH));
    }
    if (locationId.indexOf('\0') >= 0) {
      throw new SepValidationException("location_id contains a NUL character");
    }
  }

  public GetTransactionsResponse findTransactions(WebAuthJwt token, GetTransactionsRequest request)
      throws SepException {
    // Pre-validation
    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }
    String tokenAccount = Objects.requireNonNullElse(token.getMuxedAccount(), token.getAccount());
    if (!StringHelper.isEmpty(request.getAccount()) && !request.getAccount().equals(tokenAccount)) {
      throw new SepNotAuthorizedException("account does not match token");
    }
    if (assetService.getAsset(request.getAssetCode()) == null) {
      throw new SepValidationException(
          String.format("asset code %s not supported", request.getAssetCode()));
    }

    // Query the transaction store
    List<Sep6Transaction> transactions =
        txnStore.findTransactions(tokenAccount, token.getAccountMemo(), request);
    List<Sep6TransactionResponse> responses = new ArrayList<>();
    // the language is the same for every row: validate it once per request
    String lang = validateLanguage(languageConfig, request.getLang());
    for (Sep6Transaction txn : transactions) {
      Sep6TransactionResponse tr = Sep6TransactionUtils.fromTxn(txn, moreInfoUrlConstructor, lang);
      responses.add(tr);
    }

    sep6TransactionQueriedCounter.increment();
    return new GetTransactionsResponse(responses);
  }

  public Sep6GetTransactionResponse findTransaction(WebAuthJwt token, GetTransactionRequest request)
      throws AnchorException {
    // Pre-validation
    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }

    // Query the transaction store
    Sep6Transaction txn;
    if (request.getId() != null) {
      txn = txnStore.findByTransactionId(request.getId());
    } else if (request.getStellarTransactionId() != null) {
      txn = txnStore.findByStellarTransactionId(request.getStellarTransactionId());
    } else if (request.getExternalTransactionId() != null) {
      txn = txnStore.findByExternalTransactionId(request.getExternalTransactionId());
    } else {
      throw new SepValidationException(
          "One of id, stellar_transaction_id, or external_transaction_id is required");
    }

    // Validate the transaction. M-prefixed stored values (post-fix muxed-aware
    // storage) require an exact muxed match; non-muxed stored values fall back to
    // the underlying G so that legacy rows predating muxed-aware storage remain
    // reachable by their original creator. The listing endpoint stays strict, so
    // legacy rows are reachable by direct ID only — they are not enumerable.
    txn = requireOwnedTransaction(txn, token);

    sep6TransactionQueriedCounter.increment();
    String lang = validateLanguage(languageConfig, request.getLang());
    return new Sep6GetTransactionResponse(
        Sep6TransactionUtils.fromTxn(txn, moreInfoUrlConstructor, lang));
  }

  /**
   * Applies a wallet's answer to a {@code pending_transaction_info_update} request, per SEP-6
   * "PATCH Transaction". On success the transaction returns to {@code pending_anchor} and the
   * supplied field values are persisted for the business server to read back.
   *
   * @param token the requesting SEP-10/SEP-45 token.
   * @param request the PATCH request, with {@code id} set from the path.
   * @return the transaction in its new state, in the same shape {@code GET /transaction} returns.
   * @throws AnchorException on every rejection defined by S6PQ-05..14.
   */
  @Transactional(rollbackOn = {AnchorException.class, RuntimeException.class})
  public Sep6GetTransactionResponse patchTransaction(
      WebAuthJwt token, Sep6PatchTransactionRequest request) throws AnchorException {
    if (token == null) {
      throw new SepNotAuthorizedException("missing token");
    }
    if (request == null) {
      throw new SepValidationException("missing request");
    }

    Sep6Transaction txn =
        requireOwnedTransaction(txnStore.findByTransactionId(request.getId()), token);

    if (!Objects.equals(
        txn.getStatus(), SepTransactionStatus.PENDING_TRANSACTION_INFO_UPDATE.toString())) {
      infoF("Transaction ({}) does not need update", txn.getId());
      throw new BadRequestException(
          String.format("transaction (id=%s) does not need update", txn.getId()));
    }

    validatePatchTransactionFields(txn, request);

    Map<String, String> fields = txn.getFields();
    if (fields == null) {
      fields = new HashMap<>();
    }
    fields.putAll(request.getTransaction());
    txn.setFields(fields);
    txn.setStatus(SepTransactionStatus.PENDING_ANCHOR.toString());
    txn.setRequiredInfoUpdates(null);
    txn.setRequiredInfoMessage(null);
    txn.setUpdatedAt(Instant.now());

    Sep6Transaction savedTxn = txnStore.save(txn);
    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("6")
            .type(AnchorEvent.Type.TRANSACTION_STATUS_CHANGED)
            .transaction(TransactionMapper.toGetTransactionResponse(savedTxn, assetService))
            .build());

    sep6TransactionPatchedCounter.increment();
    String lang = validateLanguage(languageConfig, null);
    return new Sep6GetTransactionResponse(
        Sep6TransactionUtils.fromTxn(savedTxn, moreInfoUrlConstructor, lang));
  }

  private InfoResponse buildInfoResponse() {
    InfoResponse response =
        InfoResponse.builder()
            .deposit(new HashMap<>())
            .depositExchange(new HashMap<>())
            .withdraw(new HashMap<>())
            .withdrawExchange(new HashMap<>())
            .fee(
                FeeResponse.builder()
                    .enabled(false)
                    .description("Fee endpoint is not supported.")
                    .build())
            .transactions(
                TransactionsResponse.builder().enabled(true).authenticationRequired(true).build())
            .transaction(
                TransactionResponse.builder().enabled(true).authenticationRequired(true).build())
            .features(
                FeaturesResponse.builder()
                    .accountCreation(sep6Config.getFeatures().isAccountCreation())
                    .claimableBalances(sep6Config.getFeatures().isClaimableBalances())
                    .build())
            .build();

    for (StellarAssetInfo asset : assetService.getStellarAssets()) {
      if (isDepositEnabled(asset.getSep6())) {
        List<String> methods = asset.getSep6().getDeposit().getMethods();
        AssetInfo.Field type =
            AssetInfo.Field.builder()
                .description("type of deposit to make")
                .choices(methods)
                .optional(true)
                .build();

        DepositAssetResponse deposit =
            DepositAssetResponse.builder()
                .enabled(true)
                .authenticationRequired(true)
                .minAmount(asset.getSep6().getDeposit().getMinAmount())
                .maxAmount(asset.getSep6().getDeposit().getMaxAmount())
                .fundingMethods(methods)
                .fields(ImmutableMap.of("type", type))
                .build();

        response.getDeposit().put(asset.getCode(), deposit);
        response.getDepositExchange().put(asset.getCode(), deposit);
      }

      if (isWithdrawEnabled(asset.getSep6())) {
        List<String> methods = asset.getSep6().getWithdraw().getMethods();
        Map<String, WithdrawType> types = new HashMap<>();
        for (String method : methods) {
          types.put(method, WithdrawType.builder().fields(new HashMap<>()).build());
        }
        WithdrawAssetResponse withdraw =
            WithdrawAssetResponse.builder()
                .enabled(true)
                .authenticationRequired(true)
                .minAmount(asset.getSep6().getWithdraw().getMinAmount())
                .maxAmount(asset.getSep6().getWithdraw().getMaxAmount())
                .fundingMethods(methods)
                .types(types)
                .build();

        response.getWithdraw().put(asset.getCode(), withdraw);
        response.getWithdrawExchange().put(asset.getCode(), withdraw);
      }
    }
    return response;
  }

  /**
   * Confirms a SEP-6 transaction belongs to the requesting token, under the same no-disclosure rule
   * {@link #findTransaction} enforces: an unknown transaction, one created under another account,
   * or one created under the same account with a different memo are all indistinguishable 404s.
   *
   * @param txn the transaction looked up by id/stellar id/external id, or null if none matched.
   * @param token the requesting SEP-10/SEP-45 token.
   * @return the same transaction, for chaining.
   * @throws NotFoundException if the transaction is null, or doesn't belong to the token's account
   *     and memo.
   */
  private Sep6Transaction requireOwnedTransaction(Sep6Transaction txn, WebAuthJwt token)
      throws NotFoundException {
    if (txn == null || !webAuthAccountMatches(txn.getWebAuthAccount(), token)) {
      throw new NotFoundException("transaction not found");
    }
    if (!Objects.equals(txn.getWebAuthAccountMemo(), token.getAccountMemo())) {
      throw new NotFoundException("transaction not found");
    }
    return txn;
  }

  /**
   * Validates a SEP-6 PATCH request's supplied fields against the transaction's {@code
   * required_info_updates}.
   *
   * @param txn is the Sep6Transaction already stored in the database.
   * @param request is the Sep6PatchTransactionRequest request.
   * @throws BadRequestException if the stored transaction is not expecting any info update.
   * @throws BadRequestException if the request carries no fields.
   * @throws BadRequestException if a supplied field is not expected, has a null value, or a
   *     requested field is missing.
   */
  void validatePatchTransactionFields(Sep6Transaction txn, Sep6PatchTransactionRequest request)
      throws BadRequestException {
    List<String> expectedFields = txn.getRequiredInfoUpdates();
    if (expectedFields == null || expectedFields.isEmpty()) {
      infoF("Transaction ({}) is not expecting any updates", txn.getId());
      throw new BadRequestException(
          String.format("Transaction (%s) is not expecting any updates", txn.getId()));
    }

    Map<String, String> requestFields = request.getTransaction();
    if (requestFields == null || requestFields.isEmpty()) {
      infoF("Transaction ({}) patch request is missing fields", txn.getId());
      throw new BadRequestException("transaction must be specified");
    }

    for (Map.Entry<String, String> entry : requestFields.entrySet()) {
      String fieldName = entry.getKey();
      if (!expectedFields.contains(fieldName)) {
        infoF("{} is not a expected field", fieldName);
        throw new BadRequestException(String.format("[%s] is not a expected field", fieldName));
      }
      // A JSON null value deserializes to a null map entry -- without this check it would still
      // count as "supplied" below.
      if (entry.getValue() == null) {
        infoF("{} was patched with a null value", fieldName);
        throw new BadRequestException(String.format("[%s] must not be null", fieldName));
      }
    }
    TransactionFieldsLimits.check("transaction", requestFields);

    for (String fieldName : expectedFields) {
      if (!requestFields.containsKey(fieldName)) {
        infoF("{} is required but was not provided", fieldName);
        throw new BadRequestException(String.format("[%s] is required", fieldName));
      }
    }
  }

  /**
   * Whether the stored web_auth_account belongs to the requesting token. M-prefixed stored values
   * (post-fix muxed-aware storage) require an exact muxed match; non-muxed stored values fall back
   * to the underlying G so that legacy rows predating muxed-aware storage remain reachable by their
   * original creator.
   */
  private static boolean webAuthAccountMatches(String storedAccount, WebAuthJwt token) {
    if (storedAccount == null) {
      return false;
    }
    if (storedAccount.startsWith("M")) {
      return storedAccount.equals(token.getMuxedAccount());
    }
    return storedAccount.equals(token.getAccount());
  }
}
