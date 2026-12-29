package org.stellar.anchor.platform.utils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.stellar.anchor.api.asset.AssetInfo;
import org.stellar.anchor.api.asset.Sep31Info;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.util.StringHelper;

/** Handles the field names a business server asks a wallet to supply again. */
public class RequiredInfoUpdatesHelper {
  private RequiredInfoUpdatesHelper() {}

  /**
   * Refuses a null or blank name: a wallet could never supply such a field.
   *
   * @throws BadRequestException if a name is null or blank.
   */
  public static void validateFieldNames(List<String> fieldNames) throws BadRequestException {
    for (String fieldName : fieldNames) {
      if (fieldName == null || fieldName.trim().isEmpty()) {
        throw new BadRequestException(
            "required_info_updates must not contain null or blank field names");
      }
    }
  }

  /**
   * Expands a flat list of names into the shape SEP-31 stores and returns. SEP-31 requires a
   * description per field, so one is derived from the name when none was supplied; the supplied
   * choices and optional flag are kept in that case.
   *
   * @param fieldNames the requested field names.
   * @param suppliedMetadata the metadata by field name, or null.
   * @throws BadRequestException if a name is null or blank.
   */
  public static Sep31Info.Fields toSep31Fields(
      List<String> fieldNames, Map<String, AssetInfo.Field> suppliedMetadata)
      throws BadRequestException {
    validateFieldNames(fieldNames);

    Map<String, AssetInfo.Field> requiredFields = new HashMap<>();
    for (String fieldName : fieldNames) {
      AssetInfo.Field supplied = suppliedMetadata == null ? null : suppliedMetadata.get(fieldName);
      AssetInfo.Field.FieldBuilder field = AssetInfo.Field.builder();
      if (supplied != null) {
        field.choices(supplied.getChoices()).optional(supplied.isOptional());
      }
      field.description(
          supplied != null && StringHelper.isNotEmpty(supplied.getDescription())
              ? supplied.getDescription()
              : StringHelper.humanizeSnakeCase(fieldName));
      requiredFields.put(fieldName, field.build());
    }

    Sep31Info.Fields fields = new Sep31Info.Fields();
    fields.setTransaction(requiredFields);
    return fields;
  }
}
