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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * A {@link DPoPNonceStore} that keeps nonces in memory. Thread-safe. Nonces are lost on restart,
 * which is harmless: the next request is answered with a fresh nonce.
 *
 * @author Jared Ottley
 */
public class InMemoryDPoPNonceStore implements DPoPNonceStore {

  /** The nonces, keyed by origin and key thumbprint. */
  private final Map<String, String> nonces = new ConcurrentHashMap<>();

  /** Creates an empty store. */
  public InMemoryDPoPNonceStore() {
    // nothing to set up
  }

  /** {@inheritDoc} */
  @Override
  public @Nullable String get(String origin, String thumbprint) {
    return nonces.get(key(origin, thumbprint));
  }

  /** {@inheritDoc} */
  @Override
  public void put(String origin, String thumbprint, String nonce) {
    if (nonce == null || nonce.isBlank()) {
      throw new IllegalArgumentException("A nonce is required");
    }
    nonces.put(key(origin, thumbprint), nonce);
  }

  /**
   * Builds the map key from an origin and a thumbprint, rejecting missing parts.
   *
   * @param origin the origin
   * @param thumbprint the key thumbprint
   * @return the combined key
   * @throws IllegalArgumentException if either part is null or blank
   */
  private static String key(String origin, String thumbprint) {
    if (origin == null || origin.isBlank() || thumbprint == null || thumbprint.isBlank()) {
      throw new IllegalArgumentException("An origin and a key thumbprint are required");
    }
    // A space cannot appear in an origin or in a base64url thumbprint
    return origin + " " + thumbprint;
  }
}
