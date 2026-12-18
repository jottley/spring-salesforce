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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.salesforce.dpop.DPoPBinding;

/**
 * Keeps one generated key per registration in memory. Nothing is persisted, so a restart makes a
 * new key and requires a new token; that is acceptable for the client credentials grant, which can
 * always get a new token, and is not a pattern to reuse for flows that hold refresh tokens.
 *
 * @author Jared Ottley
 */
public class InMemoryDPoPBindings implements DPoPBindings {

  /** The key of each registration. */
  private final ConcurrentMap<String, DPoPBinding> bindings = new ConcurrentHashMap<>();

  /** Creates an empty set of bindings. */
  public InMemoryDPoPBindings() {}

  /** {@inheritDoc} */
  @Override
  public DPoPBinding forRegistration(String registrationId) {
    if (registrationId == null || registrationId.isBlank()) {
      throw new IllegalArgumentException("A registration id is required");
    }
    return bindings.computeIfAbsent(registrationId, id -> DPoPBinding.generate());
  }
}
