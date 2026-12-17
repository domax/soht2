/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static net.soht2.server.dto.ActiveSorting.FieldType.DATE;
import static net.soht2.server.dto.ActiveSorting.FieldType.NUMBER;
import static net.soht2.server.dto.ActiveSorting.FieldType.TEXT;

import java.util.Set;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.soht2.server.dto.ActiveSorting.FieldType;
import org.jspecify.annotations.Nullable;

/**
 * Allowlisted filter operators of the active connections query. Wire names mirror the operators of
 * the UI data grid columns.
 */
@Accessors(fluent = true)
public enum ActiveFilterOperator {
  CONTAINS("contains", Arity.ONE, TEXT),
  DOES_NOT_CONTAIN("doesNotContain", Arity.ONE, TEXT),
  EQUALS("equals", Arity.ONE, TEXT),
  DOES_NOT_EQUAL("doesNotEqual", Arity.ONE, TEXT),
  STARTS_WITH("startsWith", Arity.ONE, TEXT),
  ENDS_WITH("endsWith", Arity.ONE, TEXT),
  EQ("=", Arity.ONE, NUMBER),
  NE("!=", Arity.ONE, NUMBER),
  GT(">", Arity.ONE, NUMBER),
  GE(">=", Arity.ONE, NUMBER),
  LT("<", Arity.ONE, NUMBER),
  LE("<=", Arity.ONE, NUMBER),
  IS("is", Arity.ONE, DATE),
  NOT("not", Arity.ONE, DATE),
  AFTER("after", Arity.ONE, DATE),
  ON_OR_AFTER("onOrAfter", Arity.ONE, DATE),
  BEFORE("before", Arity.ONE, DATE),
  ON_OR_BEFORE("onOrBefore", Arity.ONE, DATE),
  IS_EMPTY("isEmpty", Arity.NONE, TEXT, NUMBER, DATE),
  IS_NOT_EMPTY("isNotEmpty", Arity.NONE, TEXT, NUMBER, DATE),
  IS_ANY_OF("isAnyOf", Arity.MANY, TEXT, NUMBER);

  /** The number of filter values an operator requires. */
  public enum Arity {
    NONE,
    ONE,
    MANY
  }

  @Getter private final String wireName;
  @Getter private final Arity arity;
  private final Set<FieldType> types;

  ActiveFilterOperator(String wireName, Arity arity, FieldType... types) {
    this.wireName = wireName;
    this.arity = arity;
    this.types = Set.of(types);
  }

  public boolean supports(FieldType type) {
    return types.contains(type);
  }

  /**
   * Finds an operator by its wire name.
   *
   * @param wireName the wire name of the operator
   * @return the operator, or {@code null} when the name is not allowlisted
   */
  public static @Nullable ActiveFilterOperator fromWireName(String wireName) {
    for (ActiveFilterOperator op : values()) if (op.wireName.equals(wireName)) return op;
    return null;
  }
}
