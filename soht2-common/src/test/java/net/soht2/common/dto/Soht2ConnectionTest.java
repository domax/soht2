/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.common.dto;

import static net.soht2.common.UTHelper.getJsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.Set;
import lombok.val;
import org.junit.jupiter.api.Test;

class Soht2ConnectionTest {

  @Test
  void serialization() {
    val timestamp = LocalDateTime.parse("2025-01-01T01:23:45");
    val object =
        Soht2Connection.builder()
            .targetHost("a")
            .targetPort(1)
            .clientHost("b")
            .user(
                Soht2User.builder()
                    .username("c")
                    .role("d")
                    .createdAt(timestamp)
                    .updatedAt(timestamp.plusDays(1))
                    .allowedTargets(Set.of("*:*"))
                    .build())
            .openedAt(timestamp.plusDays(2))
            .closedAt(timestamp.plusDays(3))
            .bytesRead(100L)
            .bytesWritten(200L)
            .transport("stream")
            .build();
    assertThat(object.id()).isNotNull();
    assertThat(object.targetHost()).isEqualTo("a");
    assertThat(object.targetPort()).isEqualTo(1);
    assertThat(object.clientHost()).isEqualTo("b");
    assertThat(object.user().username()).isEqualTo("c");
    assertThat(object.user().role()).isEqualTo("d");
    assertThat(object.user().createdAt()).isEqualTo(timestamp);
    assertThat(object.user().updatedAt()).isEqualTo(timestamp.plusDays(1));
    assertThat(object.user().allowedTargets()).containsExactly("*:*");
    assertThat(object.openedAt()).isEqualTo(timestamp.plusDays(2));
    assertThat(object.closedAt()).isEqualTo(timestamp.plusDays(3));
    assertThat(object.bytesRead()).isEqualTo(100L);
    assertThat(object.bytesWritten()).isEqualTo(200L);

    val jsonMapper = getJsonMapper();
    val json = jsonMapper.writeValueAsString(object);
    val deserialized = jsonMapper.readValue(json, Soht2Connection.class);

    assertThat(deserialized).isEqualTo(object);
  }

  @Test
  void transportSurvivesCopies() {
    val object =
        Soht2Connection.builder().transport(Soht2Protocol.TransportType.DUPLEX.wireName()).build();
    assertThat(object.transport()).isEqualTo("duplex");
    assertThat(object.withUser(Soht2User.builder().username("u").build()).transport())
        .isEqualTo("duplex");
    assertThat(object.withClosedAt(LocalDateTime.now()).transport()).isEqualTo("duplex");
    assertThat(object.withBytesExchanged(1L, 2L).transport()).isEqualTo("duplex");
    assertThat(object.withTransport("stream").transport()).isEqualTo("stream");
    assertThat(Soht2Connection.builder().build().transport()).isNull();
  }
}
