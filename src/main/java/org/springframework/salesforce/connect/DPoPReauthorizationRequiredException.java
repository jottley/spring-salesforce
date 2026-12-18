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

import org.springframework.salesforce.dpop.DPoPException;

/**
 * Raised by {@link DPoPRefreshCoordinator} when the stored refresh token no longer works and the
 * user has to authorize again. The stored credential has already been invalidated.
 *
 * <p>Expiry, revocation and reuse detection after refresh token rotation all produce the same
 * {@code invalid_grant} answer, so they cannot be told apart.
 *
 * @author Jared Ottley
 */
public class DPoPReauthorizationRequiredException extends DPoPException {

  /**
   * Creates the exception.
   *
   * @param message the detail message; must not contain tokens or keys
   * @param cause the {@code invalid_grant} failure
   */
  public DPoPReauthorizationRequiredException(String message, Throwable cause) {
    super(message);
    initCause(cause);
  }
}
