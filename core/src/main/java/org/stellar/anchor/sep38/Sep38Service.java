package org.stellar.anchor.sep38;

import static org.stellar.anchor.api.sep.sep38.Sep38Context.*;
import static org.stellar.anchor.api.sep.sep38.Sep38QuoteResponse.*;
import static org.stellar.anchor.event.EventService.EventQueue.TRANSACTION;
import static org.stellar.anchor.sep38.Sep38Helper.sep38QuoteResponseFromQuote;
import static org.stellar.anchor.util.BeanHelper.updateField;
import static org.stellar.anchor.util.Log.*;
import static org.stellar.anchor.util.MathHelper.decimal;
import static org.stellar.anchor.util.MathHelper.formatAmount;
import static org.stellar.anchor.util.MetricConstants.SEP38_PRICE_QUERIED;
import static org.stellar.anchor.util.MetricConstants.SEP38_QUOTE_CREATED;
import static org.stellar.anchor.util.NumberHelper.DEFAULT_ROUNDING_MODE;
import static org.stellar.anchor.util.SepRequestValidator.validateAmount;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.stellar.anchor.api.callback.*;
import org.stellar.anchor.api.event.AnchorEvent;
import org.stellar.anchor.api.exception.AnchorException;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.api.exception.NotFoundException;
import org.stellar.anchor.api.exception.ServerErrorException;
import org.stellar.anchor.api.platform.GetQuoteResponse;
import org.stellar.anchor.api.sep.sep38.*;
import org.stellar.anchor.api.shared.FeeDetails;
import org.stellar.anchor.api.shared.StellarId;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.WebAuthJwt;
import org.stellar.anchor.config.Sep38Config;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.util.Log;

public class Sep38Service {
  final Sep38Config sep38Config;
  final AssetService assetService;
  final RateIntegration rateIntegration;
  final Sep38QuoteStore sep38QuoteStore;
  final EventService.Session eventSession;
  final InfoResponse infoResponse;
  final Map<String, InfoResponse.Asset> assetMap;
  final int pricePrecision = 10;
  // Absorbs request latency and clock skew, so a client asking to expire "now" isn't rejected
  // just because a few seconds elapsed in transit.
  static final long EXPIRE_AFTER_GRACE_PERIOD_SECONDS = 60;
  final Counter sep38PriceQueriedCounter = Metrics.counter(SEP38_PRICE_QUERIED);
  final Counter sep38QuoteCreatedCounter = Metrics.counter(SEP38_QUOTE_CREATED);

  public Sep38Service(
      Sep38Config sep38Config,
      AssetService assetService,
      RateIntegration rateIntegration,
      Sep38QuoteStore sep38QuoteStore,
      EventService eventService) {
    debug("sep38Config:", sep38Config);
    this.sep38Config = sep38Config;
    this.assetService = assetService;
    this.rateIntegration = rateIntegration;
    this.sep38QuoteStore = sep38QuoteStore;
    this.eventSession = eventService.createSession(this.getClass().getName(), TRANSACTION);
    this.infoResponse = new InfoResponse(this.assetService.getAssets());
    assetMap = new HashMap<>();
    this.infoResponse.getAssets().forEach(asset -> assetMap.put(asset.getAsset(), asset));
    Log.info("Sep38Service initialized.");
  }

  public InfoResponse getInfo() {
    return this.infoResponse;
  }

  public GetPricesResponse getPrices(
      String sellAssetName,
      String sellAmount,
      String sellDeliveryMethod,
      String buyDeliveryMethod,
      String countryCode)
      throws AnchorException {
    if (this.rateIntegration == null) {
      throw new ServerErrorException("internal server error");
    }
    validateAsset("sell_", sellAssetName);
    validateAmount("sell_", sellAmount);

    InfoResponse.Asset sellAsset = assetMap.get(sellAssetName);

    // sellDeliveryMethod
    if (!Objects.toString(sellDeliveryMethod, "").isEmpty()) {
      if (!sellAsset.supportsSellDeliveryMethod(sellDeliveryMethod)) {
        throw new BadRequestException("Unsupported sell delivery method");
      }
    }

    // countryCode
    if (!Objects.toString(countryCode, "").isEmpty()) {
      if (sellAsset.getCountryCodes() == null
          || !sellAsset.getCountryCodes().contains(countryCode)) {
        throw new BadRequestException("Unsupported country code");
      }
    }

    // Make requests to `GET {quoteIntegration}/rates`
    GetRateRequest.GetRateRequestBuilder builder =
        GetRateRequest.builder()
            .type(GetRateRequest.Type.INDICATIVE)
            .sellAsset(sellAssetName)
            .sellAmount(sellAmount)
            .countryCode(countryCode)
            .sellDeliveryMethod(sellDeliveryMethod)
            .buyDeliveryMethod(buyDeliveryMethod);
    GetPricesResponse response = new GetPricesResponse();
    for (String buyAssetName : sellAsset.getExchangeableAssetNames()) {
      InfoResponse.Asset buyAsset = this.assetMap.get(buyAssetName);
      if (buyAsset == null || !buyAsset.supportsBuyDeliveryMethod(buyDeliveryMethod)) {
        continue;
      }

      GetRateRequest request = builder.buyAsset(buyAssetName).build();
      GetRateResponse rateResponse = this.rateIntegration.getRate(request);
      GetRateResponse.Rate rate = rateResponse.getRate();
      response.addAsset(buyAssetName, buyAsset.getDecimals(), rate.getPrice());
    }

    // increment counter
    sep38PriceQueriedCounter.increment();
    return response;
  }

  public void validateAsset(String prefix, String assetName) throws AnchorException {
    // assetName
    if (Objects.toString(assetName, "").isEmpty()) {
      throw new BadRequestException(prefix + "asset cannot be empty");
    }

    InfoResponse.Asset asset = assetMap.get(assetName);
    if (asset == null) {
      throw new NotFoundException(prefix + "asset not found");
    }
  }

  public GetPriceResponse getPrice(WebAuthJwt token, Sep38GetPriceRequest getPriceRequest)
      throws AnchorException {
    String sellAssetName = getPriceRequest.getSellAssetName();
    String sellAmount = getPriceRequest.getSellAmount();
    String sellDeliveryMethod = getPriceRequest.getSellDeliveryMethod();
    String buyAssetName = getPriceRequest.getBuyAssetName();
    String buyAmount = getPriceRequest.getBuyAmount();
    String buyDeliveryMethod = getPriceRequest.getBuyDeliveryMethod();
    String countryCode = getPriceRequest.getCountryCode();
    Sep38Context context = getPriceRequest.getContext();

    if (this.rateIntegration == null) {
      // log-and-throw: the exception hides the reason from the caller.
      Log.error("rateIntegration should not be null!");
      throw new ServerErrorException("internal server error");
    }
    validateAsset("sell_", sellAssetName);
    validateAsset("buy_", buyAssetName);

    if ((sellAmount == null && buyAmount == null) || (sellAmount != null && buyAmount != null)) {
      throw new BadRequestException("Please provide either sell_amount or buy_amount");
    } else if (sellAmount != null) {
      validateAmount("sell_", sellAmount);
    } else {
      validateAmount("buy_", buyAmount);
    }

    InfoResponse.Asset sellAsset = assetMap.get(sellAssetName);
    InfoResponse.Asset buyAsset = assetMap.get(buyAssetName);

    // sellDeliveryMethod
    if (!Objects.toString(sellDeliveryMethod, "").isEmpty()) {
      if (!sellAsset.supportsSellDeliveryMethod(sellDeliveryMethod)) {
        throw new BadRequestException("Unsupported sell delivery method");
      }
    }

    // buyDeliveryMethod
    if (!Objects.toString(buyDeliveryMethod, "").isEmpty()) {
      if (!buyAsset.supportsBuyDeliveryMethod(buyDeliveryMethod)) {
        throw new BadRequestException("Unsupported buy delivery method");
      }
    }

    // countryCode
    if (!Objects.toString(countryCode, "").isEmpty()) {
      List<String> sellCountryCodes = sellAsset.getCountryCodes();
      List<String> buyCountryCodes = buyAsset.getCountryCodes();
      boolean bothCountryCodesAreNull = sellCountryCodes == null && buyCountryCodes == null;
      boolean countryCodeIsSupportedForSell =
          sellCountryCodes != null && sellCountryCodes.contains(countryCode);
      boolean countryCodeIsSupportedForBuy =
          buyCountryCodes != null && buyCountryCodes.contains(countryCode);
      if (bothCountryCodesAreNull
          || !(countryCodeIsSupportedForSell || countryCodeIsSupportedForBuy)) {
        throw new BadRequestException("Unsupported country code");
      }
    }

    // context
    if (context == null || !List.of(SEP6, SEP31).contains(context)) {
      throw new BadRequestException("Unsupported context. Should be one of [sep6, sep31].");
    }

    GetRateRequest.GetRateRequestBuilder rrBuilder =
        GetRateRequest.builder()
            .type(GetRateRequest.Type.INDICATIVE)
            .sellAsset(sellAssetName)
            .sellAmount(sellAmount)
            .sellDeliveryMethod(sellDeliveryMethod)
            .buyAsset(buyAssetName)
            .buyAmount(buyAmount)
            .buyDeliveryMethod(buyDeliveryMethod)
            .countryCode(countryCode);

    String clientId = getClientIdFromToken(token);
    if (clientId != null) {
      rrBuilder.clientId(clientId);
    }

    // Get the rate
    GetRateRequest request = rrBuilder.build();
    GetRateResponse rateResponse = this.rateIntegration.getRate(request);
    GetRateResponse.Rate rate = rateResponse.getRate();

    String totalPrice =
        getTotalPrice(
            decimal(rate.getSellAmount(), pricePrecision),
            decimal(rate.getBuyAmount(), pricePrecision));

    FeeDetails feeDetails =
        (rate.getFee() != null)
            ? rate.getFee()
            : new FeeDetails("0", sellAssetName, new ArrayList<>());

    return GetPriceResponse.builder()
        .price(rate.getPrice())
        .totalPrice(totalPrice)
        .fee(feeDetails)
        .sellAmount(rate.getSellAmount())
        .buyAmount(rate.getBuyAmount())
        .build();
  }

  public Sep38QuoteResponse postQuote(WebAuthJwt token, Sep38PostQuoteRequest request)
      throws AnchorException {
    // validate token
    Pair<String, Pair<String, String>> accountInfo = validateToken(token);
    String account = accountInfo.getLeft();
    String memo = accountInfo.getRight().getLeft();
    String memoType = accountInfo.getRight().getRight();

    // validate request
    validateQuoteRequest(request);

    // Get the rate
    GetRateResponse.Rate rate = getRateFromQuoteRequest(token, request);

    // save firm quote in the local database
    Sep38Quote quote =
        new Sep38QuoteBuilder(sep38QuoteStore)
            .id(rate.getId())
            .price(rate.getPrice())
            .totalPrice(
                getTotalPrice(
                    decimal(rate.getSellAmount(), pricePrecision),
                    decimal(rate.getBuyAmount(), pricePrecision)))
            .sellAsset(request.getSellAssetName())
            .sellAmount(
                formatAmount(
                    decimal(rate.getSellAmount()),
                    assetMap.get(request.getSellAssetName()).getDecimals()))
            .sellDeliveryMethod(request.getSellDeliveryMethod())
            .buyAsset(request.getBuyAssetName())
            .buyAmount(
                formatAmount(
                    decimal(rate.getBuyAmount()),
                    assetMap.get(request.getBuyAssetName()).getDecimals()))
            .buyDeliveryMethod(request.getBuyDeliveryMethod())
            .expiresAt(rate.getExpiresAt())
            .createdAt(Instant.now())
            .creatorAccountId(account)
            .creatorMemo(memo)
            .creatorMemoType(memoType)
            .fee(rate.getFee())
            .build();

    // TODO: open the connection with DB and only commit/save after publishing the event:
    this.sep38QuoteStore.save(quote);

    // send event
    sendQuoteCreatedEvent(quote, rate);

    // increment counter
    sep38QuoteCreatedCounter.increment();

    return sep38QuoteResponseFromQuote(quote);
  }

  private void sendQuoteCreatedEvent(Sep38Quote quote, GetRateResponse.Rate rate)
      throws AnchorException {
    AnchorEvent event =
        AnchorEvent.builder()
            .type(AnchorEvent.Type.QUOTE_CREATED)
            .id(UUID.randomUUID().toString())
            .sep("38")
            .quote(
                GetQuoteResponse.builder()
                    .creator(
                        StellarId.builder()
                            // TODO where to get StellarId.id?
                            .account(quote.getCreatorAccountId())
                            .build())
                    .build())
            .build();

    updateField(quote, "id", event, "quote.id");
    updateField(quote, "sellAsset", event, "quote.sellAsset");
    updateField(quote, "sellAmount", event, "quote.sellAmount");
    updateField(quote, "sellDeliveryMethod", event, "quote.sellDeliveryMethod");
    updateField(quote, "buyAsset", event, "quote.buyAsset");
    updateField(quote, "buyAmount", event, "quote.buyAmount");
    updateField(quote, "buyDeliveryMethod", event, "quote.buyDeliveryMethod");
    updateField(quote, "expiresAt", event, "quote.expiresAt");
    updateField(quote, "createdAt", event, "quote.createdAt");
    updateField(quote, "price", event, "quote.price");
    updateField(quote, "totalPrice", event, "quote.totalPrice");
    updateField(quote, "creatorAccountId", event, "quote.creator.account");
    updateField(quote, "transactionId", event, "quote.transactionId");
    updateField(rate, "fee", event, "quote.fee");

    // publish event
    eventSession.publish(event);
  }

  private GetRateResponse.Rate getRateFromQuoteRequest(
      WebAuthJwt token, Sep38PostQuoteRequest request) throws AnchorException {
    GetRateRequest.GetRateRequestBuilder getRateRequestBuilder =
        GetRateRequest.builder()
            .type(GetRateRequest.Type.FIRM)
            .sellAsset(request.getSellAssetName())
            .sellAmount(request.getSellAmount())
            .sellDeliveryMethod(request.getSellDeliveryMethod())
            .buyAsset(request.getBuyAssetName())
            .buyAmount(request.getBuyAmount())
            .buyDeliveryMethod(request.getBuyDeliveryMethod())
            .countryCode(request.getCountryCode())
            .expireAfter(request.getExpireAfter());

    // Sets the clientId if the customer exists
    String clientId = getClientIdFromToken(token);
    if (clientId != null) {
      getRateRequestBuilder.clientId(clientId);
    }
    GetRateRequest getRateRequest = getRateRequestBuilder.build();

    // Get and set the rate
    GetRateResponse.Rate rate = this.rateIntegration.getRate(getRateRequest).getRate();
    if (rate.getBuyAmount() == null || rate.getSellAmount() == null) {
      throw new ServerErrorException(
          String.format(
              "Unable to calculate total_price with buy_amount: %s and sell_amount: %s",
              rate.getBuyAmount(), rate.getSellAmount()));
    }
    // The rate callback computes the actual expires_at - it may round up or otherwise transform
    // the requested expire_after (or apply its own default policy when none was given) - so the
    // max-expiration ceiling must be enforced against what it actually returns, not only against
    // the client's raw expire_after validated above. Without this, a callback that rounds up to
    // e.g. the next day's noon can push expires_at past the configured maximum even when
    // expire_after itself was in bounds, or exceed a small configured maximum by default.
    if (rate.getExpiresAt() == null) {
      // ExchangeAmountsCalculator/Sep31Service's own expiry checks treat a null expiresAt as
      // never-expiring, so letting one through here would produce a quote valid forever - a
      // stricter bypass of this ceiling than any finite value could be.
      throw new ServerErrorException("Rate callback returned a null expires_at");
    }
    int maxQuoteExpirationSeconds = getValidatedMaxQuoteExpirationSeconds();
    if (rate.getExpiresAt().isAfter(Instant.now().plusSeconds(maxQuoteExpirationSeconds))) {
      throw new ServerErrorException(
          "Rate callback returned expires_at="
              + rate.getExpiresAt()
              + ", which exceeds the maximum quote expiration of "
              + maxQuoteExpirationSeconds
              + " seconds");
    }
    return rate;
  }

  private int getValidatedMaxQuoteExpirationSeconds() throws ServerErrorException {
    Integer maxQuoteExpirationSeconds = sep38Config.getMaxQuoteExpirationSeconds();
    if (maxQuoteExpirationSeconds == null || maxQuoteExpirationSeconds <= 0) {
      // PropertySep38Config.validate() rejects this at startup, but sep38Config is an interface -
      // guard against a misconfigured or non-validated implementation instead of unboxing a null
      // Integer, which would surface as a raw NullPointerException.
      throw new ServerErrorException("sep38.max_quote_expiration_seconds is not configured");
    }
    return maxQuoteExpirationSeconds;
  }

  private Pair<String, Pair<String, String>> validateToken(WebAuthJwt token)
      throws BadRequestException {
    if (token == null) {
      throw new BadRequestException("missing web auth token");
    }
    Sep38QuoteOwnership.Identity identity = Sep38QuoteOwnership.identityOf(token);
    if (identity == null) {
      throw new BadRequestException("web auth token is malformed");
    }
    return Pair.of(identity.account(), Pair.of(identity.memo(), identity.memoType()));
  }

  public Sep38QuoteResponse getQuote(WebAuthJwt token, String quoteId) throws AnchorException {
    if (this.sep38QuoteStore == null) {
      throw new ServerErrorException("internal server error");
    }

    // validate token
    validateToken(token);

    // empty quote id
    if (StringUtils.isEmpty(quoteId)) {
      throw new BadRequestException("quote id cannot be empty");
    }

    // validate consistency between quote and jwt token
    Sep38Quote quote = this.sep38QuoteStore.findByQuoteId(quoteId);
    if (quote == null || !Sep38QuoteOwnership.isCreatedBy(quote, token)) {
      throw new NotFoundException("quote not found");
    }

    return builder()
        .id(quote.getId())
        .expiresAt(quote.getExpiresAt())
        .totalPrice(quote.getTotalPrice())
        .price(quote.getPrice())
        .sellAsset(quote.getSellAsset())
        .sellAmount(quote.getSellAmount())
        .sellDeliveryMethod(quote.getSellDeliveryMethod())
        .buyAsset(quote.getBuyAsset())
        .buyAmount(quote.getBuyAmount())
        .buyDeliveryMethod(quote.getBuyDeliveryMethod())
        .fee(quote.getFee())
        .build();
  }

  private void validateQuoteRequest(Sep38PostQuoteRequest request) throws AnchorException {
    validateAsset("sell_", request.getSellAssetName());
    validateAsset("buy_", request.getBuyAssetName());

    // validate amounts
    if ((request.getSellAmount() == null && request.getBuyAmount() == null)
        || (request.getSellAmount() != null && request.getBuyAmount() != null)) {
      throw new BadRequestException("Please provide either sell_amount or buy_amount");
    } else if (request.getSellAmount() != null) {
      validateAmount("sell_", request.getSellAmount());
    } else {
      validateAmount("buy_", request.getBuyAmount());
    }

    // validate sellDeliveryMethod
    InfoResponse.Asset sellAsset = assetMap.get(request.getSellAssetName());
    InfoResponse.Asset buyAsset = assetMap.get(request.getBuyAssetName());

    if (!Objects.toString(request.getSellDeliveryMethod(), "").isEmpty()) {
      if (!sellAsset.supportsSellDeliveryMethod(request.getSellDeliveryMethod())) {
        throw new BadRequestException("Unsupported sell delivery method");
      }
    }

    // validate buyDeliveryMethod
    if (!Objects.toString(request.getBuyDeliveryMethod(), "").isEmpty()) {
      if (!buyAsset.supportsBuyDeliveryMethod(request.getBuyDeliveryMethod())) {
        throw new BadRequestException("Unsupported buy delivery method");
      }
    }

    // SEP-38: provide either sell_delivery_method or buy_delivery_method, but not both. Unless the
    // asset lists at most one method, one of them must be provided.
    boolean hasSellDeliveryMethod =
        !Objects.toString(request.getSellDeliveryMethod(), "").isEmpty();
    boolean hasBuyDeliveryMethod = !Objects.toString(request.getBuyDeliveryMethod(), "").isEmpty();
    if (hasSellDeliveryMethod && hasBuyDeliveryMethod) {
      throw new BadRequestException(
          "Please provide either sell_delivery_method or buy_delivery_method, not both");
    }
    if (!hasSellDeliveryMethod
        && !hasBuyDeliveryMethod
        && (listsMoreThanOne(sellAsset.getSellDeliveryMethods())
            || listsMoreThanOne(buyAsset.getBuyDeliveryMethods()))) {
      throw new BadRequestException("sell_delivery_method or buy_delivery_method is required");
    }

    // validate countryCode
    if (!Objects.toString(request.getCountryCode(), "").isEmpty()) {
      List<String> sellCountryCodes = sellAsset.getCountryCodes();
      List<String> buyCountryCodes = buyAsset.getCountryCodes();
      boolean bothCountryCodesAreNull = sellCountryCodes == null && buyCountryCodes == null;
      boolean countryCodeIsSupportedForSell =
          sellCountryCodes != null && sellCountryCodes.contains(request.getCountryCode());
      boolean countryCodeIsSupportedForBuy =
          buyCountryCodes != null && buyCountryCodes.contains(request.getCountryCode());
      if (bothCountryCodesAreNull
          || !(countryCodeIsSupportedForSell || countryCodeIsSupportedForBuy)) {
        throw new BadRequestException("Unsupported country code");
      }
    }

    // validate expireAfter
    if (!Objects.toString(request.getExpireAfter(), "").isEmpty()) {
      Instant expireAfter;
      try {
        expireAfter = Instant.parse(request.getExpireAfter());
      } catch (Exception ex) {
        throw new BadRequestException("expire_after is invalid");
      }
      // A firm-price quote is a free option on the anchor's book: the client picks when to
      // exercise it, and the anchor is bound either way. Without a ceiling here, the client's
      // own expire_after becomes the anchor's entire expiry policy (see ANCHOR-1314) - reject
      // both a request the anchor can never honor (already expired) and one that leaves the
      // anchor exposed indefinitely, rather than silently complying with either.
      Instant now = Instant.now();
      if (expireAfter.isBefore(now.minusSeconds(EXPIRE_AFTER_GRACE_PERIOD_SECONDS))) {
        throw new BadRequestException("expire_after cannot be in the past");
      }
      int maxQuoteExpirationSeconds = getValidatedMaxQuoteExpirationSeconds();
      if (expireAfter.isAfter(now.plusSeconds(maxQuoteExpirationSeconds))) {
        throw new BadRequestException(
            "expire_after exceeds the maximum quote expiration of "
                + maxQuoteExpirationSeconds
                + " seconds");
      }
    }

    // validate context
    Sep38Context context = request.getContext();
    if (context == null || !List.of(SEP6, SEP24, SEP31).contains(context)) {
      throw new BadRequestException("Unsupported context. Should be one of [sep6, sep24, sep31].");
    }
  }

  private static boolean listsMoreThanOne(List<?> deliveryMethods) {
    return deliveryMethods != null && deliveryMethods.size() > 1;
  }

  private String getTotalPrice(BigDecimal bSellAmount, BigDecimal bBuyAmount) {
    // total_price = sell_amount / buy_amount
    BigDecimal bTotalPrice = bSellAmount.divide(bBuyAmount, pricePrecision, DEFAULT_ROUNDING_MODE);

    return formatAmount(bTotalPrice, pricePrecision);
  }

  private String getClientIdFromToken(WebAuthJwt token) {
    if (token == null) return null;
    return token.getAccount();
  }
}
