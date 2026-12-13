/**
 * Copyright (C) 2019-2026 https://github.com/jottley/spring-salesforce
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
package org.springframework.salesforce.api.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.api.Salesforce;
import org.springframework.salesforce.connect.SalesforceServiceProvider;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;

/**
 * Tests for DPoP wiring through {@link SalesforceServiceProvider}: the nonce comes from the OAuth2
 * client's token endpoint, and parallel calls share one lookup.
 *
 * @author Jared Ottley
 */
public class DPoPProviderTest {

  /** The instance and token host. */
  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  /** The token endpoint. */
  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  /** The resource called. */
  private static final String URL = ORIGIN + "/services/data/v68.0/limits";

  /** The challenge Salesforce answers a nonce-less token request with. */
  private static final String NONCE_ERROR =
      "{\"error\":\"use_dpop_nonce\",\"error_description\":\"nonce required\"}";

  /** The mapper that reads proofs. */
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The key the token is bound to. */
  private final DPoPBinding binding = DPoPBinding.generate();

  /** The provider under test. */
  private SalesforceServiceProvider provider;

  /** The mock for the OAuth2 client's token endpoint. */
  private MockRestServiceServer tokenServer;

  /** Creates the provider and mocks its token endpoint. */
  @Before
  public void setUp() {
    provider =
        new SalesforceServiceProvider(
            "id", "secret", ORIGIN + "/services/oauth2/authorize", TOKEN_URL);
    tokenServer = MockRestServiceServer.createServer(provider.getOAuth2Client().getRestTemplate());
  }

  /** The binding overload of getApi signs REST calls with a nonce from the token endpoint. */
  @Test
  public void getApiWithABindingUsesTheOAuthClientsNonces() {
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR)
                .header("DPoP-Nonce", "from-token-endpoint"));
    Salesforce api = provider.getApi("DPOP_TOKEN", ORIGIN, binding);
    SalesforceTemplate template = (SalesforceTemplate) api;
    MockRestServiceServer restServer =
        MockRestServiceServer.createServer(template.getRestTemplate());
    restServer
        .expect(requestTo(URL))
        .andExpect(header("Authorization", "DPoP DPOP_TOKEN"))
        .andExpect(
            request ->
                assertEquals(
                    "from-token-endpoint",
                    claims(request.getHeaders().getFirst("DPoP")).get("nonce").asText()))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    template.getRestTemplate().getForObject(URL, String.class);

    tokenServer.verify();
    restServer.verify();
  }

  /** Parallel calls with no nonce known cause one token endpoint probe and distinct proofs. */
  @Test
  public void parallelCallsShareOneNonceLookup() throws Exception {
    int threads = 8;
    AtomicInteger probes = new AtomicInteger();
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            request -> {
              probes.incrementAndGet();
              sleep(500); // long enough for every other caller to arrive and wait
              return withStatus(HttpStatus.BAD_REQUEST)
                  .contentType(MediaType.APPLICATION_JSON)
                  .body(NONCE_ERROR)
                  .header("DPoP-Nonce", "shared")
                  .createResponse(request);
            });
    SalesforceTemplate template =
        (SalesforceTemplate) provider.getApi("DPOP_TOKEN", ORIGIN, binding);
    Set<String> jtis = ConcurrentHashMap.newKeySet();
    MockRestServiceServer restServer =
        MockRestServiceServer.createServer(template.getRestTemplate());
    restServer
        .expect(ExpectedCount.times(threads), requestTo(URL))
        .andExpect(recordJti(jtis))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    CyclicBarrier start = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<String>> results = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      results.add(
          pool.submit(
              () -> {
                start.await();
                return template.getRestTemplate().getForObject(URL, String.class);
              }));
    }
    for (Future<String> result : results) {
      assertEquals("{}", result.get());
    }
    pool.shutdown();

    assertEquals(1, probes.get());
    assertEquals(threads, jtis.size());
    restServer.verify();
  }

  /**
   * Records the {@code jti} of each request's proof and checks it was not seen before.
   *
   * @param jtis where the identifiers are collected
   * @return the matcher
   */
  private static RequestMatcher recordJti(Set<String> jtis) {
    return request -> {
      JsonNode claims = claims(request.getHeaders().getFirst("DPoP"));
      assertEquals("shared", claims.get("nonce").asText());
      assertTrue("jti reused", jtis.add(claims.get("jti").asText()));
    };
  }

  /**
   * Decodes the claims of a proof.
   *
   * @param proof the compact JWS
   * @return the claims
   */
  private static JsonNode claims(String proof) throws java.io.IOException {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(proof.split("\\.")[1]));
  }

  /**
   * Sleeps, restoring the interrupt flag if interrupted.
   *
   * @param millis how long
   */
  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
