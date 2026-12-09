package org.stellar.anchor.sep31;

import static io.micrometer.core.instrument.Metrics.counter;
import static org.stellar.anchor.api.event.AnchorEvent.Type.TRANSACTION_CREATED;
import static org.stellar.anchor.api.event.AnchorEvent.Type.TRANSACTION_STATUS_CHANGED;
import static org.stellar.anchor.api.sep.sep31.Sep31InfoResponse.AssetResponse;
import static org.stellar.anchor.config.Sep31Config.PaymentType.STRICT_SEND;
import static org.stellar.anchor.event.EventService.EventQueue.TRANSACTION;
import static org.stellar.anchor.util.Log.debug;
import static org.stellar.anchor.util.Log.debugF;
import static org.stellar.anchor.util.Log.info;
import static org.stellar.anchor.util.Log.infoF;
import static org.stellar.anchor.util.MathHelper.decimal;
import static org.stellar.anchor.util.MathHelper.formatAmount;
import static org.stellar.anchor.util.MemoHelper.makeMemo;
import static org.stellar.anchor.util.MetricConstants.SEP31_TRANSACTION_CREATED;
import static org.stellar.anchor.util.MetricConstants.SEP31_TRANSACTION_PATCHED;
import static org.stellar.anchor.util.SepHelper.*;
import static org.stellar.anchor.util.SepLanguageHelper.validateLanguage;
import static org.stellar.anchor.util.StringHelper.isEmpty;

import io.micrometer.core.instrument.Counter;
import jakarta.transaction.Transactional;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import lombok.Data;
import lombok.SneakyThrows;
import org.apache.commons.lang3.StringUtils;
import org.stellar.anchor.api.asset.AssetInfo;
import org.stellar.anchor.api.asset.Sep31Info;
import org.stellar.anchor.api.asset.StellarAssetInfo;
import org.stellar.anchor.api.callback.*;
import org.stellar.anchor.api.event.AnchorEvent;
import org.stellar.anchor.api.exception.AnchorException;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.api.exception.NotFoundException;
import org.stellar.anchor.api.exception.Sep31CustomerInfoNeededException;
import org.stellar.anchor.api.exception.Sep31MissingFieldException;
import org.stellar.anchor.api.exception.SepException;
import org.stellar.anchor.api.exception.SepNotAuthorizedException;
import org.stellar.anchor.api.exception.SepValidationException;
import org.stellar.anchor.api.exception.ServerErrorException;
import org.stellar.anchor.api.sep.SepTransactionStatus;
import org.stellar.anchor.api.sep.sep12.Sep12Status;
import org.stellar.anchor.api.sep.sep31.Sep31GetTransactionResponse;
import org.stellar.anchor.api.sep.sep31.Sep31InfoResponse;
import org.stellar.anchor.api.sep.sep31.Sep31PatchTransactionRequest;
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest;
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionResponse;
import org.stellar.anchor.api.shared.FeeDetails;
import org.stellar.anchor.api.shared.StellarId;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.WebAuthJwt;
import org.stellar.anchor.client.ClientService;
import org.stellar.anchor.config.LanguageConfig;
import org.stellar.anchor.config.Sep31Config;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.sep38.Sep38Quote;
import org.stellar.anchor.sep38.Sep38QuoteOwnership;
import org.stellar.anchor.sep38.Sep38QuoteStore;
import org.stellar.anchor.util.AssetHelper;
import org.stellar.anchor.util.ExchangeAmountsCalculator;
import org.stellar.anchor.util.Log;
import org.stellar.anchor.util.SepRequestValidator;
import org.stellar.anchor.util.StringHelper;
import org.stellar.anchor.util.TransactionFieldsLimits;
import org.stellar.anchor.util.TransactionMapper;

public class Sep31Service {
  private final LanguageConfig languageConfig;
  private final Sep31Config sep31Config;
  private final Sep31TransactionStore sep31TransactionStore;
  private final Sep38QuoteStore sep38QuoteStore;
  private final AssetService assetService;
  private final RateIntegration rateIntegration;
  private final Clock clock;
  private final Sep31InfoResponse infoResponse;
  private final EventService.Session eventSession;
  private final Counter sep31TransactionCreatedCounter = counter(SEP31_TRANSACTION_CREATED);
  private final Counter sep31TransactionPatchedCounter = counter(SEP31_TRANSACTION_PATCHED);
  final ExchangeAmountsCalculator exchangeAmountsCalculator;
  private final Sep31CustomerIdOwnerStore customerIdOwnerStore;
  private final CustomerIntegration customerIntegration;
  private final OwnerKeyResolver ownerKeyResolver;

  public Sep31Service(
      LanguageConfig languageConfig,
      Sep31Config sep31Config,
      Sep31TransactionStore sep31TransactionStore,
      Sep38QuoteStore sep38QuoteStore,
      AssetService assetService,
      RateIntegration rateIntegration,
      EventService eventService,
      Clock clock,
      ExchangeAmountsCalculator exchangeAmountsCalculator,
      Sep31CustomerIdOwnerStore customerIdOwnerStore,
      CustomerIntegration customerIntegration,
      ClientService clientService) {
    debug("sep31Config:", sep31Config);
    this.languageConfig = languageConfig;
    this.sep31Config = sep31Config;
    this.sep31TransactionStore = sep31TransactionStore;
    this.sep38QuoteStore = sep38QuoteStore;
    this.assetService = assetService;
    this.rateIntegration = rateIntegration;
    this.clock = clock;
    this.exchangeAmountsCalculator = exchangeAmountsCalculator;
    this.customerIdOwnerStore = customerIdOwnerStore;
    this.customerIntegration = customerIntegration;
    this.ownerKeyResolver = new OwnerKeyResolver(clientService);
    this.eventSession = eventService.createSession(this.getClass().getName(), TRANSACTION);
    this.infoResponse = sep31InfoResponseFromAssetInfoList(assetService.getAssets());
    Log.info("Sep31Service initialized.");
  }

  public Sep31InfoResponse getInfo() {
    return infoResponse;
  }

  @Transactional(rollbackOn = {AnchorException.class, RuntimeException.class})
  public Sep31PostTransactionResponse postTransaction(
      WebAuthJwt webAuthJwt, Sep31PostTransactionRequest request) throws AnchorException {
    try {
      return doPostTransaction(webAuthJwt, request);
    } finally {
      // The context is per request; left behind it would keep the parsed request reachable from
      // this worker thread until its next SEP-31 call.
      Context.reset();
    }
  }

  private Sep31PostTransactionResponse doPostTransaction(
      WebAuthJwt webAuthJwt, Sep31PostTransactionRequest request) throws AnchorException {
    Context.reset();
    Context.get().setRequest(request);
    Context.get().setWebAuthJwt(webAuthJwt);

    // The asset is attacker-controlled: refuse an over-long value before the lookup copies it into
    // a log line and the error message.
    if (AssetHelper.exceedsMaxLength(request.getAssetCode())
        || AssetHelper.exceedsMaxLength(request.getAssetIssuer())) {
      infoF(
          "Asset: [length {}:{}]",
          (request.getAssetCode() == null) ? 0 : request.getAssetCode().length(),
          (request.getAssetIssuer() == null) ? 0 : request.getAssetIssuer().length());
      throw new BadRequestException("asset is not supported.");
    }

    StellarAssetInfo assetInfo =
        (StellarAssetInfo) assetService.getAsset(request.getAssetCode(), request.getAssetIssuer());
    if (assetInfo == null) {
      // the asset is not supported.
      infoF("Asset: [{}:{}]", request.getAssetCode(), request.getAssetIssuer());
      throw new BadRequestException(
          String.format(
              "asset %s:%s is not supported.", request.getAssetCode(), request.getAssetIssuer()));
    }
    Context.get().setAsset(assetInfo);

    // Pre-validation
    SepRequestValidator.validateAmount(request.getAmount());
    SepRequestValidator.validateAmountLimit(
        "sell_",
        request.getAmount(),
        assetInfo.getSep31().getReceive().getMinAmount(),
        assetInfo.getSep31().getReceive().getMaxAmount());
    SepRequestValidator.validateFundingMethod(
        assetInfo.getId(),
        request.getFundingMethod(),
        assetInfo.getSep31().getReceive().getMethods());
    validateLanguage(languageConfig, request.getLang());
    // Validates the refund_memo/refund_memo_type pair: both must be specified together, or both
    // omitted. The presence check is done explicitly (with the correct field names) rather than
    // relying on makeMemo's own message, which assumes a "memo_type" field that doesn't exist on
    // this endpoint. makeMemo is still used to validate the type/value combination once both are
    // known to be present.
    if (isEmpty(request.getRefundMemo()) != isEmpty(request.getRefundMemoType())) {
      throw new SepValidationException(
          "refund_memo and refund_memo_type must both be specified or both be omitted");
    }
    // makeMemo doesn't consistently report malformed values as SepValidationException (some
    // failures surface as a plain SepException or IllegalArgumentException, both of which the
    // global exception handler maps to 500 instead of the 400 required for bad request input) —
    // preserve an existing validation exception as-is, and wrap anything else as one.
    try {
      makeMemo(request.getRefundMemo(), request.getRefundMemoType());
    } catch (SepValidationException e) {
      throw e;
    } catch (SepException | IllegalArgumentException e) {
      throw new SepValidationException(
          String.format("Invalid refund_memo/refund_memo_type: %s", e.getMessage()), e);
    }

    /*
     * TODO:
     *  - conclude if we can drop the usage of `fields`.
     * TODO: if we can't stop using fields, we should:
     *  - check if `fields` are needed. If not, ignore this part of the code
     *  - make sure fields are not getting stored in the database
     *  - make sure fields are being forwarded in the TransactionEvent
     */
    if (request.getFields() == null) {
      infoF(
          "POST /transaction with id ({}) cannot have empty `fields`",
          webAuthJwt.getTransactionId());
      throw new BadRequestException("'fields' field cannot be empty");
    }
    Context.get().setTransactionFields(request.getFields().getTransaction());
    validateFieldKeysAreAdvertised();
    TransactionFieldsLimits.check("fields.transaction", request.getFields().getTransaction());
    validateRequiredFields();

    // Validation that execute HTTP requests
    preValidateQuote();

    // Query the fee
    updateFee();

    // Get the creator's stellarId
    StellarId creatorStellarId =
        StellarId.builder()
            .account(
                Objects.requireNonNullElse(webAuthJwt.getMuxedAccount(), webAuthJwt.getAccount()))
            .memo(webAuthJwt.getAccountMemo())
            .build();

    OwnerKeyResolver.Owner owner = ownerKeyResolver.resolve(webAuthJwt);
    String ownerMemo = webAuthJwt.getOwnerMemo();

    Sep31Info.Sep12Info sep12Config = assetInfo.getSep31().getSep12();
    verifyCustomerOwnershipAndKyc(
        request.getSenderId(),
        "sep31-sender",
        owner,
        ownerMemo,
        webAuthJwt,
        sep12Config != null && sep12Config.getSender() != null);
    verifyCustomerOwnershipAndKyc(
        request.getReceiverId(),
        "sep31-receiver",
        owner,
        ownerMemo,
        webAuthJwt,
        sep12Config != null && sep12Config.getReceiver() != null);

    Sep38Quote quote = Context.get().getQuote();
    FeeDetails feeDetails = quote != null ? quote.getFee() : Context.get().getFee();

    Instant now = Instant.now();
    Sep31Transaction txn =
        new Sep31TransactionBuilder(sep31TransactionStore)
            .id(generateSepTransactionId())
            .status(SepTransactionStatus.PENDING_RECEIVER.getStatus())
            .fundingMethod(request.getFundingMethod())
            .statusEta(null)
            .feeDetails(feeDetails)
            .startedAt(now)
            .updatedAt(now) // this will be overwritten by the sep31TransactionStore#save method.
            .completedAt(null)
            .stellarTransactionId(null)
            .externalTransactionId(null)
            .requiredInfoMessage(null)
            .quoteId(request.getQuoteId())
            .clientDomain(webAuthJwt.getClientDomain())
            .clientName(getClientName())
            .requiredInfoUpdates(null)
            .fields(request.getFields().getTransaction())
            .refunded(null)
            .refunds(null)
            .senderId(Context.get().getRequest().getSenderId())
            .receiverId(Context.get().getRequest().getReceiverId())
            .creator(creatorStellarId)
            // updateAmounts will update these ⬇️
            .amountExpected(request.getAmount())
            .amountIn(request.getAmount())
            .amountInAsset(assetInfo.getId())
            .amountOut(null)
            .amountOutAsset(null)
            .requestClientIpAddress(request.getRequestClientIpAddress())
            .refundMemo(request.getRefundMemo())
            .refundMemoType(request.getRefundMemoType())
            .build();

    Context.get().setTransaction(txn);
    updateAmounts();

    Context.get().setTransaction(sep31TransactionStore.save(txn));
    txn = Context.get().getTransaction();

    Sep38Quote consumedQuote = Context.get().getQuote();
    if (consumedQuote != null) {
      exchangeAmountsCalculator.bindQuoteToTransaction(consumedQuote.getId(), txn.getId());
    }

    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("31")
            .type(TRANSACTION_CREATED)
            .transaction(TransactionMapper.toGetTransactionResponse(txn))
            .build());

    Sep31PostTransactionResponse response =
        Sep31PostTransactionResponse.builder().id(txn.getId()).build();
    // increment counter
    sep31TransactionCreatedCounter.increment();
    return response;
  }

  /**
   * Verifies that a `sender_id`/`receiver_id` provided in a `POST /transactions` request belongs to
   * the authenticated client, and (only if this asset's config requires SEP-12 KYC for this role)
   * that the SEP-12 customer it references has usable KYC on file.
   *
   * <p>A no-op if {@code customerId} is null and {@code kycRequired} is false. Per SEP-31,
   * `sender_id`/`receiver_id` is "Required if the Receiving Anchor requires SEP-12 KYC on the
   * [Sending/Receiving] Client", so a null `customerId` while {@code kycRequired} is true is
   * rejected with {@link Sep31CustomerInfoNeededException} instead, the same signal used to guide
   * the sending anchor to go register a SEP-12 customer for this role in the first place.
   *
   * <p>This is a fail-fast check only: it rejects upfront a transaction the receiving anchor
   * already knows can't proceed, before creating it. It doesn't replace the anchor's own
   * asynchronous re-verification of a transaction already in flight (e.g. via {@code
   * PENDING_CUSTOMER_INFO_UPDATE} and the Platform API), which still handles KYC that becomes
   * incomplete or stale after the transaction is created.
   *
   * <p>Ownership of `customerId` is established by {@link Sep31CustomerIdOwnerStore#verifyOrClaim}:
   * an id with no owner yet is claimed by whoever references it first, tied to the authenticated
   * caller's own identity. There's no general way to independently verify a
   * `sender_id`/`receiver_id` against SEP-12 before that first reference, since SEP-12 registration
   * doesn't require declaring a `sep31-sender`/ `sep31-receiver` `type` -- many real clients
   * register a customer under an account/memo that differs from whatever authenticates the later
   * `POST /transactions` call (e.g. a sending anchor registering both a sender and a receiver
   * customer under the same Stellar account, differentiated only by memo). See ANCHOR-1248's "Known
   * limitations" for the same accepted trade-off applied to this ownership model generally.
   *
   * <p>Once ownership is established, if {@code kycRequired}, this fetches the customer's SEP-12
   * status by id: a `customerId` that doesn't correspond to a real customer (a fabricated id) is
   * treated the same as one that still needs KYC info -- {@link Sep31CustomerInfoNeededException}
   * either way -- so a transaction is never silently created for an id this anchor can't actually
   * verify KYC for (see `docs/audits/ANCHOR-1279-sep-coverage-audit.md`'s "`sender_id`/
   * `receiver_id` are never validated against real SEP-12 customer records" finding).
   *
   * @param customerId the `sender_id` or `receiver_id` from the request, or null if not provided
   * @param customerType the SEP-12 `type` to request -- {@code sep31-sender} or {@code
   *     sep31-receiver}, also advertised in `GET /info`'s `sep12.sender`/`sep12.receiver` (see
   *     {@link org.stellar.anchor.api.sep.sep31.Sep31InfoResponse.AssetResponse#getSep12()}), and
   *     echoed back in {@link Sep31CustomerInfoNeededException#getType()} so the sending anchor
   *     knows which SEP-12 `type` to use when it re-fetches the customer
   * @param owner the authenticated caller's ownership-store key and client type, resolved once (see
   *     the {@code owner} computed in {@link #postTransaction})
   * @param ownerMemo the authenticated caller's ownership-store memo
   * @param webAuthJwt the authenticated caller's token, used both for the unclaimed-id reverse
   *     lookup and for legacy-key reconciliation
   * @param kycRequired whether this asset's config actually advertises a SEP-12 type for this role
   *     (`assetInfo.getSep31().getSep12()`'s `sender`/`receiver` is non-null) -- per SEP-31, an
   *     absent `sep12.sender`/`sep12.receiver` in `GET /info` means KYC isn't required for that
   *     role, so ownership is still verified but the KYC-status check is skipped
   * @throws SepNotAuthorizedException if the customer belongs to a different authenticated client,
   *     or (when {@code kycRequired}) has a {@code REJECTED} SEP-12 KYC status
   * @throws Sep31CustomerInfoNeededException if {@code kycRequired} and {@code customerId} is null,
   *     doesn't correspond to a real SEP-12 customer, or has a {@code NEEDS_INFO} KYC status
   */
  void verifyCustomerOwnershipAndKyc(
      String customerId,
      String customerType,
      OwnerKeyResolver.Owner owner,
      String ownerMemo,
      WebAuthJwt webAuthJwt,
      boolean kycRequired)
      throws AnchorException {
    if (customerId == null) {
      if (kycRequired) {
        throw new Sep31CustomerInfoNeededException(customerType);
      }
      return;
    }

    if (!customerIdOwnerStore.isClaimed(customerId)) {
      GetCustomerResponse owned;
      try {
        owned =
            customerIntegration.getCustomer(
                GetCustomerRequest.builder()
                    .account(webAuthJwt.getAccount())
                    .memo(webAuthJwt.getOwnerMemo())
                    .memoType(webAuthJwt.getOwnerMemo() != null ? "id" : null)
                    .type(customerType)
                    .build());
      } catch (Exception e) {
        Log.warnEx(e);
        owned = null;
      }
      if (owned == null || !customerId.equals(owned.getId())) {
        throw new SepNotAuthorizedException(
            "sender_id/receiver_id does not belong to the authenticated client");
      }
    }

    // A sending client may manage the customers of several of its memos, except a custodial client:
    // its owner key is the client name for every end user, so the memo alone keeps them apart.
    boolean ignoreMemo = !owner.custodial();
    if (!customerIdOwnerStore.verifyOrClaim(customerId, owner.key(), ownerMemo, ignoreMemo)
        && !CustomerOwnershipReconciliation.tryReconcile(
            customerIdOwnerStore,
            ownerKeyResolver,
            customerIntegration,
            customerId,
            webAuthJwt,
            customerType)) {
      throw new SepNotAuthorizedException(
          "sender_id/receiver_id does not belong to the authenticated client");
    }

    if (!kycRequired) {
      return;
    }

    GetCustomerResponse customer;
    try {
      customer =
          customerIntegration.getCustomer(
              GetCustomerRequest.builder().id(customerId).type(customerType).build());
    } catch (NotFoundException e) {
      throw new Sep31CustomerInfoNeededException(customerType);
    }
    enforceKycStatus(customer, customerId, customerType);
  }

  /**
   * Rejects the transaction if {@code customer}'s SEP-12 KYC status isn't usable: {@code
   * NEEDS_INFO} is retryable (the sending anchor can supply more SEP-12 fields and try again), but
   * {@code REJECTED} means the customer's KYC failed and will never succeed, so it must fail fast
   * with a non-retryable error rather than being treated like {@code ACCEPTED}. {@code PROCESSING}
   * (and any other status) is let through -- this method only guards against the two definitively
   * bad outcomes.
   */
  private static void enforceKycStatus(
      GetCustomerResponse customer, String customerId, String customerType) throws AnchorException {
    if (Sep12Status.NEEDS_INFO.getName().equals(customer.getStatus())) {
      infoF("Customer ({}) needs more info before this transaction can proceed", customerId);
      throw new Sep31CustomerInfoNeededException(customerType);
    }
    if (Sep12Status.REJECTED.getName().equals(customer.getStatus())) {
      infoF("Customer ({}) has a rejected SEP-12 KYC status", customerId);
      throw new SepNotAuthorizedException(
          "sender_id/receiver_id belongs to a customer whose SEP-12 KYC was rejected");
    }
  }

  /**
   * Will update the amountIn, amountOut and amountFee, as well as the assets, taking into account
   * if quotes or if the {callbackApi}/fee endpoint was used.
   *
   * @throws AnchorException is something went wrong.
   */
  void updateAmounts() throws AnchorException {
    Sep31PostTransactionRequest request = Context.get().getRequest();
    if (request.getQuoteId() != null) {
      updateTxAmountsBasedOnQuote();
      return;
    }
    updateTxAmountsWhenNoQuoteWasUsed();
  }

  /**
   * updateTxAmountsBasedOnQuote will update the amountIn, amountOut and fee based on the quote.
   *
   * @throws ServerErrorException if the quote object is missing
   */
  void updateTxAmountsBasedOnQuote() throws ServerErrorException {
    Sep38Quote quote = Context.get().getQuote();
    if (quote == null) {
      infoF("Quote for transaction ({}) not found", Context.get().getTransaction().getId());
      throw new ServerErrorException("Quote not found.");
    }

    Sep31Transaction txn = Context.get().getTransaction();
    debugF("Updating transaction ({}) with quote ({})", txn.getId(), quote.getId());
    txn.setAmountInAsset(quote.getSellAsset());
    txn.setAmountIn(quote.getSellAmount());
    txn.setAmountExpected(quote.getSellAmount());
    txn.setAmountOutAsset(quote.getBuyAsset());
    txn.setAmountOut(quote.getBuyAmount());
    txn.setFeeDetails(quote.getFee());
  }

  /**
   * updateTxAmountsWhenNoQuoteWasUsed will update the transaction amountIn and amountOut based on
   * the request amount and the fee.
   *
   * <p>{@code request.getAmount()} is always denominated in the sell asset ({@code asset_code}),
   * regardless of {@code paymentType} -- see {@link #updateFee()}. {@code paymentType} only
   * controls whether the fee is added into amount_in (STRICT_RECEIVE) or subtracted out of
   * amount_out (STRICT_SEND), and that combination is only performed when the fee is itself
   * denominated in the sell asset -- {@link RestRateIntegration} also permits a fee denominated in
   * the buy asset, which cannot be combined with the sell-side amount without mixing units. When
   * destination_asset requests a real conversion, amount_out is left unset here: the /rate used is
   * only INDICATIVE, and per SEP-31 amount_out for a destination_asset conversion is only known
   * once the Receiving Anchor actually receives the incoming payment and can apply a firm rate.
   *
   * @throws ServerErrorException if the /rate response's fee is denominated in an asset that is
   *     neither the sell asset nor the buy asset -- an invalid upstream response, not bad input
   *     from the SEP-31 caller.
   */
  void updateTxAmountsWhenNoQuoteWasUsed() throws ServerErrorException {
    Sep31PostTransactionRequest request = Context.get().getRequest();
    Sep31Transaction txn = Context.get().getTransaction();
    FeeDetails feeResponse = Context.get().getFee();
    AssetInfo reqAsset = Context.get().getAsset();
    int scale = reqAsset.getSignificantDecimals();
    BigDecimal reqAmount = decimal(request.getAmount(), scale);

    String amountInAsset = reqAsset.getId();
    String amountOutAsset =
        (request.getDestinationAsset() == null) ? amountInAsset : request.getDestinationAsset();
    boolean isSameAsset = amountInAsset.equals(amountOutAsset);
    boolean strictSend = sep31Config.getPaymentType() == STRICT_SEND;
    boolean feeInSellAsset = amountInAsset.equals(feeResponse.getAsset());
    boolean feeInBuyAsset = amountOutAsset.equals(feeResponse.getAsset());
    if (!feeInSellAsset && !feeInBuyAsset) {
      infoF(
          "Fee asset ({}) from /rate response matches neither the sell asset ({}) nor the buy "
              + "asset ({})",
          feeResponse.getAsset(),
          amountInAsset,
          amountOutAsset);
      throw new ServerErrorException(
          String.format(
              "Fee asset [%s] must match either the sell asset [%s] or the buy asset [%s]",
              feeResponse.getAsset(), amountInAsset, amountOutAsset));
    }

    BigDecimal amountIn;
    if (strictSend || !feeInSellAsset) {
      amountIn = reqAmount;
    } else {
      // STRICT_RECEIVE, fee denominated in the sell asset: amount_in = amount + fee.
      amountIn = reqAmount.add(decimal(feeResponse.getTotal(), scale));
    }
    debugF(
        "Updating transaction ({}) with fee ({}) - reqAsset ({})",
        txn.getId(),
        feeResponse,
        reqAsset);

    txn.setAmountIn(formatAmount(amountIn, scale));
    txn.setAmountExpected(formatAmount(amountIn, scale));
    txn.setAmountInAsset(amountInAsset);
    txn.setAmountOutAsset(amountOutAsset);
    if (isSameAsset) {
      BigDecimal amountOut =
          strictSend ? amountIn.subtract(decimal(feeResponse.getTotal(), scale)) : reqAmount;
      txn.setAmountOut(formatAmount(amountOut, scale));
    }

    // Persist the callback's fee exactly as received -- feeResponse.getTotal() is validated
    // against the sum of feeResponse.getDetails() at the fee asset's own precision by
    // RestRateIntegration, independent of reqAsset's scale (a fee may be denominated in the buy
    // asset). Reformatting it here would risk desyncing the stored total from the breakdown.
    txn.setFeeDetails(feeResponse);
  }

  public Sep31GetTransactionResponse getTransaction(WebAuthJwt token, String id)
      throws AnchorException {
    return findAndValidateTransaction(token, id).toSep31GetTransactionResponse();
  }

  @Transactional(rollbackOn = {AnchorException.class, RuntimeException.class})
  public Sep31GetTransactionResponse patchTransaction(
      WebAuthJwt token, Sep31PatchTransactionRequest request) throws AnchorException {
    try {
      return doPatchTransaction(token, request);
    } finally {
      Context.reset();
    }
  }

  private Sep31GetTransactionResponse doPatchTransaction(
      WebAuthJwt token, Sep31PatchTransactionRequest request) throws AnchorException {
    if (token == null) {
      info("missing SEP-10 token");
      throw new SepNotAuthorizedException("missing token");
    }

    if (request == null) {
      infoF("request cannot be null");
      throw new BadRequestException("request cannot be null");
    }

    if (Objects.toString(request.getId(), "").isEmpty()) {
      infoF("id cannot be null or empty");
      throw new BadRequestException("id cannot be null nor empty");
    }

    Context.reset();

    Sep31Transaction txn = findAndValidateTransaction(token, request.getId());
    Context.get().setTransaction(txn);

    // validate if the transaction is in the pending_transaction_info_update status
    if (!Objects.equals(
        txn.getStatus(), SepTransactionStatus.PENDING_TRANSACTION_INFO_UPDATE.toString())) {
      infoF("Transaction ({}) does not need update", txn.getId());
      throw new BadRequestException(
          String.format("transaction (id=%s) does not need update", txn.getId()));
    }

    validatePatchTransactionFields(txn, request);

    request
        .getFields()
        .getTransaction()
        .forEach((fieldName, fieldValue) -> txn.getFields().put(fieldName, fieldValue));

    // txn.getAmountInAsset() stores the full asset id (e.g. "stellar:USDC:G...", as set by
    // postTransaction), not a bare code, so it must be looked up via getAssetById.
    AssetInfo assetInfo = assetService.getAssetById(txn.getAmountInAsset());
    Context.get().setAsset(assetInfo);
    Context.get().setTransactionFields(txn.getFields());
    validateRequiredFields();

    // Per SEP-31 "PATCH Transaction": a 200 response is only defined for the case where "the
    // information was successfully updated AND all fields required for the transaction are
    // patched" -- validatePatchTransactionFields already rejects a request missing any expected
    // field (400), so reaching this point means every required field was just supplied. The
    // transaction returns to pending_receiver.
    txn.setStatus(SepTransactionStatus.PENDING_RECEIVER.toString());
    txn.setRequiredInfoUpdates(null);
    txn.setUpdatedAt(clock.instant());

    Sep31Transaction savedTxn = sep31TransactionStore.save(txn);
    // Without this, the corrected data is only stored locally -- the receiving anchor's business
    // server (the callback/event consumer) is never told processing can resume.
    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep("31")
            .type(TRANSACTION_STATUS_CHANGED)
            .transaction(TransactionMapper.toGetTransactionResponse(savedTxn))
            .build());
    Sep31GetTransactionResponse response = savedTxn.toSep31GetTransactionResponse();
    // increment counter
    sep31TransactionPatchedCounter.increment();
    return response;
  }

  private Sep31Transaction findAndValidateTransaction(WebAuthJwt token, String id)
      throws AnchorException {
    if (token == null) {
      info("missing SEP-10 token");
      throw new SepNotAuthorizedException("missing token");
    }

    if (Objects.toString(id, "").isEmpty()) {
      info("Empty 'id'");
      throw new BadRequestException("'id' is empty");
    }

    Sep31Transaction txn = sep31TransactionStore.findByTransactionId(id);
    if (txn == null) {
      infoF("Transaction ({}) not found", id);
      throw new NotFoundException("transaction not found");
    }

    StellarId creator = txn.getCreator();
    String tokenAccount = Objects.requireNonNullElse(token.getMuxedAccount(), token.getAccount());
    if (creator == null
        || !Objects.equals(creator.getAccount(), tokenAccount)
        || !Objects.equals(creator.getMemo(), token.getAccountMemo())) {
      infoF("Transaction ({}) does not belong to account {}", id, token.getAccount());
      throw new NotFoundException("transaction not found");
    }

    return txn;
  }

  /**
   * validatePatchTransactionFields will validate if the fields provided in the PATCH request are
   * expected by the transaction.
   *
   * @param txn is the Sep31Transaction already stored in the database.
   * @param request is the Sep31PatchTransactionRequest request
   * @throws BadRequestException if the stored request is not expecting any info update.
   * @throws BadRequestException if one of the provided fields is not being expected by the stored
   *     transaction.
   */
  void validatePatchTransactionFields(Sep31Transaction txn, Sep31PatchTransactionRequest request)
      throws BadRequestException {
    if (txn.getRequiredInfoUpdates() == null
        || txn.getRequiredInfoUpdates().getTransaction() == null) {
      infoF("Transaction ({}) is not expecting any updates", txn.getId());
      throw new BadRequestException(
          String.format("Transaction (%s) is not expecting any updates", txn.getId()));
    }

    if (request.getFields() == null
        || request.getFields().getTransaction() == null
        || request.getFields().getTransaction().isEmpty()) {
      infoF("Transaction ({}) patch request is missing fields", txn.getId());
      throw new BadRequestException("fields.transaction must be specified");
    }

    Map<String, AssetInfo.Field> expectedFields = txn.getRequiredInfoUpdates().getTransaction();
    Map<String, String> requestFields = request.getFields().getTransaction();

    for (Map.Entry<String, String> entry : requestFields.entrySet()) {
      String fieldName = entry.getKey();
      // validate if the field from the request is not expected in the transaction.
      if (!expectedFields.containsKey(fieldName)) {
        infoF("{} is not a expected field", fieldName);
        throw new BadRequestException(String.format("[%s] is not a expected field", fieldName));
      }
      // A JSON null value deserializes to a null map entry -- without this check it would still
      // count as "supplied" below and could move the transaction to pending_receiver despite no
      // corrected value actually being given.
      if (entry.getValue() == null) {
        infoF("{} was patched with a null value", fieldName);
        throw new BadRequestException(String.format("[%s] must not be null", fieldName));
      }
    }
    TransactionFieldsLimits.check("fields.transaction", requestFields);

    // SEP-31 only defines a 200 response for "all fields required for the transaction are
    // patched" -- a request missing any currently-required field is rejected outright rather than
    // accepted as a partial update, since the spec describes no such cumulative-PATCH behavior.
    for (String fieldName : expectedFields.keySet()) {
      if (!requestFields.containsKey(fieldName)) {
        infoF("{} is required but was not provided", fieldName);
        throw new BadRequestException(String.format("[%s] is required", fieldName));
      }
    }
  }

  /**
   * preValidateQuote will validate if the requested asset supports/requires quotes.
   *
   * <p>If quotes are supported and a `quote_id` was provided, this method will: - fetch the quote
   * using the callbackAPI. - validate if the quote is valid. - validate if the transaction fields
   * are compliant with the quote fields. - update the Context with the quote data.
   *
   * @throws BadRequestException if quotes are required but none was used in the request.
   * @throws BadRequestException if a quote with the provided id could not be found.
   * @throws BadRequestException if the transaction `amount` is different from the quote
   *     `sell_amount`.
   * @throws BadRequestException if the transaction `asset` is different from the quote
   *     `sell_asset`.
   */
  void preValidateQuote() throws BadRequestException {
    Sep31PostTransactionRequest request = Context.get().getRequest();
    AssetInfo assetInfo = Context.get().getAsset();
    boolean isQuotesRequired = assetInfo.getSep31().isQuotesRequired();
    boolean isQuotesSupported = assetInfo.getSep31().isQuotesSupported();

    // Check if a quote is provided.
    if (isQuotesRequired && request.getQuoteId() == null) {
      throw new BadRequestException("quotes_required is set to true; quote id cannot be empty");
    }

    if (!isQuotesSupported || request.getQuoteId() == null) {
      return;
    }

    Sep38Quote quote = sep38QuoteStore.findByQuoteId(request.getQuoteId());
    if (quote == null || !Sep38QuoteOwnership.isCreatedBy(quote, Context.get().getWebAuthJwt())) {
      infoF("Quote ({}) was not found", request.getQuoteId());
      throw new BadRequestException(
          String.format("quote(id=%s) was not found.", request.getQuoteId()));
    }

    if (quote.getTransactionId() != null) {
      infoF(
          "Quote ({}) has already been used in transaction ({})",
          request.getQuoteId(),
          quote.getTransactionId());
      throw new BadRequestException(
          String.format("quote(id=%s) has already been used", request.getQuoteId()));
    }

    if (quote.getExpiresAt() != null && !quote.getExpiresAt().isAfter(clock.instant())) {
      throw new BadRequestException(
          String.format(
              "quote(id=%s) has expired at %s", request.getQuoteId(), quote.getExpiresAt()));
    }

    // Check quote amounts: `post_transaction.amount == quote.sell_amount`
    if (!amountEquals(request.getAmount(), quote.getSellAmount())) {
      infoF(
          "Quote ({}) - sellAmount ({}) is different from the SEP-31 transaction amount ({})",
          request.getQuoteId(),
          quote.getSellAmount(),
          request.getAmount());
      throw new BadRequestException(
          String.format(
              "Quote sell amount [%s] is different from the SEP-31 transaction amount [%s]",
              quote.getSellAmount(), request.getAmount()));
    }

    // Check quote asset: `post_transaction.asset == quote.sell_asset`
    String assetName = Context.get().getAsset().getId();
    if (!assetName.equals(quote.getSellAsset())) {
      infoF(
          "Quote ({}) - sellAsset ({}) is different from the SEP-31 transaction asset ({})",
          request.getQuoteId(),
          quote.getSellAsset(),
          assetName);
      throw new BadRequestException(
          String.format(
              "Quote sell asset [%s] is different from the SEP-31 transaction asset [%s]",
              quote.getSellAsset(), assetName));
    }

    // Check quote delivery method: `post_transaction.funding_method == quote.buy_delivery_method`.
    // A quote that carries no buy delivery method is not bound to one.
    String quoteMethod = quote.getBuyDeliveryMethod();
    if (!StringHelper.isEmpty(quoteMethod) && !quoteMethod.equals(request.getFundingMethod())) {
      infoF(
          "Quote ({}) - buyDeliveryMethod ({}) is different from the SEP-31 funding method ({})",
          request.getQuoteId(),
          quoteMethod,
          request.getFundingMethod());
      throw new BadRequestException(
          String.format(
              "funding_method(%s) does not match quote buy delivery method(%s)",
              request.getFundingMethod(), quoteMethod));
    }

    Context.get().setQuote(quote);
  }

  /**
   * updateFee will update the transaction fee. If a quote was used, it will get the quote info and
   * use the quote fees for it, otherwise it will call `GET {callbackAPI}/fee` to get the fee
   * information
   *
   * @throws SepValidationException if the quote is missing the `fee` field.
   * @throws AnchorException if something else goes wrong.
   */
  void updateFee() throws SepValidationException, AnchorException {
    Sep38Quote quote = Context.get().getQuote();
    if (quote != null) {
      if (quote.getFee() == null) {
        infoF("Quote: ({}) is missing the 'fee' field", quote.getId());
        throw new SepValidationException("Quote is missing the 'fee' field");
      }
      Context.get().setFee(quote.getFee());
      return;
    }

    Sep31PostTransactionRequest request = Context.get().getRequest();
    String assetName = Context.get().getAsset().getId();
    String destAsset =
        (request.getDestinationAsset() == null) ? assetName : request.getDestinationAsset();
    info("Requesting fee for request:", Sep31RequestLogView.from(request));
    // request.getAmount() is always denominated in asset_code (the sell asset) per SEP-31,
    // regardless of paymentType -- so sell_amount is always what's fixed here. paymentType only
    // affects how the fee combines with it afterward, in updateTxAmountsWhenNoQuoteWasUsed.
    var rate =
        rateIntegration
            .getRate(
                GetRateRequest.builder()
                    .type(GetRateRequest.Type.INDICATIVE)
                    .sellAsset(assetName)
                    .sellAmount(request.getAmount())
                    .buyAsset(destAsset)
                    .clientId(getClientName())
                    .build())
            .getRate();
    FeeDetails fee = rate.getFee();
    if (fee == null) {
      throw new SepValidationException("Fee is not present in /rate response");
    }
    info("Fee for request:", Map.of("request", Sep31RequestLogView.from(request), "fee", fee));
    Context.get().setFee(fee);
  }

  String getClientName() {
    return Context.get().getWebAuthJwt().getClientName();
  }

  /**
   * validateRequiredFields validates that the `POST /transactions` or `PATCH /transactions/{id}`
   * request body's `fields.transaction` map is present, that the requested asset is configured for
   * SEP-31 receive, and that every configured field with {@code optional: false} is actually
   * present (and non-blank) in the request.
   *
   * <p>The SEP-31 spec deprecates the whole `/info` `fields` key and the request's
   * `fields.transaction` map (see {@link
   * org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest#fields}, marked
   * {@code @Deprecated}) in favor of SEP-12 customer fields: "Pass SEP-9 fields via SEP-12 PUT
   * /customer instead." KYC completeness for `sender_id`/`receiver_id` is instead enforced by
   * {@link #verifyCustomerOwnershipAndKyc}, which throws {@link Sep31CustomerInfoNeededException}
   * -- the spec-compliant replacement for this mechanism. But as long as an asset's config still
   * sets {@code optional: false} on a field, `/info` advertises it as required (see {@link
   * #fieldsResponseFromConfig}) -- leaving it unenforced here would let a client see a field
   * promised as required and still have its omission silently accepted, contrary to the
   * `transaction_info_needed` contract the config implies.
   *
   * @throws BadRequestException if the asset is invalid or the `fields` map is missing from the
   *     request
   * @throws Sep31MissingFieldException if a field configured with {@code optional: false} is
   *     missing/blank from the request
   */
  void validateRequiredFields() throws BadRequestException, Sep31MissingFieldException {
    AssetInfo assetInfo = Context.get().getAsset();
    if (assetInfo == null) {
      info(
          "Missing asset information for request:",
          Sep31RequestLogView.from(Context.get().getRequest()));
      throw new BadRequestException("Missing asset information.");
    }

    AssetResponse fieldSpecs = this.infoResponse.getReceive().get(assetInfo.getCode());
    if (fieldSpecs == null) {
      info(
          "Asset has no fields definition for request:",
          Sep31RequestLogView.from(Context.get().getRequest()));
      throw new BadRequestException(
          String.format("Asset [%s] has no fields definition", assetInfo.getCode()));
    }

    Map<String, String> requestFields = Context.get().getTransactionFields();
    if (requestFields == null) {
      info(
          "'fields' field must have one 'transaction' field for request:",
          Sep31RequestLogView.from(Context.get().getRequest()));
      throw new BadRequestException("'fields' field must have one 'transaction' field");
    }

    if (fieldSpecs.getFields() != null && fieldSpecs.getFields().getTransaction() != null) {
      Map<String, AssetInfo.Field> missingFields = new LinkedHashMap<>();
      for (Map.Entry<String, Sep31InfoResponse.FieldResponse> entry :
          fieldSpecs.getFields().getTransaction().entrySet()) {
        String fieldName = entry.getKey();
        Sep31InfoResponse.FieldResponse fieldResponse = entry.getValue();
        if (fieldResponse != null
            && !fieldResponse.isOptional()
            && StringUtils.isBlank(requestFields.get(fieldName))) {
          missingFields.put(
              fieldName,
              AssetInfo.Field.builder()
                  .description(fieldResponse.getDescription())
                  .choices(fieldResponse.getChoices())
                  .optional(false)
                  .build());
        }
      }
      if (!missingFields.isEmpty()) {
        // Context.get().getRequest() may be null here (e.g. the PATCH flow never sets it): the view
        // of a null request is empty.
        Map<String, Object> logDetail = new LinkedHashMap<>();
        logDetail.put("missingFields", missingFields.keySet());
        logDetail.put("request", Sep31RequestLogView.from(Context.get().getRequest()));
        info("Missing required transaction fields for request:", logDetail);
        Sep31Info.Fields fields = new Sep31Info.Fields();
        fields.setTransaction(missingFields);
        throw new Sep31MissingFieldException(fields);
      }
    }
  }

  /** Longest part of an unknown `fields.transaction` key that is echoed back or logged. */
  private static final int MAX_ECHOED_FIELD_KEY_LENGTH = 64;

  /**
   * Accepts in `fields.transaction` only the names the asset advertises in `/info`. The map is
   * stored in a JSON column and parsed on every load, so a sender must not choose its keys: the
   * advertised set bounds both how many keys a transaction carries and how long each is. Runs on
   * POST only; PATCH is already limited to {@code required_info_updates} and also calls {@link
   * #validateRequiredFields} on a merged map that may hold rows stored before this check existed.
   *
   * @throws BadRequestException on the first key (in request order) the asset does not advertise;
   *     the message carries at most {@value #MAX_ECHOED_FIELD_KEY_LENGTH} characters of it
   */
  void validateFieldKeysAreAdvertised() throws BadRequestException {
    AssetInfo assetInfo = Context.get().getAsset();
    Map<String, String> requestFields = Context.get().getTransactionFields();
    if (assetInfo == null || requestFields == null || requestFields.isEmpty()) {
      return;
    }

    AssetResponse fieldSpecs = this.infoResponse.getReceive().get(assetInfo.getCode());
    Set<String> advertised =
        fieldSpecs == null
                || fieldSpecs.getFields() == null
                || fieldSpecs.getFields().getTransaction() == null
            ? Set.of()
            : fieldSpecs.getFields().getTransaction().keySet();

    for (String key : requestFields.keySet()) {
      if (!advertised.contains(key)) {
        String echoed =
            key.length() > MAX_ECHOED_FIELD_KEY_LENGTH
                ? key.substring(0, MAX_ECHOED_FIELD_KEY_LENGTH) + "..."
                : key;
        infoF(
            "POST /transaction ({}) has an unadvertised fields.transaction key of {} characters: [{}]",
            Context.get().getWebAuthJwt() == null
                ? null
                : Context.get().getWebAuthJwt().getTransactionId(),
            key.length(),
            echoed);
        throw new BadRequestException(String.format("[%s] is not an expected field", echoed));
      }
    }
  }

  @SneakyThrows
  private static Sep31InfoResponse sep31InfoResponseFromAssetInfoList(List<AssetInfo> assetInfos) {
    Sep31InfoResponse response = new Sep31InfoResponse();
    response.setReceive(new HashMap<>());
    for (AssetInfo assetInfo : assetInfos) {
      if (assetInfo.getSep31() != null && assetInfo.getSep31().getEnabled()) {
        boolean isQuotesSupported = assetInfo.getSep31().isQuotesSupported();
        boolean isQuotesRequired = assetInfo.getSep31().isQuotesRequired();
        List<String> methods = assetInfo.getSep31().getReceive().getMethods();
        AssetResponse assetResponse = new AssetResponse();
        assetResponse.setQuotesSupported(isQuotesSupported);
        assetResponse.setQuotesRequired(isQuotesRequired);
        assetResponse.setMinAmount(assetInfo.getSep31().getReceive().getMinAmount());
        assetResponse.setMaxAmount(assetInfo.getSep31().getReceive().getMaxAmount());
        assetResponse.setFundingMethods(methods);
        assetResponse.setSep12(sep12ResponseFromConfig(assetInfo.getSep31().getSep12()));
        assetResponse.setFields(fieldsResponseFromConfig(assetInfo.getSep31().getFields()));
        response.getReceive().put(assetInfo.getCode(), assetResponse);
      }
    }
    return response;
  }

  /**
   * Advertises the (fixed) SEP-12 customer types this asset uses for `sender_id`/`receiver_id`, per
   * {@link #verifyCustomerOwnershipAndKyc}'s javadoc -- null (omitted from `GET /info`) if the
   * asset's config doesn't set a `sep12` block for that role.
   */
  private static Sep31InfoResponse.Sep12Response sep12ResponseFromConfig(
      Sep31Info.Sep12Info sep12Config) {
    if (sep12Config == null) {
      return null;
    }
    if (sep12Config.getSender() == null && sep12Config.getReceiver() == null) {
      return null;
    }
    Sep31InfoResponse.Sep12Response sep12Response = new Sep31InfoResponse.Sep12Response();
    sep12Response.setSender(
        sep12Config.getSender() == null
            ? new Sep31InfoResponse.Sep12TypesResponse()
            : sep12TypesResponse("sep31-sender", sep12Config.getSender().getDescription()));
    sep12Response.setReceiver(
        sep12Config.getReceiver() == null
            ? new Sep31InfoResponse.Sep12TypesResponse()
            : sep12TypesResponse("sep31-receiver", sep12Config.getReceiver().getDescription()));
    return sep12Response;
  }

  private static Sep31InfoResponse.Sep12TypesResponse sep12TypesResponse(
      String type, String description) {
    Sep31InfoResponse.Sep12TypeResponse typeResponse = new Sep31InfoResponse.Sep12TypeResponse();
    typeResponse.setDescription(description);
    Sep31InfoResponse.Sep12TypesResponse typesResponse = new Sep31InfoResponse.Sep12TypesResponse();
    typesResponse.setTypes(Map.of(type, typeResponse));
    return typesResponse;
  }

  /**
   * Advertises the `fields.transaction` entries a sending anchor must/may supply on `POST
   * /transactions`, per SEP-31's `/info` fields object schema -- null (omitted from `GET /info`) if
   * the asset's config doesn't set a `fields` block.
   */
  private static Sep31InfoResponse.FieldsResponse fieldsResponseFromConfig(
      Sep31Info.Fields fieldsConfig) {
    if (fieldsConfig == null || fieldsConfig.getTransaction() == null) {
      return null;
    }
    Map<String, Sep31InfoResponse.FieldResponse> transaction = new HashMap<>();
    fieldsConfig
        .getTransaction()
        .forEach(
            (fieldName, field) -> {
              Sep31InfoResponse.FieldResponse fieldResponse = new Sep31InfoResponse.FieldResponse();
              fieldResponse.setDescription(field.getDescription());
              fieldResponse.setChoices(field.getChoices());
              fieldResponse.setOptional(field.isOptional());
              transaction.put(fieldName, fieldResponse);
            });
    Sep31InfoResponse.FieldsResponse fieldsResponse = new Sep31InfoResponse.FieldsResponse();
    fieldsResponse.setTransaction(transaction);
    return fieldsResponse;
  }

  @Data
  public static class Context {
    private Sep31Transaction transaction;
    private Sep31PostTransactionRequest request;
    private Sep38Quote quote;
    private WebAuthJwt webAuthJwt;
    private FeeDetails fee;
    private AssetInfo asset;
    private Map<String, String> transactionFields;
    private static ThreadLocal<Context> context = new ThreadLocal<>();

    public static Context get() {
      if (context.get() == null) {
        context.set(new Context());
      }
      return context.get();
    }

    public static void reset() {
      // remove(), not set(null): the latter leaves the entry in the thread's map.
      context.remove();
    }

    /** Whether this thread holds a context; for tests. */
    static boolean isPresent() {
      return context.get() != null;
    }
  }
}
