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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;

/**
 * Tests for {@link InMemoryDPoPNonceStore} and {@link DPoPNonceStore#originOf(URI)}.
 *
 * @author Jared Ottley
 */
public class InMemoryDPoPNonceStoreTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private final DPoPNonceStore store = new InMemoryDPoPNonceStore();

  @Test
  public void anUnknownKeyHasNoNonce() {
    assertNull(store.get(ORIGIN, "thumbprint-a"));
  }

  @Test
  public void aStoredNonceIsReturnedForTheSameOriginAndKey() {
    store.put(ORIGIN, "thumbprint-a", "nonce-1");

    assertEquals("nonce-1", store.get(ORIGIN, "thumbprint-a"));
  }

  @Test
  public void aLaterNonceReplacesTheEarlierOne() {
    store.put(ORIGIN, "thumbprint-a", "nonce-1");
    store.put(ORIGIN, "thumbprint-a", "nonce-2");

    assertEquals("nonce-2", store.get(ORIGIN, "thumbprint-a"));
  }

  @Test
  public void twoKeysOnOneOriginDoNotShareANonce() {
    store.put(ORIGIN, "thumbprint-a", "nonce-a");

    assertNull(store.get(ORIGIN, "thumbprint-b"));
    store.put(ORIGIN, "thumbprint-b", "nonce-b");
    assertEquals("nonce-a", store.get(ORIGIN, "thumbprint-a"));
    assertEquals("nonce-b", store.get(ORIGIN, "thumbprint-b"));
  }

  @Test
  public void twoOriginsDoNotShareANonceForOneKey() {
    store.put(ORIGIN, "thumbprint-a", "nonce-a");

    assertNull(store.get("https://other.my.salesforce.com", "thumbprint-a"));
  }

  @Test
  public void blankArgumentsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> store.get("", "t"));
    assertThrows(IllegalArgumentException.class, () -> store.get(ORIGIN, null));
    assertThrows(IllegalArgumentException.class, () -> store.put(ORIGIN, " ", "n"));
    assertThrows(IllegalArgumentException.class, () -> store.put(null, "t", "n"));
    assertThrows(IllegalArgumentException.class, () -> store.put(ORIGIN, "t", ""));
    assertThrows(IllegalArgumentException.class, () -> store.put(ORIGIN, "t", null));
  }

  @Test
  public void parallelUseKeepsEveryKeysLastNonce() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Future<Boolean>> results = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      String key = "thumbprint-" + i;
      Callable<Boolean> task =
          () -> {
            for (int n = 0; n < 500; n++) {
              store.put(ORIGIN, key, key + "-nonce-" + n);
              if (store.get(ORIGIN, key) == null) {
                return false;
              }
            }
            return true;
          };
      results.add(pool.submit(task));
    }
    for (Future<Boolean> result : results) {
      assertTrue(result.get());
    }
    pool.shutdown();

    for (int i = 0; i < 8; i++) {
      assertEquals("thumbprint-" + i + "-nonce-499", store.get(ORIGIN, "thumbprint-" + i));
    }
  }

  @Test
  public void originOfKeepsSchemeHostAndExplicitPortOnly() {
    assertEquals(
        "https://mydomain.my.salesforce.com",
        DPoPNonceStore.originOf(
            URI.create("https://MyDomain.my.salesforce.com/services/data/v68.0/query?q=1#f")));
    assertEquals(
        "https://h.example.com:8443",
        DPoPNonceStore.originOf(URI.create("https://h.example.com:8443/x")));
    assertEquals(
        "https://host.example.com",
        DPoPNonceStore.originOf(URI.create("https://user:pw@host.example.com/p")));
  }

  @Test
  public void originOfRejectsRelativeAndNonHttpUris() {
    assertThrows(
        IllegalArgumentException.class, () -> DPoPNonceStore.originOf(URI.create("/relative")));
    assertThrows(
        IllegalArgumentException.class,
        () -> DPoPNonceStore.originOf(URI.create("ftp://example.com/x")));
    assertThrows(IllegalArgumentException.class, () -> DPoPNonceStore.originOf(null));
  }
}
