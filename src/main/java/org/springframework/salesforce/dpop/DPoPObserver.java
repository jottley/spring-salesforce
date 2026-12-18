/**
 * Copyright (C) 2017-2026 https://github.com/jottley/spring-salesforce
 *
 * <p>Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * <p>http://www.apache.org/licenses/LICENSE-2.0
 *
 * <p>Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.springframework.salesforce.dpop;

import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Receives what happens inside the DPoP code, so an application can count it: bridge it to
 * Micrometer, a log or anything else. The library has no metrics dependency.
 *
 * <p>Every method does nothing by default, so implement only the ones you want. Arguments never
 * carry a token, a key, a proof or a nonce: an origin and an enum, nothing else. Methods are called
 * on the thread doing the work, so keep them quick and do not throw; an exception from an observer
 * is caught and logged at debug level, and never affects the request.
 *
 * <p>A counter per method is the usual bridge. A rising {@link #bindingMissing()} or {@link
 * #reauthorizationRequired()} means users are being sent back through login; a rising {@link
 * #restNonceRefreshed(String)} means Salesforce keeps rejecting nonces.
 *
 * @author Jared Ottley
 */
public interface DPoPObserver {

  /** An observer that ignores everything. */
  DPoPObserver NONE = new DPoPObserver() {};

  /**
   * The token endpoint asked for a nonce ({@code 400 use_dpop_nonce}) and the request was sent
   * again with it. Expected once per key after a start and when a nonce expires.
   *
   * @param origin the origin of the token endpoint, for example {@code
   *     https://my.my.salesforce.com}
   */
  default void nonceChallenge(String origin) {}

  /**
   * A new nonce was obtained for a REST call, because none was known or Salesforce rejected the one
   * used with {@code INVALID_AUTH_HEADER}.
   *
   * @param origin the origin of the REST endpoint
   */
  default void restNonceRefreshed(String origin) {}

  /** A refresh token grant succeeded. */
  default void tokenRefreshed() {}

  /** No key was found for a token, so nothing was sent. The user has to log in again. */
  default void bindingMissing() {}

  /**
   * The grant is gone for good (expired, revoked or reused after rotation), so the user has to log
   * in again.
   */
  default void reauthorizationRequired() {}

  /**
   * The code failed closed on something that should not happen in a healthy setup.
   *
   * @param kind what went wrong
   */
  default void failure(DPoPFailure kind) {}

  /** The kinds of failure reported to {@link #failure(DPoPFailure)}. */
  enum DPoPFailure {

    /** A token response had a token type other than {@code DPoP}, so the token was refused. */
    NOT_A_DPOP_TOKEN,

    /** A refreshed token could not be saved; the new refresh token exists only in memory. */
    ROTATED_TOKEN_NOT_PERSISTED,

    /** A REST call was still rejected with {@code INVALID_AUTH_HEADER} after a new nonce. */
    REJECTED_AFTER_RETRY
  }

  /**
   * Combines observers; each is called in turn.
   *
   * @param observers the observers
   * @return one observer that calls all of them
   */
  static DPoPObserver all(DPoPObserver... observers) {
    DPoPObserver[] copy = observers.clone();
    return new DPoPObserver() {
      @Override
      public void nonceChallenge(String origin) {
        for (DPoPObserver o : copy) {
          o.nonceChallenge(origin);
        }
      }

      @Override
      public void restNonceRefreshed(String origin) {
        for (DPoPObserver o : copy) {
          o.restNonceRefreshed(origin);
        }
      }

      @Override
      public void tokenRefreshed() {
        for (DPoPObserver o : copy) {
          o.tokenRefreshed();
        }
      }

      @Override
      public void bindingMissing() {
        for (DPoPObserver o : copy) {
          o.bindingMissing();
        }
      }

      @Override
      public void reauthorizationRequired() {
        for (DPoPObserver o : copy) {
          o.reauthorizationRequired();
        }
      }

      @Override
      public void failure(DPoPFailure kind) {
        for (DPoPObserver o : copy) {
          o.failure(kind);
        }
      }
    };
  }

  /**
   * Wraps an observer so that an exception it throws is caught and logged at debug level. The
   * library applies this to every observer it is given.
   *
   * @param observer the observer, or {@code null} for {@link #NONE}
   * @return a safe observer
   */
  static DPoPObserver guarded(DPoPObserver observer) {
    if (observer == null || observer == NONE) {
      return NONE;
    }
    Logger log = LoggerFactory.getLogger(DPoPObserver.class);
    return new DPoPObserver() {
      private void run(Consumer<DPoPObserver> call) {
        try {
          call.accept(observer);
        } catch (RuntimeException e) {
          log.debug("A DPoP observer threw {}", e.getClass().getName());
        }
      }

      @Override
      public void nonceChallenge(String origin) {
        run(o -> o.nonceChallenge(origin));
      }

      @Override
      public void restNonceRefreshed(String origin) {
        run(o -> o.restNonceRefreshed(origin));
      }

      @Override
      public void tokenRefreshed() {
        run(DPoPObserver::tokenRefreshed);
      }

      @Override
      public void bindingMissing() {
        run(DPoPObserver::bindingMissing);
      }

      @Override
      public void reauthorizationRequired() {
        run(DPoPObserver::reauthorizationRequired);
      }

      @Override
      public void failure(DPoPFailure kind) {
        run(o -> o.failure(kind));
      }
    };
  }
}
