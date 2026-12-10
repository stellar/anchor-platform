package db.migration;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Replaces U+0000 with U+FFFD in the SEP-31 {@code fields} and {@code required_info_updates}
 * columns (HackerOne #4287827).
 *
 * <p>Before V37 both columns were Gson text in {@code VARCHAR(255)}, so a NUL was stored as the six
 * characters {@code \u0000}. V37 casts them to {@code json}, which keeps the escape, but Hibernate
 * binds them as {@code jsonb}, which refuses it: such a row reads but can never be updated, and a
 * payment matched to it held the payment observer for good. Only these two columns went through a
 * text cast; every other JSON column has only ever been written through the {@code jsonb} binding.
 *
 * <p>The repair parses the JSON, because a text replace cannot tell a NUL escape from an escaped
 * backslash followed by {@code u0000}. A row whose tree holds no NUL is not written.
 */
public class V39__replace_nul_in_sep31_json_columns extends BaseJavaMigration {

  private static final List<String> COLUMNS = List.of("fields", "required_info_updates");

  /** The six characters of the JSON escape, used to find candidate rows. */
  private static final String NUL_ESCAPE = "\\u0000";

  private static final Gson GSON =
      new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

  @Override
  public void migrate(Context context) throws Exception {
    Connection connection = context.getConnection();
    for (String column : COLUMNS) {
      repairColumn(connection, column);
    }
  }

  private static void repairColumn(Connection connection, String column) throws Exception {
    List<String[]> updates = new ArrayList<>();
    String select =
        "SELECT id, "
            + column
            + "::text FROM sep31_transaction WHERE strpos("
            + column
            + "::text, ?) > 0";
    try (PreparedStatement statement = connection.prepareStatement(select)) {
      statement.setString(1, NUL_ESCAPE);
      try (ResultSet rs = statement.executeQuery()) {
        while (rs.next()) {
          JsonElement tree = JsonParser.parseString(rs.getString(2));
          JsonElement repaired = replaceNul(tree);
          if (!repaired.equals(tree)) {
            updates.add(new String[] {GSON.toJson(repaired), rs.getString(1)});
          }
        }
      }
    }

    String update = "UPDATE sep31_transaction SET " + column + " = ?::json WHERE id = ?";
    try (PreparedStatement statement = connection.prepareStatement(update)) {
      for (String[] row : updates) {
        statement.setString(1, row[0]);
        statement.setString(2, row[1]);
        statement.executeUpdate();
      }
    }
  }

  /** Returns a copy of the tree with U+0000 replaced by U+FFFD in every string and object key. */
  static JsonElement replaceNul(JsonElement element) {
    if (element.isJsonObject()) {
      JsonObject copy = new JsonObject();
      for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
        copy.add(replaceNul(entry.getKey()), replaceNul(entry.getValue()));
      }
      return copy;
    }
    if (element.isJsonArray()) {
      JsonArray copy = new JsonArray();
      for (JsonElement item : element.getAsJsonArray()) {
        copy.add(replaceNul(item));
      }
      return copy;
    }
    if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
      return new JsonPrimitive(replaceNul(element.getAsString()));
    }
    return element;
  }

  private static String replaceNul(String text) {
    return text.replace('\u0000', '�');
  }
}
