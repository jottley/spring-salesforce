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
package org.springframework.salesforce.security;

import org.jspecify.annotations.Nullable;
import org.springframework.salesforce.dpop.DPoPBinding;

/**
 * Finds the DPoP key that goes with a refresh token. Spring Security's refresh grant request does
 * not say which user it is for, so a refresh looks its key up by token. The key of a login is
 * recorded when the authorization code is exchanged and moved to each rotated refresh token.
 *
 * <p>The library persists nothing: an application that must survive restarts or run several
 * instances implements this over its own store. Implementations should key on a digest of the token
 * (see {@link #digest(String)}) and treat the stored private keys as secrets.
 *
 * @author Jared Ottley
 */
public interface DPoPTokenBindings {

  /**
   * Records the key that a refresh token is bound to.
   *
   * @param refreshToken the refresh token value
   * @param binding the key of the login
   * @throws IllegalArgumentException if an argument is missing
   */
  void save(String refreshToken, DPoPBinding binding);

  /**
   * Finds the key of a refresh token.
   *
   * @param refreshToken the refresh token value
   * @return the key, or {@code null} if the token is unknown
   */
  @Nullable DPoPBinding find(String refreshToken);

  /**
   * Forgets a refresh token, for example when it was rotated away or revoked.
   *
   * @param refreshToken the refresh token value
   */
  void remove(String refreshToken);

  /**
   * Returns the SHA-256 digest of a token as lower-case hexadecimal, the form to use as a storage
   * key so the token itself is not kept as a key.
   *
   * @param token the token value
   * @return the digest
   * @throws IllegalArgumentException if the token is null or blank
   */
  static String digest(String token) {
    if (token == null || token.isBlank()) {
      throw new IllegalArgumentException("A token is required");
    }
    try {
      byte[] hash =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(hash);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
