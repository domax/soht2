/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static net.soht2.server.service.Soht2Service.getOwnerUsername;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.server.config.Soht2ServerConfig;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Periodically samples the byte counters of active connections and queues a connection change
 * signal when a displayed counter changed since that connection's previous signal.
 *
 * <p>Sampling runs on its own daemon thread with a fixed delay equal to {@code
 * soht2.server.live-transfer-update-interval}, so passes never overlap and never share a thread
 * with tunnel I/O or other scheduled tasks. It only reads the atomic counters and never takes
 * target read/write locks; signals are queued through {@link ConnectionChangeNotifier}, which never
 * sends on the caller's thread.
 */
@Slf4j
@Component
public class TransferChangeSampler implements InitializingBean, DisposableBean {

  private final Soht2Service soht2Service;
  private final ConnectionChangeNotifier connectionChangeNotifier;
  private final long intervalNanos;
  private final ScheduledExecutorService executor =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("soht2-transfer-sampler").daemon().factory());

  public TransferChangeSampler(
      Soht2Service soht2Service,
      ConnectionChangeNotifier connectionChangeNotifier,
      Soht2ServerConfig soht2ServerConfig) {
    this.soht2Service = soht2Service;
    this.connectionChangeNotifier = connectionChangeNotifier;
    this.intervalNanos = soht2ServerConfig.getLiveTransferUpdateInterval().toNanos();
  }

  @Override
  public void afterPropertiesSet() {
    executor.scheduleWithFixedDelay(
        this::samplePass, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
  }

  @Override
  public void destroy() {
    executor.shutdownNow();
  }

  void samplePass() {
    try {
      sample(System.nanoTime());
    } catch (RuntimeException e) {
      // an exception escaping a scheduled task would cancel all later passes
      log.warn("samplePass: {}", e.toString());
    }
  }

  void sample(long nowNanos) {
    for (val connection : soht2Service.activeConnections()) sample(connection, nowNanos);
  }

  boolean sample(ServerConnection connection, long nowNanos) {
    if (!connection.isOpened()
        || !connection
            .transferNotification()
            .sample(connection.bytesRead(), connection.bytesWritten(), nowNanos, intervalNanos))
      return false;
    connectionChangeNotifier.notifyConnectionsChanged(getOwnerUsername(connection.soht2()));
    return true;
  }
}
