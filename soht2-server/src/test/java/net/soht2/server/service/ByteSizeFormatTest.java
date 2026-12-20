/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Expected values were produced by {@code formatBytes()} in {@code soht2-ui/src/api/functions.ts}.
 */
class ByteSizeFormatTest {

  @ParameterizedTest
  @CsvSource({
    "-10, 0 Bytes",
    "0, 0 Bytes",
    "1, 1 Bytes",
    "1023, 1023 Bytes",
    "1024, 1 KiB",
    "1029, 1 KiB",
    "1030, 1.01 KiB",
    "1152, 1.13 KiB",
    "10485, 10.24 KiB",
    "10486, 10.24 KiB",
    "1048570, 1023.99 KiB",
    "1048575, 1024 KiB",
    "1048576, 1 MiB",
    "1053818, 1 MiB",
    "1053819, 1.01 MiB",
    "5368709, 5.12 MiB",
    "5373952, 5.13 MiB",
    "1073741823, 1024 MiB",
    "1073741824, 1 GiB",
    "1079110533, 1 GiB",
    "1079110534, 1.01 GiB",
    "1099511627775, 1024 GiB",
    "1099511627776, 1 TiB",
    "1105009185914, 1 TiB",
    "1105009185915, 1.01 TiB",
    "1125899906842623, 1 PiB",
    "1125899906842624, 1 PiB",
    "9007199254740991, 8 PiB",
    "9007199254740992, 8 PiB",
    "9007199254740993, 8 PiB",
    "1152921504606846975, 1 EiB",
    "1152921504606846976, 1 EiB",
    "9223372036854775807, 8 EiB",
  })
  void format_matchesUiFormatter(long bytes, String expected) {
    assertThat(ByteSizeFormat.format(bytes)).isEqualTo(expected);
  }

  @Test
  void format_isLocaleIndependent() {
    final Locale previous = Locale.getDefault();
    try {
      Locale.setDefault(Locale.GERMANY);
      assertThat(ByteSizeFormat.format(1152)).isEqualTo("1.13 KiB");
    } finally {
      Locale.setDefault(previous);
    }
  }
}
