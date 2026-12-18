/*
 * Copyright 2026 The Dapr Authors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
limitations under the License.
*/

package io.dapr.workflows.task.internal;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * How long the worker waits before it opens a new work-item stream after dropping one itself.
 *
 * <p>The worker drops its stream when it cannot report a result, so that the sidecar runs the work
 * again. If the report fails the same way every time, each new stream would end in another drop.
 * The delay therefore doubles from about 1 second to a cap of 30 seconds, with jitter so many
 * workers do not reconnect together, and starts over once a stream has stayed healthy for a
 * minute. A stream the worker dropped was not healthy for the time a report was failing before the
 * drop, so that time does not count.</p>
 *
 * <p>Not thread-safe: used by the worker's single stream loop.</p>
 */
public final class ReconnectBackoff {
  static final long BASE_DELAY_MILLIS = 1_000;
  static final long MAX_DELAY_MILLIS = 30_000;
  static final long RESET_AFTER_NANOS = 60_000_000_000L;
  // 1s doubled five times passes the cap.
  private static final int MAX_DOUBLINGS = 5;

  private final LongSupplier nanoTime;
  private final DoubleSupplier random;
  private final long troubleBeforeDropNanos;
  // How far the delay has doubled; it stops where the delay reaches its cap.
  private int doublings;
  private int consecutiveDrops;
  private long streamOpenedAt;

  /**
   * Creates a backoff on the system clock.
   *
   * @param troubleBeforeDropMillis how long a report may have been failing before the worker
   *                                dropped its stream: the report retry budget
   */
  public ReconnectBackoff(long troubleBeforeDropMillis) {
    this(System::nanoTime, () -> ThreadLocalRandom.current().nextDouble(), troubleBeforeDropMillis);
  }

  ReconnectBackoff(LongSupplier nanoTime, DoubleSupplier random, long troubleBeforeDropMillis) {
    this.nanoTime = nanoTime;
    this.random = random;
    this.troubleBeforeDropNanos = TimeUnit.MILLISECONDS.toNanos(troubleBeforeDropMillis);
    this.streamOpenedAt = nanoTime.getAsLong();
  }

  /**
   * Notes that a new work-item stream is being opened.
   */
  public void streamOpened() {
    this.streamOpenedAt = this.nanoTime.getAsLong();
  }

  /**
   * Notes that the current stream ended. A stream that stayed healthy for a minute shows the
   * earlier trouble is over, so the delay starts from the beginning again.
   *
   * @param droppedByWorker whether the worker dropped the stream because a work item could not be
   *                        finished; the report retry budget before the drop does not count as
   *                        healthy
   */
  public void streamEnded(boolean droppedByWorker) {
    long healthyNanos = this.nanoTime.getAsLong() - this.streamOpenedAt;
    if (droppedByWorker) {
      healthyNanos -= this.troubleBeforeDropNanos;
    }
    if (healthyNanos >= RESET_AFTER_NANOS) {
      this.doublings = 0;
      this.consecutiveDrops = 0;
    }
  }

  /**
   * Returns how long to wait before reconnecting after the worker dropped its stream, and counts
   * the drop.
   *
   * @return the delay in milliseconds, between half of and the whole of the current step
   */
  public long nextDelayMillis() {
    long step = Math.min(MAX_DELAY_MILLIS, BASE_DELAY_MILLIS << this.doublings);
    if (this.doublings < MAX_DOUBLINGS) {
      this.doublings++;
    }
    this.consecutiveDrops++;
    return (long) (step * (0.5 + 0.5 * this.random.getAsDouble()));
  }

  /**
   * Returns how many drops in a row the next delay accounts for.
   *
   * @return the number of consecutive drops
   */
  public int consecutiveDrops() {
    return this.consecutiveDrops;
  }
}
