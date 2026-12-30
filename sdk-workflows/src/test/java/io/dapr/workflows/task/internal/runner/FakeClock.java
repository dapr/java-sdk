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

package io.dapr.workflows.task.internal.runner;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A clock for a {@link DurableRunner} that moves only when the runner waits or a test moves it,
 * so a test can go through a whole retry budget without waiting for it. It also takes the jitter
 * out of the waits, which are then exactly 0.5, 1, 2, 4 and 5 seconds.
 */
final class FakeClock {

  /**
   * The attempts a report gets in the default 60 second budget when each attempt fails at once.
   * The waits are 0.5, 1, 2 and 4 seconds, then 5 seconds each: the 15th attempt starts at 57.5
   * seconds, and another 5 second wait would end past the budget.
   */
  static final int ATTEMPTS_IN_BUDGET = 15;

  private final AtomicLong nanos = new AtomicLong();

  <T extends DurableRunner> T install(T runner) {
    runner.nanoTime = nanos::get;
    runner.sleeper = this::advanceMillis;
    runner.random = () -> 0.5;
    return runner;
  }

  void advanceMillis(long millis) {
    nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
  }

  long millis() {
    return TimeUnit.NANOSECONDS.toMillis(nanos.get());
  }
}
