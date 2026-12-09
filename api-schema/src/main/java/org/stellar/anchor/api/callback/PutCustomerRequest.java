package org.stellar.anchor.api.callback;

import com.google.gson.annotations.SerializedName;
import lombok.Builder;
import lombok.Data;
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest;

/**
 * The request body of PUT /customer endpoint.
 *
 * @see <a
 *     href="https://github.com/stellar/stellar-docs/blob/main/openapi/anchor-platform/Callbacks%20API.yml">Callback
 *     API</a>
 */
@Data
@Builder
public class PutCustomerRequest {
  String id;
  String account;
  String memo;

  @SerializedName("transaction_id")
  String transactionId;

  @SerializedName("memo_type")
  String memoType;

  String type;

  @SerializedName("first_name")
  String firstName;

  @SerializedName("last_name")
  String lastName;

  @SerializedName("additional_name")
  String additionalName;

  @SerializedName("address_country_code")
  String addressCountryCode;

  @SerializedName("state_or_province")
  String stateOrProvince;

  String city;

  @SerializedName("postal_code")
  String postalCode;

  String address;

  @SerializedName("mobile_number")
  String mobileNumber;

  @SerializedName("email_address")
  String emailAddress;

  @SerializedName("birth_date")
  String birthDate;

  @SerializedName("birth_place")
  String birthPlace;

  @SerializedName("birth_country_code")
  String birthCountryCode;

  @SerializedName("bank_name")
  String bankName;

  @SerializedName("bank_account_number")
  String bankAccountNumber;

  @SerializedName("bank_account_type")
  String bankAccountType;

  @SerializedName("bank_number")
  String bankNumber;

  @SerializedName("bank_phone_number")
  String bankPhoneNumber;

  @SerializedName("bank_branch_number")
  String bankBranchNumber;

  @SerializedName("external_transfer_memo")
  String externalTransferMemo;

  @SerializedName("clabe_number")
  String clabeNumber;

  @SerializedName("cbu_number")
  String cbuNumber;

  @SerializedName("cbu_alias")
  String cbuAlias;

  @SerializedName("mobile_money_number")
  String mobileMoneyNumber;

  @SerializedName("mobile_money_provider")
  String mobileMoneyProvider;

  @SerializedName("crypto_address")
  String cryptoAddress;

  @Deprecated
  @SerializedName("crypto_memo")
  String cryptoMemo;

  @SerializedName("tax_id")
  String taxId;

  @SerializedName("tax_id_name")
  String taxIdName;

  String occupation;

  @SerializedName("employer_name")
  String employerName;

  @SerializedName("employer_address")
  String employerAddress;

  @SerializedName("language_code")
  String languageCode;

  @SerializedName("id_type")
  String idType;

  @SerializedName("id_country_code")
  String idCountryCode;

  @SerializedName("id_issue_date")
  String idIssueDate;

  @SerializedName("id_expiration_date")
  String idExpirationDate;

  @SerializedName("id_number")
  String idNumber;

  @SerializedName("photo_id_front")
  byte[] photoIdFront;

  @SerializedName("photo_id_back")
  byte[] photoIdBack;

  @SerializedName("notary_approval_of_photo_id")
  byte[] notaryApprovalOfPhotoId;

  @SerializedName("ip_address")
  String ipAddress;

  @SerializedName("photo_proof_residence")
  byte[] photoProofResidence;

  String sex;

  @SerializedName("photo_proof_of_income")
  byte[] photoProofOfIncome;

  @SerializedName("proof_of_liveness")
  byte[] proofOfLiveness;

  @SerializedName("referral_id")
  String referralId;

  @SerializedName("mobile_number_verification")
  String mobileNumberVerification;

  @SerializedName("email_address_verification")
  String emailAddressVerification;

  @SuppressWarnings("deprecation") // crypto_memo is deprecated in SEP-12 but still forwarded
  public static PutCustomerRequest from(Sep12PutCustomerRequest request) {
    if (request == null) {
      return null;
    }
    return PutCustomerRequest.builder()
        .id(request.getId())
        .account(request.getAccount())
        .memo(request.getMemo())
        .transactionId(request.getTransactionId())
        .memoType(request.getMemoType())
        .type(request.getType())
        .firstName(request.getFirstName())
        .lastName(request.getLastName())
        .additionalName(request.getAdditionalName())
        .addressCountryCode(request.getAddressCountryCode())
        .stateOrProvince(request.getStateOrProvince())
        .city(request.getCity())
        .postalCode(request.getPostalCode())
        .address(request.getAddress())
        .mobileNumber(request.getMobileNumber())
        .emailAddress(request.getEmailAddress())
        .birthDate(request.getBirthDate())
        .birthPlace(request.getBirthPlace())
        .birthCountryCode(request.getBirthCountryCode())
        .bankName(request.getBankName())
        .bankAccountNumber(request.getBankAccountNumber())
        .bankAccountType(request.getBankAccountType())
        .bankNumber(request.getBankNumber())
        .bankPhoneNumber(request.getBankPhoneNumber())
        .bankBranchNumber(request.getBankBranchNumber())
        .externalTransferMemo(request.getExternalTransferMemo())
        .clabeNumber(request.getClabeNumber())
        .cbuNumber(request.getCbuNumber())
        .cbuAlias(request.getCbuAlias())
        .mobileMoneyNumber(request.getMobileMoneyNumber())
        .mobileMoneyProvider(request.getMobileMoneyProvider())
        .cryptoAddress(request.getCryptoAddress())
        .cryptoMemo(request.getCryptoMemo())
        .taxId(request.getTaxId())
        .taxIdName(request.getTaxIdName())
        .occupation(request.getOccupation())
        .employerName(request.getEmployerName())
        .employerAddress(request.getEmployerAddress())
        .languageCode(request.getLanguageCode())
        .idType(request.getIdType())
        .idCountryCode(request.getIdCountryCode())
        .idIssueDate(request.getIdIssueDate())
        .idExpirationDate(request.getIdExpirationDate())
        .idNumber(request.getIdNumber())
        .photoIdFront(request.getPhotoIdFront())
        .photoIdBack(request.getPhotoIdBack())
        .notaryApprovalOfPhotoId(request.getNotaryApprovalOfPhotoId())
        .ipAddress(request.getIpAddress())
        .photoProofResidence(request.getPhotoProofResidence())
        .sex(request.getSex())
        .photoProofOfIncome(request.getPhotoProofOfIncome())
        .proofOfLiveness(request.getProofOfLiveness())
        .referralId(request.getReferralId())
        .mobileNumberVerification(request.getMobileNumberVerification())
        .emailAddressVerification(request.getEmailAddressVerification())
        .build();
  }
}
