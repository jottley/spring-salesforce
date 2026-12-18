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
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

/**
 * Parallel REST calls that all hit a stale nonce: one nonce lookup is shared, every call is
 * repeated once, and no proof is sent twice (Salesforce rejects a repeated {@code jti}).
 *
 * @author Jared Ottley
 */
public class DPoPStaleNonceConcurrencyTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String URL = ORIGIN + "/services/data/v68.0/limits";

  private static final int CALLS = 6;

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  public void parallelCallsWithAStaleNonceShareOneLookupAndNeverReuseAProof() throws Exception {
    DPoPBinding binding = DPoPBinding.generate();
    DPoPNonceStore store = new InMemoryDPoPNonceStore();
    store.put(ORIGIN, binding.thumbprint(), "stale");
    AtomicInteger probes = new AtomicInteger();
    DPoPNonceProbe probe =
        (uri, proof) -> {
          probes.incrementAndGet();
          sleep(200);
          return "fresh";
        };
    CachingDPoPNonceProvider provider =
        new CachingDPoPNonceProvider(
            URI.create(ORIGIN + "/services/oauth2/token"), store, new DPoPProofFactory(), probe);

    RestTemplate template = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(template).build();
    template.getInterceptors().add(new DPoPClientHttpRequestInterceptor("at", binding, provider));

    // Hold every stale answer until all calls have arrived, so they really are concurrent
    CountDownLatch arrived = new CountDownLatch(CALLS);
    List<String> jtis = Collections.synchronizedList(new ArrayList<>());
    server
        .expect(ExpectedCount.manyTimes(), requestTo(URL))
        .andRespond(
            request -> {
              String proof = request.getHeaders().getFirst("DPoP");
              jtis.add(claim(proof, "jti"));
              if ("stale".equals(claim(proof, "nonce"))) {
                arrived.countDown();
                await(arrived);
                return withStatus(HttpStatus.UNAUTHORIZED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("[{\"errorCode\":\"INVALID_AUTH_HEADER\"}]")
                    .createResponse(request);
              }
              return withSuccess("{\"ok\":true}", MediaType.APPLICATION_JSON)
                  .createResponse(request);
            });

    ExecutorService pool = Executors.newFixedThreadPool(CALLS);
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < CALLS; i++) {
        results.add(pool.submit(() -> template.getForObject(URL, String.class)));
      }
      for (Future<String> result : results) {
        assertEquals("{\"ok\":true}", result.get(20, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }

    assertEquals("one shared nonce lookup", 1, probes.get());
    assertEquals("each call is sent twice", CALLS * 2, jtis.size());
    assertEquals("no proof is sent twice", CALLS * 2, jtis.stream().distinct().count());
    assertTrue(store.get(ORIGIN, binding.thumbprint()).equals("fresh"));
  }

  private static String claim(String jwt, String name) {
    try {
      return MAPPER
          .readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]))
          .path(name)
          .asText();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(20, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
