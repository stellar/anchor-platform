package org.stellar.anchor.util;

import static org.stellar.anchor.util.AssetHelper.isDepositEnabled;
import static org.stellar.anchor.util.AssetHelper.isWithdrawEnabled;
import static org.stellar.anchor.util.MathHelper.decimal;

import java.math.BigDecimal;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.stellar.anchor.api.asset.StellarAssetInfo;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.sep.SepTransactionStatus;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.WebAuthJwt;
import org.stellar.anchor.client.ClientService;
import org.stellar.anchor.client.CustodialClient;
import org.stellar.sdk.Address;
import org.stellar.sdk.MuxedAccount;
import org.stellar.sdk.scval.Scv;

/** SEP request validations */
@RequiredArgsConstructor
public class SepRequestValidator {
  public static final String ERR_TOKEN_ACCOUNT_MISMATCH =
      "'account' does not match the one in the token";

  /** A muxed M address, the longest Stellar account (G and C addresses have 56 characters). */
  static final int MAX_ACCOUNT_LENGTH = 69;

  static final String ERR_INVALID_ACCOUNT = "invalid account";

  @NonNull private final AssetService assetService;
  @NonNull private final ClientService clientService;

  public static void validateAmount(String amount) throws AnchorException {
    validateAmount("", amount);
  }

  public static BigDecimal validateAmount(String messagePrefix, String amount)
      throws AnchorException {
    return validateAmount(messagePrefix, amount, false);
  }

  public static BigDecimal validateAmount(String messagePrefix, String amount, boolean allowZero)
      throws BadRequestException {
    // assetName
    if (StringHelper.isEmpty(amount)) {
      throw new BadRequestException(messagePrefix + "amount cannot be empty");
    }

    // reject before parsing: a long digit string is expensive to parse and to strip
    if (amount.length() > NumberHelper.MAX_AMOUNT_LENGTH) {
      throw new BadRequestException(messagePrefix + "amount is invalid");
    }

    BigDecimal sAmount;
    try {
      sAmount = decimal(amount);
    } catch (NumberFormatException e) {
      throw new BadRequestException(messagePrefix + "amount is invalid", e);
    }

    if (!NumberHelper.hasReasonableMagnitude(sAmount)) {
      throw new BadRequestException(messagePrefix + "amount is invalid");
    }

    if (allowZero) {
      if (sAmount.signum() < 0) {
        throw new BadRequestException(messagePrefix + "amount should be non-negative");
      }
    } else {
      if (sAmount.signum() < 1) {
        throw new BadRequestException(messagePrefix + "amount should be positive");
      }
    }
    return sAmount;
  }

  public static void validateAmountLimit(String messagePrefix, String amount, Long min, Long max)
      throws AnchorException {
    BigDecimal sAmount = validateAmount("", amount);

    // Validate min amount
    if (min != null) {
      BigDecimal bdMin = new BigDecimal(min);
      if (sAmount.compareTo(bdMin) < 0) {
        throw new BadRequestException(String.format("%samount less than min limit", messagePrefix));
      }
    }

    // Validate max amount
    if (max != null) {
      BigDecimal bdMax = new BigDecimal(max);
      if (sAmount.compareTo(bdMax) > 0) {
        throw new BadRequestException(String.format("%samount exceeds max limit", messagePrefix));
      }
    }
  }

  /**
   * Validates whether a specified funding method is supported for a given asset.
   *
   * @param assetID the unique id of the asset being validated.
   * @param method the funding method to validate.
   * @param supportedMethods a list of funding methods supported for the asset.
   * @throws BadRequestException if the provided funding method is not in the list of supported
   *     methods.
   */
  public static void validateFundingMethod(
      String assetID, String method, List<String> supportedMethods) throws BadRequestException {
    if (StringHelper.isEmpty(method)) {
      throw new BadRequestException("funding_method cannot be empty");
    }
    if (!supportedMethods.contains(method)) {
      throw new BadRequestException(
          String.format(
              "invalid funding method %s for asset %s, supported types are %s",
              method, assetID, supportedMethods));
    }
  }

  /**
   * Checks if the status is valid in a SEP.
   *
   * @param sep The sep number.
   * @param status The name (String) of the status to be checked.
   * @return true, if valid. Otherwise false
   */
  public static boolean validateTransactionStatus(String status, int sep) {
    for (SepTransactionStatus transactionStatus : SepTransactionStatus.values()) {
      if (transactionStatus.getStatus().equals(status)) {
        return validateTransactionStatus(transactionStatus, sep);
      }
    }

    return false;
  }

  /**
   * Checks if the status is valid in a SEP.
   *
   * @param sep The sep number.
   * @param status The status to be checked.
   * @return true, if valid. Otherwise false
   */
  public static boolean validateTransactionStatus(SepTransactionStatus status, int sep) {
    return switch (sep) {
      case 6 -> (SepHelper.sep6Statuses.contains(status));
      case 24 -> (SepHelper.sep24Statuses.contains(status));
      case 31 -> (SepHelper.sep31Statuses.contains(status));
      default -> false;
    };
  }

  /**
   * Validates that the requested asset is valid and enabled for deposit.
   *
   * @param assetCode the requested asset code
   * @return the asset if its valid and enabled for deposit
   * @throws SepValidationException if the asset is invalid or not enabled for deposit
   */
  public StellarAssetInfo getDepositAsset(String assetCode) throws SepValidationException {
    StellarAssetInfo asset = (StellarAssetInfo) assetService.getAsset(assetCode);
    if (asset == null || !isDepositEnabled(asset.getSep6())) {
      throw new SepValidationException(String.format("invalid operation for asset %s", assetCode));
    }
    return asset;
  }

  /**
   * Validates that the requested asset is valid and enabled for withdrawal.
   *
   * @param assetCode the requested asset code
   * @return the asset if its valid and enabled for withdrawal
   * @throws SepValidationException if the asset is invalid or not enabled for withdrawal
   */
  public StellarAssetInfo getWithdrawAsset(String assetCode) throws SepValidationException {
    StellarAssetInfo asset = (StellarAssetInfo) assetService.getAsset(assetCode);
    if (asset == null || !isWithdrawEnabled(asset.getSep6())) {
      throw new SepValidationException(String.format("invalid operation for asset %s", assetCode));
    }
    return asset;
  }

  /**
   * Validates that the requested amount is within bounds.
   *
   * @param requestAmount the requested amount
   * @param assetCode the requested asset code
   * @param scale the scale of the asset
   * @param minAmount the minimum amount
   * @param maxAmount the maximum amount
   * @throws SepValidationException if the amount is not within bounds
   */
  public void validateAmount(
      String requestAmount, String assetCode, int scale, Long minAmount, Long maxAmount)
      throws SepValidationException {
    // reject before parsing, and without echoing the string: a long digit string is expensive
    if (StringHelper.isEmpty(requestAmount)
        || requestAmount.length() > NumberHelper.MAX_AMOUNT_LENGTH) {
      throw new SepValidationException(String.format("invalid amount for asset %s", assetCode));
    }
    BigDecimal amount;
    try {
      amount = new BigDecimal(requestAmount);
    } catch (NumberFormatException e) {
      throw new SepValidationException(
          String.format("invalid amount %s for asset %s", requestAmount, assetCode));
    }
    if (!NumberHelper.hasReasonableMagnitude(amount)) {
      throw new SepValidationException(
          String.format("invalid amount %s for asset %s", requestAmount, assetCode));
    }
    if (amount.scale() > scale) {
      throw new SepValidationException(
          String.format(
              "invalid amount %s for asset %s, significant decimals is %s",
              requestAmount, assetCode, scale));
    }
    if (amount.compareTo(BigDecimal.ZERO) <= 0) {
      throw new SepValidationException(
          String.format("invalid amount %s for asset %s", requestAmount, assetCode));
    }
    if (minAmount != null && amount.compareTo(BigDecimal.valueOf(minAmount)) < 0) {
      throw new SepValidationException(
          String.format("invalid amount %s for asset %s", requestAmount, assetCode));
    }
    if (maxAmount != null && amount.compareTo(BigDecimal.valueOf(maxAmount)) > 0) {
      throw new SepValidationException(
          String.format("invalid amount %s for asset %s", requestAmount, assetCode));
    }
  }

  /**
   * Validates that the requested deposit/withdrawal type is valid.
   *
   * @param requestType the requested type
   * @param assetCode the requested asset code
   * @param validTypes the valid types
   * @throws SepValidationException if the type is invalid
   */
  public void validateTypes(String requestType, String assetCode, List<String> validTypes)
      throws SepValidationException {
    if (StringHelper.isEmpty(requestType)) {
      throw new SepValidationException(
          String.format(
              "this field cannot be null or empty for asset %s, supported types are %s",
              assetCode, validTypes));
    }
    if (!validTypes.contains(requestType)) {
      throw new SepValidationException(
          String.format(
              "invalid type %s for asset %s, supported types are %s",
              requestType, assetCode, validTypes));
    }
  }

  /**
   * Validates that the resolved destination account is permitted by the operator-configured
   * destination policy (CustodialClient.destinationAccounts / allowAnyDestination), then verifies
   * the address is syntactically valid. The caller is responsible for resolving the account to the
   * SEP-10 subject when the request omits it -- pass token.getOwnerAccount() (not
   * token.getAccount(), which always demuxes) when the request field is empty, so a muxed subject's
   * own sub-account isn't silently lost.
   *
   * @param token the SEP-10 JWT of the authenticated client
   * @param destinationAccount the already-resolved destination account
   * @throws SepValidationException if the account is not permitted or syntactically invalid
   */
  public void validateDestinationAccount(WebAuthJwt token, String destinationAccount)
      throws AnchorException {
    validateDestinationAccount(token.getAccount(), destinationAccount);
  }

  public void validateDestinationAccount(String webAuthAccount, String destinationAccount)
      throws AnchorException {
    refuseLongAccount(destinationAccount);
    String webAuthBase = webAuthAccount;
    try {
      if (SepHelper.accountType(webAuthAccount) == SepHelper.AccountType.Muxed) {
        webAuthBase = new MuxedAccount(webAuthAccount).getAccountId();
      }
    } catch (RuntimeException ex) {
      throw new SepValidationException(
          String.format("invalid token account %s", webAuthAccount), ex);
    }

    String destinationBase = destinationAccount;
    SepHelper.AccountType destAccountType;
    try {
      destAccountType = SepHelper.accountType(destinationAccount);
    } catch (IllegalArgumentException ex) {
      throw new SepValidationException(String.format("invalid account %s", destinationAccount), ex);
    }
    if (destAccountType == SepHelper.AccountType.Muxed) {
      try {
        destinationBase = new MuxedAccount(destinationAccount).getAccountId();
      } catch (RuntimeException ex) {
        Log.warnF(
            "Failed to demux destination account {}, length={}: {}",
            Log.shorter(destinationAccount),
            destinationAccount.length(),
            ex.getMessage());
      }
    }
    if (!destinationBase.equals(webAuthBase)) {
      CustodialClient clientConfig = clientService.getClientConfigBySigningKey(webAuthBase);
      if (clientConfig != null && clientConfig.isAllowAnyDestination()) {
      } else if (clientConfig != null
          && clientConfig.getDestinationAccounts() != null
          && !clientConfig.getDestinationAccounts().isEmpty()) {
        if (!clientConfig.getDestinationAccounts().contains(destinationBase)) {
          Log.infoF(
              "The request account:{} (length={}) for wallet:{} is not in the allowed destination"
                  + " accounts list",
              Log.shorter(destinationAccount),
              destinationAccount.length(),
              clientConfig.getName());
          throw new SepValidationException("Provided 'account' is not allowed");
        }
      } else {
        Log.infoF(
            "The request account:{} (length={}) does not match the one in the token:{}",
            Log.shorter(destinationAccount),
            destinationAccount.length(),
            Log.shorter(webAuthAccount));
        throw new SepValidationException(ERR_TOKEN_ACCOUNT_MISMATCH);
      }
    }
    validateAccount(destinationAccount);
  }

  /**
   * Validates that the account is a valid Stellar account.
   *
   * @param account the account
   * @throws SepValidationException if the account is invalid
   */
  public void validateAccount(String account) throws AnchorException {
    refuseLongAccount(account);
    try {
      switch (SepHelper.accountType(account)) {
        case Classic:
        case Contract:
          try {
            Address.fromSCAddress(Scv.fromAddress(Scv.toAddress(account)).toSCAddress());
          } catch (RuntimeException ex) {
            throw new SepValidationException(String.format("invalid account %s", account));
          }
          break;
        case Muxed:
          try {
            new MuxedAccount(account);
          } catch (RuntimeException ex) {
            throw new SepValidationException(String.format("invalid account %s", account));
          }
          break;
      }
    } catch (IllegalArgumentException ex) {
      throw new SepValidationException(String.format("invalid account %s", account), ex);
    }
  }

  /**
   * Refuses an account longer than any Stellar address before it is decoded or logged: the SDK's
   * demux of a long M value and the log lines would copy the whole value.
   */
  private static void refuseLongAccount(String account) throws SepValidationException {
    if (account != null && account.length() > MAX_ACCOUNT_LENGTH) {
      Log.infoF("SEP request refused: account is too long, length={}", account.length());
      throw new SepValidationException(ERR_INVALID_ACCOUNT);
    }
  }
}
