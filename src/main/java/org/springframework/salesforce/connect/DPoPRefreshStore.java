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
package org.springframework.salesforce.connect;

import org.jspecify.annotations.Nullable;
import org.springframework.salesforce.dpop.DPoPBinding;

/**
 * Where an application keeps the DPoP-bound refresh token of a user or session. The library
 * persists nothing itself: implement this on whatever suits the application (an encrypted column, a
 * vault, a server-side session).
 *
 * <p>The key is whatever identifies the user or session to the application. Implementations must be
 * thread-safe. Refresh tokens and private keys are secrets: encrypt them at rest and never log
 * them.
 *
 * @author Jared Ottley
 */
public interface DPoPRefreshStore {

  /**
   * What must be kept to refresh later: the refresh token and the key it is bound to.
   *
   * @param refreshToken the current refresh token
   * @param binding the key the refresh token is bound to
   * @param instanceUrl the last known instance URL, or null
   */
  record Credential(String refreshToken, DPoPBinding binding, @Nullable String instanceUrl) {

    /**
     * Checks that the token and the key are present.
     *
     * @param refreshToken the current refresh token
     * @param binding the key the refresh token is bound to
     * @param instanceUrl the last known instance URL, or null
     */
    public Credential {
      if (refreshToken == null || refreshToken.isBlank() || binding == null) {
        throw new IllegalArgumentException("A refresh token and a binding are required");
      }
    }

    /**
     * Shows no secrets.
     *
     * @return a description without the token
     */
    @Override
    public String toString() {
      return "Credential[binding=" + binding + ", instanceUrl=" + instanceUrl + "]";
    }
  }

  /**
   * Returns the stored credential.
   *
   * @param key the user or session key
   * @return the credential, or null if there is none
   */
  @Nullable Credential load(String key);

  /**
   * Stores a credential, replacing any earlier one.
   *
   * @param key the user or session key
   * @param credential the credential to keep
   */
  void save(String key, Credential credential);

  /**
   * Forgets the credential, for example when it is known to be dead.
   *
   * @param key the user or session key
   */
  void invalidate(String key);
}
