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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Tests for {@link CachingDPoPNonceProvider}: the token-origin fallback and the shared probe.
 *
 * @author Jared Ottley
 */
public class CachingDPoPNonceProviderTest {

  private static final URI TOKEN_URI =
      URI.create("https://login.example.com/services/oauth2/token");

  private static final URI REST_URI =
      URI.create("https://mydomain.my.salesforce.com/services/data/v68.0/limits");

  private final DPoPBinding binding = DPoPBinding.generate();

  private final DPoPNonceStore store = new InMemoryDPoPNonceStore();

  private CachingDPoPNonceProvider provider(DPoPNonceProbe probe) {
    return new CachingDPoPNonceProvider(TOKEN_URI, store, new DPoPProofFactory(), probe);
  }

  @Test
  public void currentIsNullWhenNothingIsKnown() {
    assertNull(provider((uri, proof) -> "n").current(REST_URI, binding));
  }

  @Test
  public void currentFallsBackToTheTokenOrigin() {
    store.put(DPoPNonceStore.originOf(TOKEN_URI), binding.thumbprint(), "from-token");
    CachingDPoPNonceProvider provider = provider((uri, proof) -> "n");

    assertEquals("from-token", provider.current(REST_URI, binding));

    store.put(DPoPNonceStore.originOf(REST_URI), binding.thumbprint(), "from-rest");
    assertEquals("from-rest", provider.current(REST_URI, binding));
  }

  @Test
  public void refreshProbesWithAProofWithoutANonceAndStoresTheResult() {
    List<String> proofs = new ArrayList<>();
    CachingDPoPNonceProvider provider =
        provider(
            (uri, proof) -> {
              assertEquals(TOKEN_URI, uri);
              proofs.add(proof);
              return "fresh";
            });

    assertEquals("fresh", provider.refresh(REST_URI, binding));

    assertEquals(1, proofs.size());
    assertTrue(
        !new String(java.util.Base64.getUrlDecoder().decode(proofs.get(0).split("\\.")[1]))
            .contains("nonce"));
    assertEquals("fresh", provider.current(REST_URI, binding));
    assertEquals("fresh", store.get(DPoPNonceStore.originOf(TOKEN_URI), binding.thumbprint()));
  }

  @Test
  public void parallelRefreshesShareOneProbe() throws Exception {
    int callers = 8;
    AtomicInteger probes = new AtomicInteger();
    CountDownLatch release = new CountDownLatch(1);
    CachingDPoPNonceProvider provider =
        provider(
            (uri, proof) -> {
              probes.incrementAndGet();
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              }
              return "shared";
            });
    ExecutorService pool = Executors.newFixedThreadPool(callers);
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < callers; i++) {
        results.add(pool.submit(() -> provider.refresh(REST_URI, binding)));
      }
      // let every caller reach refresh() while the first probe is still running
      Thread.sleep(300);
      release.countDown();
      for (Future<String> result : results) {
        assertEquals("shared", result.get(5, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, probes.get());
  }

  @Test
  public void failedProbeFailsEveryWaiterAndDoesNotStick() throws Exception {
    AtomicInteger probes = new AtomicInteger();
    CountDownLatch release = new CountDownLatch(1);
    CachingDPoPNonceProvider provider =
        provider(
            (uri, proof) -> {
              if (probes.incrementAndGet() == 1) {
                try {
                  release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
                throw new IllegalStateException("no nonce");
              }
              return "second-try";
            });
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        results.add(pool.submit(() -> provider.refresh(REST_URI, binding)));
      }
      Thread.sleep(300);
      release.countDown();
      for (Future<String> result : results) {
        ExecutionException e =
            assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        assertTrue(e.getCause() instanceof IllegalStateException);
      }
    } finally {
      pool.shutdownNow();
    }

    assertNull(provider.current(REST_URI, binding));
    assertEquals("second-try", provider.refresh(REST_URI, binding));
  }

  @Test
  public void blankNonceFromTheProbeIsAnError() {
    assertThrows(
        IllegalStateException.class,
        () -> provider((uri, proof) -> " ").refresh(REST_URI, binding));
  }

  @Test
  public void constructorRequiresItsArguments() {
    DPoPNonceProbe probe = (uri, proof) -> "n";
    DPoPProofFactory factory = new DPoPProofFactory();
    assertThrows(
        IllegalArgumentException.class,
        () -> new CachingDPoPNonceProvider(null, store, factory, probe));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CachingDPoPNonceProvider(TOKEN_URI, null, factory, probe));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CachingDPoPNonceProvider(TOKEN_URI, store, null, probe));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CachingDPoPNonceProvider(TOKEN_URI, store, factory, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CachingDPoPNonceProvider(URI.create("/token"), store, factory, probe));
  }
}
