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
 * Raised by {@link DPoPRefreshCoordinator} when a refresh succeeded but the rotated refresh token
 * could not be saved. The old refresh token is on its way out, so the grant carried here is the
 * only copy of the new one: save it by other means, or the user will have to authorize again.
 *
 * <p>The grant holds live tokens; do not log it.
 *
 * @author Jared Ottley
 */
public class RotatedTokenNotPersistedException extends DPoPException {

  /** The token response of the refresh that could not be saved. */
  private final transient AccessGrant grant;

  /**
   * Creates the exception.
   *
   * @param grant the token response, with the rotated refresh token
   * @param cause the failure of the store
   */
  public RotatedTokenNotPersistedException(AccessGrant grant, Throwable cause) {
    super("The rotated refresh token could not be saved");
    this.grant = grant;
    initCause(cause);
  }

  /**
   * Returns the token response whose refresh token could not be saved.
   *
   * @return the grant
   */
  public AccessGrant getGrant() {
    return grant;
  }
}
