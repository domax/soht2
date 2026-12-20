/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

/**
 * Per-connection baseline for live transfer change signals.
 *
 * <p>The baseline holds the byte counters sampled at the previous signal, their displayed forms
 * (see {@link ByteSizeFormat}), and the monotonic time that signal was queued. Transports never
 * touch this state: it is initialized when the connection opens and then sampled only by the
 * transfer sampler. Methods are synchronized to publish the state safely between those threads.
 */
final class TransferNotificationState {

  private boolean initialized;
  private long bytesRead;
  private long bytesWritten;
  private String formattedRead = "";
  private String formattedWritten = "";
  private long signaledAtNanos;

  /**
   * Initializes the baseline when the connection's opening signal is queued; this also starts the
   * first cooldown.
   *
   * @param bytesRead the bytes read at opening
   * @param bytesWritten the bytes written at opening
   * @param nowNanos the current monotonic time, as of {@link System#nanoTime()}
   */
  synchronized void initialize(long bytesRead, long bytesWritten, long nowNanos) {
    advance(
        bytesRead,
        bytesWritten,
        ByteSizeFormat.format(bytesRead),
        ByteSizeFormat.format(bytesWritten),
        nowNanos);
    initialized = true;
  }

  /**
   * Decides whether a sampled counter pair must be signaled. A signal is due when the state is
   * initialized, at least {@code intervalNanos} elapsed since the previous signal, and either
   * displayed counter differs from the baseline. Only a due signal advances the baseline (to
   * exactly the sampled pair) and restarts the cooldown.
   *
   * @param bytesRead the sampled bytes read
   * @param bytesWritten the sampled bytes written
   * @param nowNanos the current monotonic time, as of {@link System#nanoTime()}
   * @param intervalNanos the minimum interval between signals, in nanoseconds
   * @return {@code true} if a transfer signal must be queued
   */
  synchronized boolean sample(
      long bytesRead, long bytesWritten, long nowNanos, long intervalNanos) {
    if (!initialized || nowNanos - signaledAtNanos < intervalNanos) return false;
    if (bytesRead == this.bytesRead && bytesWritten == this.bytesWritten) return false;
    final String read = ByteSizeFormat.format(bytesRead);
    final String written = ByteSizeFormat.format(bytesWritten);
    if (read.equals(formattedRead) && written.equals(formattedWritten)) return false;
    advance(bytesRead, bytesWritten, read, written, nowNanos);
    return true;
  }

  private void advance(
      long bytesRead, long bytesWritten, String read, String written, long nowNanos) {
    this.bytesRead = bytesRead;
    this.bytesWritten = bytesWritten;
    this.formattedRead = read;
    this.formattedWritten = written;
    this.signaledAtNanos = nowNanos;
  }
}
