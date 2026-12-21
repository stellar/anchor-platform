package org.stellar.anchor.platform.data;

import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.Transient;
import jakarta.persistence.Tuple;
import jakarta.persistence.TupleElement;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Rebuilds the transactions of a SEP-24 or SEP-6 list from the {@link Tuple}s the list queries
 * select. The queries leave out {@code stellarTransactions}, the recorded Stellar payments (up to
 * about 0.85 MB per row), which no list answer returns; a transaction built here has {@code null}
 * for it. The transactions are detached objects: they are only converted to the answer, never saved
 * or lazily loaded from.
 */
final class TransactionListRows {
  private TransactionListRows() {}

  /**
   * Maps each tuple onto a new transaction, setting the field named by each tuple alias.
   *
   * @param rows the tuples; every alias must be the name of a persistent field of the transaction
   * @param factory creates an empty transaction
   */
  static <T extends JdbcSepTransaction> List<T> toTransactions(
      List<Tuple> rows, Supplier<T> factory) {
    List<T> transactions = new ArrayList<>(rows.size());
    if (rows.isEmpty()) {
      return transactions;
    }
    Map<String, Field> fields = persistentFields(factory.get().getClass());
    List<TupleElement<?>> elements = rows.get(0).getElements();
    Field[] targets = new Field[elements.size()];
    for (int i = 0; i < targets.length; i++) {
      String alias = elements.get(i).getAlias();
      targets[i] = fields.get(alias);
      if (targets[i] == null) {
        throw new IllegalStateException("not a persistent field of the transaction: " + alias);
      }
    }
    for (Tuple row : rows) {
      T transaction = factory.get();
      Object[] values = row.toArray();
      try {
        for (int i = 0; i < targets.length; i++) {
          targets[i].set(transaction, values[i]);
        }
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
      transactions.add(transaction);
    }
    return transactions;
  }

  /**
   * The names of the persistent fields of an entity: the non-static, non-transient fields of the
   * class and of its {@link MappedSuperclass}es.
   */
  static Set<String> persistentFieldNames(Class<?> type) {
    return persistentFields(type).keySet();
  }

  private static Map<String, Field> persistentFields(Class<?> type) {
    Map<String, Field> fields = new LinkedHashMap<>();
    for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
      for (Field field : c.getDeclaredFields()) {
        int modifiers = field.getModifiers();
        if (Modifier.isStatic(modifiers)
            || Modifier.isTransient(modifiers)
            || field.isAnnotationPresent(Transient.class)
            || field.isSynthetic()) {
          continue;
        }
        field.setAccessible(true);
        fields.putIfAbsent(field.getName(), field);
      }
    }
    return fields;
  }
}
