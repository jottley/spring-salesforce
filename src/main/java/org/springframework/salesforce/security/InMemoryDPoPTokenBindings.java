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
import org.jspecify.annotations.Nullable;
import org.springframework.salesforce.dpop.DPoPBinding;

/**
 * Keeps the keys in memory, by digest of the refresh token. For tests and demos only: the keys are
 * lost on restart, so every refresh token becomes unusable, and nothing is shared between
 * instances.
 *
 * @author Jared Ottley
 */
public class InMemoryDPoPTokenBindings implements DPoPTokenBindings {

  /** The keys by token digest. */
  private final ConcurrentMap<String, DPoPBinding> bindings = new ConcurrentHashMap<>();

  /** Creates an empty store. */
  public InMemoryDPoPTokenBindings() {}

  @Override
  public void save(String refreshToken, DPoPBinding binding) {
    if (binding == null) {
      throw new IllegalArgumentException("A binding is required");
    }
    bindings.put(DPoPTokenBindings.digest(refreshToken), binding);
  }

  @Override
  public @Nullable DPoPBinding find(String refreshToken) {
    return bindings.get(DPoPTokenBindings.digest(refreshToken));
  }

  @Override
  public void remove(String refreshToken) {
    bindings.remove(DPoPTokenBindings.digest(refreshToken));
  }
}
