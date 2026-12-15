/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.server.service;

import io.vavr.control.Try;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.server.config.Soht2ServerConfig;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Persists connection history records off the connection close path.
 *
 * <p>Records are offered to a bounded queue and written by a single dedicated writer thread, so a
 * slow or unavailable database never blocks connection close. History is best-effort: when the
 * queue is full or the writer is shutting down, records are dropped with a warning instead of
 * blocking the caller.
 */
@Slf4j
@Component
public class Soht2HistoryWriter {

  /** The maximum time the close path waits for space in the queue. */
  static final long OFFER_TIMEOUT_MS = 5;

  private static final long IDLE_POLL_MS = 100;
  private static final long JOIN_TIMEOUT_MS = 1000;

  private final Soht2ServerConfig soht2ServerConfig;
  private final Soht2HistoryService soht2HistoryService;

  private final BlockingQueue<Soht2Connection> queue;
  private final AtomicLong droppedCount = new AtomicLong();
  private volatile boolean accepting = true;
  private @Nullable Thread writerThread;

  public Soht2HistoryWriter(
      Soht2ServerConfig soht2ServerConfig, Soht2HistoryService soht2HistoryService) {
    this.soht2ServerConfig = soht2ServerConfig;
    this.soht2HistoryService = soht2HistoryService;
    this.queue = new ArrayBlockingQueue<>(soht2ServerConfig.getHistory().getQueueCapacity());
  }

  @PostConstruct
  void init() {
    writerThread = new Thread(this::run, "soht2-history-writer");
    writerThread.setDaemon(true);
    writerThread.start();
  }

  /**
   * Enqueues a history record for asynchronous persistence. Never blocks the caller for longer than
   * the bounded offer timeout; drops the record with a warning when the queue is full or the writer
   * is shutting down.
   *
   * @param soht2 the connection details to persist
   */
  public void enqueue(Soht2Connection soht2) {
    if (!accepting) {
      drop(soht2, "the writer is shutting down");
      return;
    }
    try {
      if (!queue.offer(soht2, OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        drop(soht2, "the queue is full");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      drop(soht2, "the enqueue was interrupted");
    }
  }

  private void run() {
    while (true) {
      try {
        val soht2 = queue.poll(IDLE_POLL_MS, TimeUnit.MILLISECONDS);
        if (soht2 != null) persist(soht2);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException e) {
        // history is best-effort: never let a failure kill the writer thread
        log.error("run: unexpected failure - {}", e.toString());
      }
    }
  }

  private void persist(Soht2Connection soht2) {
    Try.run(() -> soht2HistoryService.addHistory(soht2))
        .onFailure(e -> log.error("persist: id={} - {}", soht2.id(), e.toString()));
  }

  private void drop(Soht2Connection soht2, String reason) {
    droppedCount.incrementAndGet();
    log.warn("enqueue: dropping history record: id={}, reason={}", soht2.id(), reason);
  }

  @PreDestroy
  void shutdown() {
    accepting = false;
    val deadline = System.nanoTime() + soht2ServerConfig.getHistory().getDrainTimeout().toNanos();
    try {
      while (!queue.isEmpty() && System.nanoTime() < deadline) {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        val pollMs = (int) Math.max(1, Math.min(IDLE_POLL_MS, remainingMs));
        val soht2 = queue.poll(pollMs, TimeUnit.MILLISECONDS);
        if (soht2 != null) persist(soht2);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    var leftover = 0L;
    while (queue.poll() != null) leftover++;
    if (leftover > 0) {
      droppedCount.addAndGet(leftover);
      log.warn("shutdown: dropped {} history record(s) left after the drain timeout", leftover);
    }
    stopWriterThread();
  }

  private void stopWriterThread() {
    val thread = writerThread;
    if (thread == null) return;
    thread.interrupt();
    try {
      thread.join(JOIN_TIMEOUT_MS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** The number of records dropped because the queue was full or the drain timed out. */
  long droppedCount() {
    return droppedCount.get();
  }
}
