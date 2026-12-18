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

import org.springframework.salesforce.dpop.DPoPBinding;

/**
 * Supplies the DPoP key for a client registration. This is the seam through which an application
 * decides where keys live: {@link InMemoryDPoPBindings} keeps them for the life of the process, and
 * an implementation of this interface can persist them.
 *
 * @author Jared Ottley
 */
public interface DPoPBindings {

  /**
   * Returns the key to use for a registration. Calls with the same registration id return the key
   * that identifies the same binding, so tokens obtained earlier stay usable.
   *
   * @param registrationId the id of the Spring Security client registration
   * @return the key, never {@code null}
   * @throws IllegalArgumentException if the registration id is null or blank
   */
  DPoPBinding forRegistration(String registrationId);
}
