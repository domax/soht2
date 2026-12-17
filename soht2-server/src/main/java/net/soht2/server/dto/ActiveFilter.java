/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import static java.time.temporal.ChronoUnit.MINUTES;
import static net.soht2.server.service.ExceptionHelper.badRequest;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import org.jspecify.annotations.Nullable;

/**
 * A single validated filter criterion of the active connections query. Values are parsed according
 * to the field type: text values are trimmed, numeric values are exact decimals, and date values
 * are timezone-less local date-times truncated to minutes.
 *
 * @param field the filtered field
 * @param operator the filter operator, compatible with the field type
 * @param values the typed filter values; empty for operators without a value
 */
public record ActiveFilter(ActiveSorting field, ActiveFilterOperator operator, List<Object> values)
    implements Predicate<Soht2Connection> {

  static final int MAX_VALUES = 1000;

  /**
   * Parses and validates a filter criterion from raw request values.
   *
   * @param fieldName the wire name of the filtered field
   * @param operatorName the wire name of the operator
   * @param rawValues the raw filter values, possibly {@code null}
   * @return the validated filter
   * @throws org.springframework.web.server.ResponseStatusException with HTTP 400 when invalid
   */
  @SuppressWarnings({"java:S6916", "java:S3776"}) // complexity is unavoidable due to the many combinations of field/operator/value
  public static ActiveFilter fromRequest(
      @Nullable String fieldName, @Nullable String operatorName, @Nullable List<String> rawValues) {
    if (fieldName == null || fieldName.isBlank())
      throw badRequest("Parameter filterField is required for a filter");
    if (operatorName == null || operatorName.isBlank())
      throw badRequest("Parameter filterOperator is required for a filter");
    val field = ActiveSorting.fromName(fieldName);
    if (field == null) throw badRequest("Unsupported filter field: " + fieldName);
    val operator = ActiveFilterOperator.fromWireName(operatorName);
    if (operator == null || !operator.supports(field.type()))
      throw badRequest("Unsupported filter operator for " + fieldName + ": " + operatorName);

    val raw = rawValues == null ? List.<String>of() : rawValues;
    val msg = "Filter operator " + operatorName;
    switch (operator.arity()) {
      case NONE -> {
        if (!raw.isEmpty())
          throw badRequest(msg + " does not accept a value");
      }
      case ONE -> {
        if (raw.size() != 1)
          throw badRequest(msg + " requires exactly one value");
      }
      case MANY -> {
        if (raw.isEmpty())
          throw badRequest(msg + " requires at least one value");
        if (raw.size() > MAX_VALUES)
          throw badRequest(msg + " accepts at most " + MAX_VALUES);
      }
    }
    return new ActiveFilter(field, operator, raw.stream().map(v -> parse(field, v)).toList());
  }

  private static Object parse(ActiveSorting field, @Nullable String raw) {
    val value = raw == null ? "" : raw.trim();
    if (value.isEmpty()) throw badRequest("Filter value for " + field.name() + " is empty");
    return switch (field.type()) {
      case TEXT -> value.toLowerCase(Locale.ROOT);
      case NUMBER -> {
        try {
          yield new BigDecimal(value);
        } catch (NumberFormatException e) {
          throw badRequest("Invalid numeric filter value for " + field.name() + ": " + value);
        }
      }
      case DATE -> {
        try {
          yield LocalDateTime.parse(value).truncatedTo(MINUTES);
        } catch (DateTimeParseException e) {
          throw badRequest("Invalid date-time filter value for " + field.name() + ": " + value);
        }
      }
    };
  }

  @Override
  public boolean test(Soht2Connection connection) {
    return switch (field.type()) {
      case TEXT -> testText(field.text(connection).toLowerCase(Locale.ROOT));
      case NUMBER -> testNumber(field.number(connection));
      case DATE -> testDate(field.date(connection));
    };
  }

  private String first() {
    return (String) values.getFirst();
  }

  private boolean testText(String value) {
    return switch (operator) {
      case CONTAINS -> value.contains(first());
      case DOES_NOT_CONTAIN -> !value.contains(first());
      case EQUALS -> value.equals(first());
      case DOES_NOT_EQUAL -> !value.equals(first());
      case STARTS_WITH -> value.startsWith(first());
      case ENDS_WITH -> value.endsWith(first());
      case IS_EMPTY -> value.isEmpty();
      case IS_NOT_EMPTY -> !value.isEmpty();
      case IS_ANY_OF -> values.contains(value);
      default -> throw unsupported();
    };
  }

  @SuppressWarnings("DuplicatedCode")
  private boolean testNumber(@Nullable Long raw) {
    if (operator == ActiveFilterOperator.IS_EMPTY) return raw == null;
    if (operator == ActiveFilterOperator.IS_NOT_EMPTY) return raw != null;
    if (raw == null) return operator == ActiveFilterOperator.NE;
    val value = BigDecimal.valueOf(raw);
    if (operator == ActiveFilterOperator.IS_ANY_OF)
      return values.stream().anyMatch(v -> value.compareTo((BigDecimal) v) == 0);
    val cmp = value.compareTo((BigDecimal) values.getFirst());
    return switch (operator) {
      case EQ -> cmp == 0;
      case NE -> cmp != 0;
      case GT -> cmp > 0;
      case GE -> cmp >= 0;
      case LT -> cmp < 0;
      case LE -> cmp <= 0;
      default -> throw unsupported();
    };
  }

  @SuppressWarnings("DuplicatedCode")
  private boolean testDate(@Nullable LocalDateTime raw) {
    if (operator == ActiveFilterOperator.IS_EMPTY) return raw == null;
    if (operator == ActiveFilterOperator.IS_NOT_EMPTY) return raw != null;
    if (raw == null) return false;
    val cmp = raw.truncatedTo(MINUTES).compareTo((LocalDateTime) values.getFirst());
    return switch (operator) {
      case IS -> cmp == 0;
      case NOT -> cmp != 0;
      case AFTER -> cmp > 0;
      case ON_OR_AFTER -> cmp >= 0;
      case BEFORE -> cmp < 0;
      case ON_OR_BEFORE -> cmp <= 0;
      default -> throw unsupported();
    };
  }

  private IllegalStateException unsupported() {
    return new IllegalStateException("Unsupported operator " + operator + " for " + field);
  }
}
