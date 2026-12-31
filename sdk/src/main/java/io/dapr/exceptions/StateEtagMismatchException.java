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

package io.dapr.exceptions;

/**
 * Thrown when a state is not saved or deleted because its ETag does not match the stored one.
 *
 * <p>Another writer has changed the state since it was read. To retry, read the state again and use the new ETag.
 *
 * <p>{@code saveState}, {@code saveBulkState} and {@code deleteState} throw it. {@code executeStateTransaction}
 * does not, because the runtime does not report an ETag mismatch in a transaction as such.
 */
public class StateEtagMismatchException extends DaprException {

  /**
   * New exception for a state ETag mismatch.
   *
   * @param errorCode    Error code, see {@link #getErrorCode()}.
   * @param message      Error message from the runtime.
   * @param cause        the cause (which is saved for later retrieval by the {@link #getCause()} method).
   * @param errorDetails the status details for the error.
   * @param payload      Raw error payload.
   */
  public StateEtagMismatchException(
      String errorCode, String message, Throwable cause, DaprErrorDetails errorDetails, byte[] payload) {
    super(errorCode, message, cause, errorDetails, payload);
  }
}
