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
 * How long the worker waits before it opens a new work-item stream after one ended in trouble.
 *
 * <p>The worker drops its stream when it cannot report a result, so that the sidecar runs the work
 * again. If the report fails the same way every time, each new stream would end in another drop.
 * A sidecar that is starting, stopping or overloaded can likewise end each stream as soon as it
 * opens. The delay therefore doubles from about 1 second to a cap, with jitter so many workers do
 * not reconnect together, and starts over once a stream has stayed healthy for a minute. A stream
 * the worker dropped was not healthy for the time a report was failing before the drop, so that
 * time does not count.</p>
 *
 * <p>Not thread-safe: used by the worker's single stream loop.</p>
 */
public final class ReconnectBackoff {
  static final long BASE_DELAY_MILLIS = 1_000;
  /** The cap of the delay unless another is given. */
  public static final long MAX_DELAY_MILLIS = 30_000;
  static final long RESET_AFTER_NANOS = 60_000_000_000L;

  private final LongSupplier nanoTime;
  private final DoubleSupplier random;
  private final long troubleBeforeDropNanos;
  private final long maxDelayMillis;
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
    this(troubleBeforeDropMillis, MAX_DELAY_MILLIS);
  }

  /**
   * Creates a backoff on the system clock.
   *
   * @param troubleBeforeDropMillis how long a report may have been failing before the worker
   *                                dropped its stream: the report retry budget
   * @param maxDelayMillis          the cap of the delay
   */
  public ReconnectBackoff(long troubleBeforeDropMillis, long maxDelayMillis) {
    this(System::nanoTime, () -> ThreadLocalRandom.current().nextDouble(), troubleBeforeDropMillis, maxDelayMillis);
  }

  /**
   * Creates a backoff on the given clock and source of jitter.
   *
   * @param nanoTime                the clock, in nanoseconds
   * @param random                  values from 0 to 1 that set where each delay falls in its step
   * @param troubleBeforeDropMillis how long a report may have been failing before the worker
   *                                dropped its stream: the report retry budget
   */
  public ReconnectBackoff(LongSupplier nanoTime, DoubleSupplier random, long troubleBeforeDropMillis) {
    this(nanoTime, random, troubleBeforeDropMillis, MAX_DELAY_MILLIS);
  }

  ReconnectBackoff(LongSupplier nanoTime, DoubleSupplier random, long troubleBeforeDropMillis, long maxDelayMillis) {
    this.nanoTime = nanoTime;
    this.random = random;
    this.troubleBeforeDropNanos = TimeUnit.MILLISECONDS.toNanos(troubleBeforeDropMillis);
    this.maxDelayMillis = maxDelayMillis;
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
   * Returns how long to wait before reconnecting after a stream that ended in trouble, and counts
   * it.
   *
   * @return the delay in milliseconds, between half of and the whole of the current step
   */
  public long nextDelayMillis() {
    long step = Math.min(this.maxDelayMillis, BASE_DELAY_MILLIS << this.doublings);
    if (step < this.maxDelayMillis) {
      this.doublings++;
    }
    this.consecutiveDrops++;
    return (long) (step * (0.5 + 0.5 * this.random.getAsDouble()));
  }

  /**
   * Returns how many streams in a row ended in trouble, the one the last delay was for included.
   *
   * @return the number of consecutive streams that ended in trouble
   */
  public int consecutiveDrops() {
    return this.consecutiveDrops;
  }
}
