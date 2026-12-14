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
limitations under the License.
*/

package io.dapr.utils;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DurationUtils {

  /**
   * Matches the duration format used by the Dapr runtime (e.g. 4h15m50s60ms). It does not include days.
   *
   * <p>Every part is optional, but the parts that are present must appear in this order and at least one of them
   * must be present. A sign applies to the part it prefixes, not to the whole duration.</p>
   */
  private static final Pattern DAPR_DURATION_PATTERN = Pattern.compile(
      "^(?:([+-]?\\d+)h)?(?:([+-]?\\d+)m)?(?:([+-]?\\d+)s)?(?:([+-]?\\d+)ms)?$");

  /**
   * Matches the repetitions prefix of an ISO 8601 duration (e.g. R5 in R5/PT10S). The number of repetitions is
   * optional.
   */
  private static final Pattern ISO8601_REPETITIONS_PATTERN = Pattern.compile("R\\d*");

  /**
   * Converts time from the String format used by Dapr into a Duration.
   *
   * <p>ISO 8601 durations (e.g. PT10S), optionally with repetitions (e.g. R5/PT10S), are also accepted, since
   * the Dapr runtime echoes back the period exactly as it was registered. Repetitions are ignored.</p>
   *
   * @param valueString A String representing time in the Dapr runtime's format (e.g. 4h15m50s60ms).
   * @return A Duration
   * @throws IllegalArgumentException if valueString is null or is not a valid duration.
   */
  public static Duration convertDurationFromDaprFormat(String valueString) {
    // Convert the format returned by the Dapr runtime into Duration
    // An example of the format is: 4h15m50s60ms. It does not include days.
    if (valueString == null) {
      throw new IllegalArgumentException("duration string cannot be null");
    }
    if (valueString.startsWith("R") || valueString.startsWith("P")) {
      return convertDurationFromIso8601Format(valueString);
    }
    if (valueString.isEmpty() || valueString.equals("0")) {
      return Duration.ZERO;
    }

    // The whole string must be consumed, so that trailing characters are not silently discarded.
    Matcher matcher = DAPR_DURATION_PATTERN.matcher(valueString);
    if (!matcher.matches()) {
      throw new IllegalArgumentException("unsupported duration: " + valueString);
    }

    Duration parsedDuration = Duration.ZERO;
    try {
      if (matcher.group(1) != null) {
        int hours = Integer.parseInt(matcher.group(1));
        int days = hours / 24;
        hours = hours % 24;
        parsedDuration = parsedDuration.plusDays(days)
            .plusHours(hours);
      }

      if (matcher.group(2) != null) {
        parsedDuration = parsedDuration.plusMinutes(Integer.parseInt(matcher.group(2)));
      }

      if (matcher.group(3) != null) {
        parsedDuration = parsedDuration.plusSeconds(Integer.parseInt(matcher.group(3)));
      }

      if (matcher.group(4) != null) {
        parsedDuration = parsedDuration.plusMillis(Integer.parseInt(matcher.group(4)));
      }
    } catch (NumberFormatException e) {
      // A part does not fit in an int.
      throw new IllegalArgumentException("unsupported duration: " + valueString, e);
    }

    return parsedDuration;
  }

  /**
   * Converts a Duration to the format used by the Dapr runtime.
   *
   * @param value Duration
   * @return The Duration formatted as a String in the format the Dapr runtime uses (e.g. 4h15m50s60ms)
   */
  public static String convertDurationToDaprFormat(Duration value) {
    String stringValue = "";

    // return empty string for anything negative, it'll only happen for reminder "periods", not dueTimes.  A
    // negative "period" means fire once only.
    if (value == Duration.ZERO || (value.compareTo(Duration.ZERO) > 0)) {
      long hours = getDaysPart(value) * 24 + getHoursPart(value);

      StringBuilder sb = new StringBuilder();

      sb.append(hours);
      sb.append("h");

      sb.append(getMinutesPart((value)));
      sb.append("m");

      sb.append(getSecondsPart((value)));
      sb.append("s");

      sb.append(getMilliSecondsPart((value)));
      sb.append("ms");

      return sb.toString();
    }

    return stringValue;
  }

  /**
   * Converts a Duration to the ISO 8601 duration format accepted by the Dapr runtime (e.g. PT1H30M10S).
   * The runtime only accepts whole seconds in this format.
   *
   * @param value Duration, must be non-negative and have no sub-second part.
   * @return The Duration formatted as an ISO 8601 duration.
   */
  public static String convertDurationToIso8601Format(Duration value) {
    if (value == null || value.isNegative()) {
      throw new IllegalArgumentException("duration must be non-negative");
    }
    if (value.getNano() != 0) {
      throw new IllegalArgumentException("ISO 8601 durations only support whole seconds: " + value);
    }

    long hours = getDaysPart(value) * 24 + getHoursPart(value);
    long minutes = getMinutesPart(value);
    long seconds = getSecondsPart(value);

    StringBuilder sb = new StringBuilder("PT");
    if (hours > 0) {
      sb.append(hours).append('H');
    }
    if (minutes > 0) {
      sb.append(minutes).append('M');
    }
    if (seconds > 0 || (hours == 0 && minutes == 0)) {
      sb.append(seconds).append('S');
    }
    return sb.toString();
  }

  /**
   * Converts an ISO 8601 duration, optionally prefixed with repetitions (e.g. R5/PT10S), into a Duration.
   *
   * @param valueString ISO 8601 duration.
   * @return A Duration
   */
  private static Duration convertDurationFromIso8601Format(String valueString) {
    String durationPart = valueString;
    if (durationPart.startsWith("R")) {
      int separator = durationPart.indexOf('/');
      String repetitions = separator == -1 ? durationPart : durationPart.substring(0, separator);
      if (!ISO8601_REPETITIONS_PATTERN.matcher(repetitions).matches()) {
        throw new IllegalArgumentException("unsupported ISO 8601 duration: " + valueString);
      }
      durationPart = separator == -1 ? "" : durationPart.substring(separator + 1);
    }
    if (durationPart.isEmpty()) {
      return Duration.ZERO;
    }

    try {
      return Duration.parse(durationPart);
    } catch (DateTimeParseException | ArithmeticException e) {
      throw new IllegalArgumentException("unsupported ISO 8601 duration: " + valueString, e);
    }
  }

  /**
   * Helper to get the "days" part of the Duration.  For example if the duration is 26 hours, this returns 1.
   *
   * @param d Duration
   * @return Number of days.
   */
  static long getDaysPart(Duration d) {
    long t = d.getSeconds() / 60 / 60 / 24;
    return t;
  }

  /**
   * Helper to get the "hours" part of the Duration.
   * For example if the duration is 26 hours, this is 1 day, 2 hours, so this returns 2.
   *
   * @param d The duration to parse
   * @return the hour part of the duration
   */
  static long getHoursPart(Duration d) {
    long u = (d.getSeconds() / 60 / 60) % 24;

    return u;
  }

  /**
   * Helper to get the "minutes" part of the Duration.
   *
   * @param d The duration to parse
   * @return the minutes part of the duration
   */
  static long getMinutesPart(Duration d) {
    long u = (d.getSeconds() / 60) % 60;

    return u;
  }

  /**
   * Helper to get the "seconds" part of the Duration.
   *
   * @param d The duration to parse
   * @return the seconds part of the duration
   */
  static long getSecondsPart(Duration d) {
    long u = d.getSeconds() % 60;

    return u;
  }

  /**
   * Helper to get the "millis" part of the Duration.
   *
   * @param d The duration to parse
   * @return the milliseconds part of the duration
   */
  static long getMilliSecondsPart(Duration d) {
    long u = d.toMillis() % 1000;

    return u;
  }
}
