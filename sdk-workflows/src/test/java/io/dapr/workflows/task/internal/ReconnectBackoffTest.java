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

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReconnectBackoffTest {

  // The report retry budget: how long a report may have been failing before a drop.
  private static final long BUDGET_MILLIS = 60_000;

  private final AtomicLong now = new AtomicLong();

  /** A stream that opens, stays open for the given time, and is then dropped by the worker. */
  private long dropAfter(ReconnectBackoff backoff, long seconds) {
    backoff.streamOpened();
    now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    backoff.streamEnded(true);
    return backoff.nextDelayMillis();
  }

  @Test
  void delayDoublesFromOneSecondToAThirtySecondCap() {
    ReconnectBackoff backoff = new ReconnectBackoff(now::get, () -> 1.0, BUDGET_MILLIS);

    long[] expected = {1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000};
    for (long delay : expected) {
      assertEquals(delay, dropAfter(backoff, 2));
    }
  }

  @Test
  void delayDoublesUpToTheCapItIsGiven() {
    ReconnectBackoff backoff = new ReconnectBackoff(now::get, () -> 1.0, 0, 5_000);

    long[] expected = {1000, 2000, 4000, 5000, 5000};
    for (long delay : expected) {
      assertEquals(delay, dropAfter(backoff, 2));
    }
  }

  @Test
  void jitterKeepsTheDelayBetweenHalfAndAllOfItsStep() {
    ReconnectBackoff lowest = new ReconnectBackoff(now::get, () -> 0.0, BUDGET_MILLIS);
    assertEquals(500, dropAfter(lowest, 2));
    assertEquals(1000, dropAfter(lowest, 2));

    ReconnectBackoff real = new ReconnectBackoff(BUDGET_MILLIS);
    for (int i = 0; i < 100; i++) {
      long delay = real.nextDelayMillis();
      assertTrue(delay >= 500 && delay <= 30000, "delay out of range: " + delay);
    }
  }

  @Test
  void delayStartsOverOnceAStreamStayedOpenAMinute() {
    ReconnectBackoff backoff = new ReconnectBackoff(now::get, () -> 1.0, BUDGET_MILLIS);
    assertEquals(1000, dropAfter(backoff, 2));
    assertEquals(2000, dropAfter(backoff, 59));
    assertEquals(4000, dropAfter(backoff, 2));

    // Open for 2 minutes, of which the last could have been a report failing: a healthy minute.
    assertEquals(1000, dropAfter(backoff, 120), "a stream that held for a minute ends the run of drops");
    assertEquals(2000, dropAfter(backoff, 2));
  }

  @Test
  void dropAfterAReportFailedForTheWholeRetryBudgetDoesNotStartOver() {
    // A report retried for its whole 60 second budget keeps the stream open for a minute, but the
    // stream was failing all that time. Counting it as healthy would keep the delay at its start.
    ReconnectBackoff backoff = new ReconnectBackoff(now::get, () -> 1.0, BUDGET_MILLIS);

    long[] expected = {1000, 2000, 4000, 8000, 16000, 30000};
    for (long delay : expected) {
      assertEquals(delay, dropAfter(backoff, 61));
    }
  }

  @Test
  void countsEveryDropInARowPastTheCapOfTheDelay() {
    ReconnectBackoff backoff = new ReconnectBackoff(now::get, () -> 1.0, BUDGET_MILLIS);

    for (int i = 1; i <= 8; i++) {
      dropAfter(backoff, 2);
      assertEquals(i, backoff.consecutiveDrops());
    }
    assertEquals(30000, dropAfter(backoff, 2));
  }

  @Test
  void streamThatHeldAMinuteResetsTheDelayHoweverItEnded() {
    ReconnectBackoff backoff = new ReconnectBackoff(now::get, () -> 1.0, BUDGET_MILLIS);
    assertEquals(1000, dropAfter(backoff, 2));
    assertEquals(2000, dropAfter(backoff, 2));

    // A stream that ran for two minutes and was closed by the sidecar, not dropped by the worker.
    backoff.streamOpened();
    now.addAndGet(TimeUnit.MINUTES.toNanos(2));
    backoff.streamEnded(false);

    assertEquals(1000, dropAfter(backoff, 2));
  }
}
