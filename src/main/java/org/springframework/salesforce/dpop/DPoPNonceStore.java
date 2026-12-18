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

import java.net.URI;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Remembers the DPoP nonces Salesforce has issued.
 *
 * <p>Salesforce ties a nonce to the key that asked for it (observed: two keys get different nonces
 * from the same endpoint), so a nonce is stored per origin <em>and</em> key thumbprint, never per
 * host alone. A nonce stays valid for about 24 hours and can be reused for many requests. It is
 * only ever handed out by the token endpoint; resource responses carry none.
 *
 * <p>The default is {@link InMemoryDPoPNonceStore}. Implement this interface to share nonces
 * between instances; losing a nonce is harmless, because the next request is answered with {@code
 * use_dpop_nonce} and a fresh one. Implementations must be thread-safe.
 *
 * @author Jared Ottley
 */
public interface DPoPNonceStore {

  /**
   * Returns the nonce last stored for an origin and key.
   *
   * @param origin the origin, as returned by {@link #originOf(URI)}
   * @param thumbprint the {@link DPoPBinding#thumbprint() thumbprint} of the key
   * @return the nonce, or {@code null} if none is known
   * @throws IllegalArgumentException if the origin or thumbprint is null or blank
   */
  @Nullable String get(String origin, String thumbprint);

  /**
   * Stores the nonce for an origin and key, replacing any earlier one.
   *
   * @param origin the origin, as returned by {@link #originOf(URI)}
   * @param thumbprint the {@link DPoPBinding#thumbprint() thumbprint} of the key
   * @param nonce the nonce from a {@code DPoP-Nonce} response header
   * @throws IllegalArgumentException if any argument is null or blank
   */
  void put(String origin, String thumbprint, String nonce);

  /**
   * Returns the origin of a URI, the form used to key nonces: lower-case scheme and host, plus the
   * port only if the URI states one.
   *
   * @param uri an absolute {@code http} or {@code https} URI
   * @return the origin, for example {@code https://mydomain.my.salesforce.com}
   * @throws IllegalArgumentException if the URI is missing, relative, or not http(s)
   */
  static String originOf(URI uri) {
    if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
      throw new IllegalArgumentException("The URI must be absolute: " + uri);
    }
    String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("https") && !scheme.equals("http")) {
      throw new IllegalArgumentException("The URI must be http or https: " + uri);
    }
    String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
    return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + port;
  }
}
