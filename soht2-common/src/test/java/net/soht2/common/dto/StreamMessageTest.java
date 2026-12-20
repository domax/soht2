/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.common.dto;

import static net.soht2.common.dto.Soht2Protocol.MSG_DATA;
import static net.soht2.common.dto.Soht2Protocol.MSG_DATA_COMPRESSED;
import static net.soht2.common.dto.Soht2Protocol.MSG_WINDOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.nio.ByteBuffer;
import lombok.val;
import net.soht2.common.dto.StreamMessage.StreamProtocolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@SuppressWarnings("java:S5778")
class StreamMessageTest {

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void data_roundTrip(boolean compressed) {
    val bytes = new byte[] {9, 1, 2, 3, 9};

    val decoded = StreamMessage.decode(StreamMessage.encodeData(compressed, bytes, 1, 3));

    assertThat(decoded.type()).isEqualTo(compressed ? MSG_DATA_COMPRESSED : MSG_DATA);
    assertThat(decoded.payloadBytes()).containsExactly(1, 2, 3);
  }

  @Test
  void data_emptyPayload() {
    val decoded = StreamMessage.decode(StreamMessage.encodeData(false, new byte[0], 0, 0));

    assertThat(decoded.type()).isEqualTo(MSG_DATA);
    assertThat(decoded.payload().remaining()).isZero();
  }

  @Test
  void window_roundTrip() {
    val decoded = StreamMessage.decode(StreamMessage.encodeWindow(1L << 40));

    assertThat(decoded.type()).isEqualTo(MSG_WINDOW);
    assertThat(decoded.window()).isEqualTo(1L << 40);
  }

  @Test
  void decode_unknownType() {
    assertThatExceptionOfType(StreamProtocolException.class)
        .isThrownBy(() -> StreamMessage.decode(ByteBuffer.wrap(new byte[] {7, 1})))
        .withMessageContaining("unknown");
  }

  @Test
  void decode_emptyMessage() {
    assertThatExceptionOfType(StreamProtocolException.class)
        .isThrownBy(() -> StreamMessage.decode(ByteBuffer.allocate(0)));
  }

  @Test
  void decode_shortWindow() {
    assertThatExceptionOfType(StreamProtocolException.class)
        .isThrownBy(() -> StreamMessage.decode(ByteBuffer.wrap(new byte[] {MSG_WINDOW, 0, 0, 1})))
        .withMessageContaining("window");
  }

  @Test
  void decode_negativeWindow() {
    val message = ByteBuffer.allocate(9).put(MSG_WINDOW).putLong(-1).flip();

    assertThatExceptionOfType(StreamProtocolException.class)
        .isThrownBy(() -> StreamMessage.decode(message));
  }
}
