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

import org.springframework.salesforce.api.ApiException;

/**
 * Raised when DPoP cannot be applied safely, instead of falling back to a plain Bearer token.
 *
 * <p>For example, a token response that is not DPoP-bound although a proof was sent, or a nonce
 * that could not be obtained. Errors the server reports in an HTTP response, such as {@code
 * invalid_dpop_proof} or {@code invalid_grant}, are not wrapped: they surface as the usual client
 * exceptions.
 *
 * @author Jared Ottley
 */
public class DPoPException extends ApiException {

  /**
   * Creates the exception with a detail message.
   *
   * @param message the detail message; must not contain tokens, proofs or keys
   */
  public DPoPException(String message) {
    super(message);
  }
}
