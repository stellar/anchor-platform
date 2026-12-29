package org.stellar.anchor.api.rpc.method;

import com.google.gson.annotations.SerializedName;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.SuperBuilder;
import org.stellar.anchor.api.asset.AssetInfo;
import org.stellar.anchor.api.rpc.method.features.SupportsUserActionRequiredBy;

@Data
@SuperBuilder
@AllArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class RequestTransactionInfoUpdateRequest extends RpcMethodParamsRequest
    implements SupportsUserActionRequiredBy {
  /** The names of the transaction fields the wallet has to supply again. */
  @SerializedName("required_info_updates")
  List<String> requiredInfoUpdates;

  /**
   * Optional metadata for {@link #requiredInfoUpdates}, keyed by field name. Only SEP-31 uses it. A
   * field without a description gets one derived from its name.
   */
  @SerializedName("required_info_updates_fields")
  Map<String, AssetInfo.Field> requiredInfoUpdatesFields;

  @SerializedName("user_action_required_by")
  Instant userActionRequiredBy;
}
