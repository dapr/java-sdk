/*
 * Copyright 2021 The Dapr Authors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.dapr.it.testcontainers.actors.app;

import io.dapr.actors.ActorId;
import io.dapr.actors.runtime.AbstractActor;
import io.dapr.actors.runtime.ActorRuntimeContext;
import io.dapr.actors.runtime.Remindable;
import io.dapr.it.actors.MethodEntryTracker;
import io.dapr.utils.TypeRef;
import reactor.core.publisher.Mono;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

public abstract class MyActorBase<T> extends AbstractActor implements MyActor, Remindable<T> {
  private final String TIMER_CALLBACK_METHOD = "clock";

  public static final List<String> ACTIVE_ACTOR = new ArrayList<>();

  // Per actor id: turns of holdTurn in progress, the most seen at once, and how many finished.
  private static final ConcurrentHashMap<String, AtomicInteger[]> TURNS = new ConcurrentHashMap<>();

  // this tracks method entries and is used to validate turn-based concurrency.
  public final ArrayList<MethodEntryTracker> callLog = new ArrayList<>();

  private ActorReminderDataParam actorReminderDataParam =
          new ActorReminderDataParam("36", String.class.getSimpleName());

  // the object is rebuilt on reactivation, so this can't be set by startReminder
  private final Function<T, String> toStringFunc =
      t -> t instanceof byte[] b ? Base64.getEncoder().encodeToString(b) : Objects.toString(t);

  private final TypeRef<T> reminderStateRef;

  public MyActorBase(ActorRuntimeContext runtimeContext, ActorId id, TypeRef<T> reminderStateRef) {
    super(runtimeContext, id);

    this.reminderStateRef = reminderStateRef;
  }

  /**
   * Format to output date and time.
   */
  private static final DateFormat DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");

  @Override
  public String say(String something) {
    String reversedString = "";
    try {
      this.formatAndLog(true, "say");
      reversedString = new StringBuilder(something).reverse().toString();

      this.formatAndLog(false, "say");
    } catch(Exception e) {
      // We don't throw, but the proxy side will know it failed because it expects a reversed input
      System.out.println("Caught " + e);
    }

    return reversedString;
  }

  @Override
  public List<String> retrieveActiveActors() {
    return Collections.unmodifiableList(ACTIVE_ACTOR);
  }

  @Override
  public void setReminderData(ActorReminderDataParam param) {
    this.formatAndLog(true, "setReminderData");

    System.out.println("Setting reminder data with type hint: " + param.getTypeHint());
    this.actorReminderDataParam = param;
    this.formatAndLog(false, "setReminderData");
  }

  @Override
  public void startReminder(String name) throws Exception {
    this.formatAndLog(true, "startReminder");

    Object data = null;

    switch (this.actorReminderDataParam.getTypeHint()) {
      case "String":
        data = actorReminderDataParam.getData();
        break;
      case "Binary":
        data = actorReminderDataParam.getBinaryData();
        break;
      case "Object":
        data = actorReminderDataParam.asObject(TypeRef.get(MyObject.class));
        break;
      default:
        throw new Exception("Invalid type hint: " + this.actorReminderDataParam.getTypeHint());
    }

    try {
      super.registerReminder(
        name,
        data,
        Duration.ofSeconds(1),
        Duration.ofSeconds(2)).block();
    } catch(Exception e) {
      // We don't throw, but the proxy side will know it failed because the reminder won't fire later
      System.out.println("Caught " + e);
    }

    this.formatAndLog(false, "startReminder");
  }

  @Override
  public void stopReminder(String name) {
    this.formatAndLog(true, "stopReminder");
    System.out.println("Enter stopReminder");
    super.unregisterReminder(name).block();
    this.formatAndLog(false, "stopReminder");
  }

  @Override
  public void startTimer(String name) {
    this.formatAndLog(true, "startTimer");
    System.out.println("Enter startTimer with timer name " + name);
    try {
      super.registerActorTimer(
              name,
              TIMER_CALLBACK_METHOD,
              "ping!",
              Duration.ofSeconds(2),
              Duration.ofSeconds(3)).block();
    } catch (Exception e) {
      // We don't throw, but the proxy side will know it failed because the test looks for the timer to fire later
      System.out.println("startTimer caught " + e);
    }
    this.formatAndLog(false, "startTimer");
  }

  @Override
  public void stopTimer(String name) {
    this.formatAndLog(true, "stopTimer");
    System.out.println("Enter stopTimer with timer name " + name);
    try {
      super.unregisterTimer(name).block();
    } catch (Exception e) {
      // We don't throw, but the proxy side will know it failed because the test validates the timer stops firing
      System.out.println("stopTimer caught " + e);
    }

    this.formatAndLog(false, "stopTimer");
  }

  @Override
  protected Mono<Void> onActivate() {
    return Mono.fromRunnable(() -> ACTIVE_ACTOR.add(super.getId().toString())).then(super.onActivate());
  }

  @Override
  protected Mono<Void> onDeactivate() {
    return Mono.fromRunnable(() -> ACTIVE_ACTOR.remove(super.getId().toString())).then(super.onDeactivate());
  }

  @Override
  public Mono<Void> receiveReminder(String reminderName, T state, Duration dueTime, Duration period) {
    return Mono.fromRunnable(() -> {
      this.formatAndLog(true, "receiveReminder", toStringFunc.apply(state));
      Calendar utcNow = Calendar.getInstance(TimeZone.getTimeZone("GMT"));
      String utcNowAsString = DATE_FORMAT.format(utcNow.getTime());

      // Handles the request by printing message.
      System.out.println(String.format(
          "> Server reminded actor %s of: %s for %s @ %s hosted by instance id %s",
          this.getId(), reminderName, toStringFunc.apply(state), utcNowAsString, hostIdentifier()));

      this.formatAndLog(false, "receiveReminder", toStringFunc.apply(state));
    });
  }

  @Override
  public TypeRef<T> getStateType() {
    return reminderStateRef;
  }


  @Override
  public void clock(String message) {
    this.formatAndLog(true, TIMER_CALLBACK_METHOD, message);

    Calendar utcNow = Calendar.getInstance(TimeZone.getTimeZone("GMT"));
    String utcNowAsString = DATE_FORMAT.format(utcNow.getTime());

    // Handles the request by printing message.
    String msg = ("Server timer for actor " +
      super.getId() + ": " +
      (message == null ? "" : message + " @ " + utcNowAsString));

    this.formatAndLog(false, TIMER_CALLBACK_METHOD, message);
  }

  @Override
  public ArrayList<String> getCallLog() {
    System.out.println("Enter getCallLog, size is " + this.callLog.size());

    ArrayList<String> stringList = new ArrayList<String>();
    try {
      for (MethodEntryTracker m : this.callLog) {
        String s = m.getIsEnter() ? "Enter" : "Exit";
        s += "|" + m.getMethodName();
        if (m.getMessage() != null) {
          s += "|" + m.getMessage();
        }
        s += "|" + m.getDate().toString();
        stringList.add(s);
      }
    } catch(Exception e) {
      System.out.println("Caught " + e);
      return new ArrayList<String>();
    }

    return stringList;
  }

  /** Returns the explicit test host ID, or the legacy port ID for fixtures without one. */
  @Override
  public String getIdentifier() {
    System.out.println("Enter getIdentifier");
    return hostIdentifier();
  }

  private String hostIdentifier() {
    String hostId = System.getenv("DAPR_IT_ACTOR_HOST_ID");
    return hostId == null ? System.getenv("DAPR_HTTP_PORT") : hostId;
  }

  @Override
  public void throwException() {
    throw new ArithmeticException();
  }

  @Override
  public boolean dotNetMethod() {
    return true;
  }

  @Override
  public void holdTurn() {
    AtomicInteger[] turns = turns();
    int inProgress = turns[0].incrementAndGet();
    turns[1].accumulateAndGet(inProgress, Math::max);
    try {
      Thread.sleep(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      turns[0].decrementAndGet();
      turns[2].incrementAndGet();
    }
  }

  @Override
  public int getMaxConcurrentTurns() {
    return turns()[1].get();
  }

  @Override
  public int getCompletedTurns() {
    return turns()[2].get();
  }

  private AtomicInteger[] turns() {
    return TURNS.computeIfAbsent(super.getId().toString(),
        id -> new AtomicInteger[] {new AtomicInteger(), new AtomicInteger(), new AtomicInteger()});
  }

  private void formatAndLog(boolean isEnter, String methodName) {
    this.formatAndLog(isEnter, methodName, null);
  }

  private void formatAndLog(boolean isEnter, String methodName, String message) {
    Calendar utcNow = Calendar.getInstance(TimeZone.getTimeZone("GMT"));

    MethodEntryTracker entry = new MethodEntryTracker(isEnter, methodName, message, utcNow.getTime());
    this.callLog.add(entry);
  }

}
