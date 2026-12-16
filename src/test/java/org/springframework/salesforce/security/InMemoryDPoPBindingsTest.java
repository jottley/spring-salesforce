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

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

/**
 * Tests for {@link InMemoryDPoPBindings}.
 *
 * @author Jared Ottley
 */
public class InMemoryDPoPBindingsTest {

  private final DPoPBindings bindings = new InMemoryDPoPBindings();

  @Test
  public void aRegistrationKeepsItsKey() {
    assertSame(bindings.forRegistration("sf"), bindings.forRegistration("sf"));
  }

  @Test
  public void registrationsGetDifferentKeys() {
    assertNotEquals(
        bindings.forRegistration("a").thumbprint(), bindings.forRegistration("b").thumbprint());
  }

  @Test
  public void aRegistrationIdIsRequired() {
    assertThrows(IllegalArgumentException.class, () -> bindings.forRegistration(null));
    assertThrows(IllegalArgumentException.class, () -> bindings.forRegistration(" "));
  }
}
