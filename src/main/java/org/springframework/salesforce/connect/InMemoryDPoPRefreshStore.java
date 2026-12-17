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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * A {@link DPoPRefreshStore} that keeps credentials in memory, unencrypted. For tests and demos
 * only: everything is lost on restart, and a lost key means the user has to authorize again.
 *
 * @author Jared Ottley
 */
public class InMemoryDPoPRefreshStore implements DPoPRefreshStore {

  /** The credentials by key. */
  private final Map<String, Credential> credentials = new ConcurrentHashMap<>();

  /** Creates an empty store. */
  public InMemoryDPoPRefreshStore() {
    // nothing to set up
  }

  /** {@inheritDoc} */
  @Override
  public @Nullable Credential load(String key) {
    return credentials.get(key);
  }

  /** {@inheritDoc} */
  @Override
  public void save(String key, Credential credential) {
    credentials.put(key, credential);
  }

  /** {@inheritDoc} */
  @Override
  public void invalidate(String key) {
    credentials.remove(key);
  }
}
