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

/**
 * Sends one request to a token endpoint whose DPoP proof carries no nonce, so that the server
 * answers with {@code 400 use_dpop_nonce} and a {@code DPoP-Nonce} header. The caller supplies the
 * HTTP client and the client authentication; this type only fixes the contract.
 *
 * @author Jared Ottley
 */
@FunctionalInterface
public interface DPoPNonceProbe {

  /**
   * Sends the probe request and returns the nonce from the answer.
   *
   * @param tokenUri the token endpoint
   * @param proof the compact DPoP proof to send in the {@code DPoP} header; it has no nonce
   * @return the value of the {@code DPoP-Nonce} response header
   * @throws IllegalStateException if the endpoint did not answer with a nonce
   */
  String probe(URI tokenUri, String proof);
}
