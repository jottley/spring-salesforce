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
import org.jspecify.annotations.Nullable;

/**
 * Supplies the nonce to put in the next DPoP proof for a request, and gets a new one when
 * Salesforce rejects the current one.
 *
 * <p>Salesforce issues nonces only from its token endpoint, and resource endpoints answer a bad
 * nonce with the same bare {@code 401 INVALID_AUTH_HEADER} as any other proof defect. So a client
 * recovers by asking the token endpoint for a nonce, which {@link #refresh(URI, DPoPBinding)} does.
 * the OAuth client's implementation (see {@link
 * org.springframework.salesforce.connect.SalesforceOAuth2Client}) does this with a request that
 * carries no nonce and is answered with {@code 400 use_dpop_nonce} and a {@code DPoP-Nonce} header,
 * without issuing a token.
 *
 * <p>Implementations must be thread-safe, and should collapse concurrent refreshes for one key.
 *
 * @author Jared Ottley
 */
public interface DPoPNonceProvider {

  /**
   * Returns the nonce currently known for the request's origin and the key.
   *
   * @param uri the URI of the request about to be sent
   * @param binding the key signing the proof
   * @return the nonce, or {@code null} if none is known yet
   */
  @Nullable String current(URI uri, DPoPBinding binding);

  /**
   * Obtains and remembers a new nonce for the request's origin and the key.
   *
   * @param uri the URI of the request that was rejected
   * @param binding the key signing the proof
   * @return the new nonce
   * @throws IllegalStateException if no nonce could be obtained
   */
  String refresh(URI uri, DPoPBinding binding);
}
