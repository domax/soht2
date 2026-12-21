/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Locale;
import java.util.function.Function;
import net.soht2.common.dto.Soht2Connection;
import org.jspecify.annotations.Nullable;

/**
 * Allowlisted fields of the active connections query. Each field knows its value type and how to
 * extract its value from a captured {@link Soht2Connection}.
 */
@SuppressWarnings("java:S115")
public enum ActiveSorting implements SortingField {
  id(FieldType.TEXT, c -> c.id() == null ? null : c.id().toString()),
  username(FieldType.TEXT, c -> c.user() == null ? null : c.user().username()),
  clientHost(FieldType.TEXT, Soht2Connection::clientHost),
  targetHost(FieldType.TEXT, Soht2Connection::targetHost),
  targetPort(FieldType.NUMBER, Soht2Connection::targetPort),
  openedAt(FieldType.DATE, Soht2Connection::openedAt),
  bytesRead(FieldType.NUMBER, Soht2Connection::bytesRead),
  bytesWritten(FieldType.NUMBER, Soht2Connection::bytesWritten),
  transport(FieldType.TEXT, Soht2Connection::transport);

  /** Value type of an active query field; it determines comparison and filter operators. */
  public enum FieldType {
    TEXT,
    NUMBER,
    DATE
  }

  private static final Comparator<String> TEXT_ORDER =
      Comparator.comparing((String s) -> s.toLowerCase(Locale.ROOT))
          .thenComparing(Comparator.naturalOrder());

  private final FieldType type;
  private final Function<Soht2Connection, @Nullable Object> getter;

  ActiveSorting(FieldType type, Function<Soht2Connection, @Nullable Object> getter) {
    this.type = type;
    this.getter = getter;
  }

  @Override
  public String field() {
    return name();
  }

  public FieldType type() {
    return type;
  }

  /** Returns the raw captured value of this field, or {@code null} when it is missing. */
  public @Nullable Object value(Soht2Connection connection) {
    return getter.apply(connection);
  }

  /** Returns the value of a text field, with a missing value represented as an empty string. */
  String text(Soht2Connection connection) {
    return value(connection) instanceof String s ? s : "";
  }

  /** Returns the value of a numeric field as a {@code long}, or {@code null} when missing. */
  @Nullable Long number(Soht2Connection connection) {
    return value(connection) instanceof Number n ? n.longValue() : null;
  }

  /** Returns the value of a date field, or {@code null} when missing. */
  @Nullable LocalDateTime date(Soht2Connection connection) {
    return value(connection) instanceof LocalDateTime d ? d : null;
  }

  /**
   * Builds a comparator for this field. Text is compared case-insensitively, numbers numerically,
   * and dates chronologically; missing values always sort last regardless of direction.
   *
   * @param direction the sort direction, ascending when {@code null}
   * @return a comparator over captured connections
   */
  public Comparator<Soht2Connection> comparator(@Nullable SortingDir direction) {
    return switch (type) {
      case TEXT -> Comparator.comparing(this::textOrNull, nullsLast(TEXT_ORDER, direction));
      case NUMBER ->
          Comparator.comparing(this::number, nullsLast(Comparator.<Long>naturalOrder(), direction));
      case DATE ->
          Comparator.comparing(
              this::date, nullsLast(Comparator.<LocalDateTime>naturalOrder(), direction));
    };
  }

  private @Nullable String textOrNull(Soht2Connection connection) {
    return value(connection) instanceof String s ? s : null;
  }

  private static <T> Comparator<@Nullable T> nullsLast(
      Comparator<T> comparator, @Nullable SortingDir direction) {
    return Comparator.nullsLast(direction == SortingDir.DESC ? comparator.reversed() : comparator);
  }

  /**
   * Finds a field by its wire name.
   *
   * @param name the wire name of the field
   * @return the field, or {@code null} when the name is not allowlisted
   */
  public static @Nullable ActiveSorting fromName(String name) {
    for (ActiveSorting f : values()) if (f.name().equals(name)) return f;
    return null;
  }
}
