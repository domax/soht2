/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.config.Soht2ServerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@SuppressWarnings("java:S2925")
class Soht2HistoryWriterTest {

  Soht2ServerConfig config;
  Soht2HistoryService historyService;
  Soht2HistoryWriter writer;

  @BeforeEach
  void beforeEach() {
    config = new Soht2ServerConfig();
    config.setDefaultAdminPassword("test");
    config.getHistory().setQueueCapacity(3);
    historyService = mock(Soht2HistoryService.class);
    writer = new Soht2HistoryWriter(config, historyService);
  }

  @AfterEach
  void afterEach() {
    writer.shutdown();
  }

  @Test
  void enqueue_recordIsEventuallyPersisted() {
    val soht2 = testConnection();
    writer.init();
    writer.enqueue(soht2);
    verify(historyService, timeout(2000)).addHistory(soht2);
  }

  @Test
  void enqueue_overflow_dropsWithWarningWithoutBlocking() {
    val appender = attachAppender();
    try {
      writer.enqueue(testConnection());
      writer.enqueue(testConnection());
      writer.enqueue(testConnection());
      // the queue is full: the next record must be dropped quickly, not block the caller
      val start = System.nanoTime();
      writer.enqueue(testConnection());
      val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

      assertThat(elapsedMs).isLessThan(500);
      assertThat(writer.droppedCount()).isEqualTo(1);
      verify(historyService, never()).addHistory(any());
      assertThat(appender.list)
          .anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains("dropping history record");
          });
    } finally {
      detachAppender(appender);
    }
  }

  @Test
  void shutdown_persistsQueuedRecordsBeforeStopping() {
    val first = testConnection();
    val second = testConnection();
    writer.enqueue(first);
    writer.enqueue(second);

    writer.shutdown();

    verify(historyService, timeout(2000)).addHistory(first);
    verify(historyService, timeout(2000)).addHistory(second);
    assertThat(writer.droppedCount()).isZero();
  }

  @Test
  void shutdown_drainTimeout_dropsRemainingWithWarning() {
    config.getHistory().setDrainTimeout(Duration.ofMillis(100));
    doAnswer(
            invocation -> {
              Thread.sleep(300);
              return null;
            })
        .when(historyService)
        .addHistory(any());
    writer = new Soht2HistoryWriter(config, historyService);
    val appender = attachAppender();
    try {
      writer.enqueue(testConnection());
      writer.enqueue(testConnection());
      writer.enqueue(testConnection());

      writer.shutdown();

      // only the record being persisted when the drain timeout elapsed survives
      verify(historyService, timeout(2000)).addHistory(any());
      assertThat(writer.droppedCount()).isEqualTo(2);
      assertThat(appender.list)
          .anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains("drain timeout");
          });
    } finally {
      detachAppender(appender);
    }
  }

  static Soht2Connection testConnection() {
    return Soht2Connection.builder()
        .id(UUID.randomUUID())
        .user(Soht2User.builder().username("system").build())
        .clientHost("127.0.0.1")
        .targetHost("localhost")
        .targetPort(12345)
        .build();
  }

  private ListAppender<ILoggingEvent> attachAppender() {
    val appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger().addAppender(appender);
    return appender;
  }

  private void detachAppender(ListAppender<ILoggingEvent> appender) {
    logger().detachAppender(appender);
    appender.stop();
  }

  private Logger logger() {
    return (Logger) LoggerFactory.getLogger(Soht2HistoryWriter.class);
  }
}
