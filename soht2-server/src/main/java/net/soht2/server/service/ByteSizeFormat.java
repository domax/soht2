/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import lombok.val;

/**
 * Formats byte counters exactly like the UI's {@code formatBytes()} with its default two decimal
 * places, so the server can tell when a displayed value changes.
 *
 * <p>The counter is converted to a double like a JavaScript number, the unit is chosen with a
 * base-1024 logarithm, the scaled value is rounded half-up from its exact binary value like {@code
 * Number.prototype.toFixed(2)}, and trailing zeros are removed like {@code parseFloat}.
 */
final class ByteSizeFormat {

  private static final String[] SIZES = {
    "Bytes", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB", "ZiB", "YiB"
  };
  private static final double LOG_K = StrictMath.log(1024);

  private ByteSizeFormat() {}

  static String format(long bytes) {
    if (bytes <= 0) return "0 " + SIZES[0];

    val i = (int) Math.floor(StrictMath.log((double) bytes) / LOG_K);
    val number =
        new BigDecimal((double) bytes / StrictMath.pow(1024, i))
            .setScale(2, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString();
    return number + " " + SIZES[i];
  }
}
