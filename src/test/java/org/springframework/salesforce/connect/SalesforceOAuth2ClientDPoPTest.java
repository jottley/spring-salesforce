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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Tests for the DPoP token path of {@link SalesforceOAuth2Client}: the nonce challenge, the single
 * retry, failing closed, and the nonce provider.
 *
 * @author Jared Ottley
 */
public class SalesforceOAuth2ClientDPoPTest {

  private static final String TOKEN_URL =
      "https://mydomain.my.salesforce.com/services/oauth2/token";

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String FORM =
      "grant_type=client_credentials&client_id=id&client_secret=secret";

  private static final String NONCE_ERROR =
      "{\"error\":\"use_dpop_nonce\",\"error_description\":\"authorization server requires nonce in"
          + " DPoP proof\"}";

  private static final String DPOP_TOKEN =
      "{\"access_token\":\"tok\",\"instance_url\":\"https://mydomain.my.salesforce.com\","
          + "\"token_type\":\"DPoP\",\"scope\":\"api\"}";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPBinding binding = DPoPBinding.generate();

  private DPoPNonceStore store;
  private SalesforceOAuth2Client client;
  private MockRestServiceServer server;

  @Before
  public void setUp() {
    store = new InMemoryDPoPNonceStore();
    client =
        new SalesforceOAuth2Client(
            "id",
            "secret",
            "https://mydomain.my.salesforce.com/services/oauth2/authorize",
            TOKEN_URL,
            store);
    server = MockRestServiceServer.createServer(client.getRestTemplate());
  }

  // ---- token requests -------------------------------------------------------------------------

  @Test
  public void aNonceChallengeIsAnsweredOnceWithANewProofCarryingTheNonce() {
    List<String> jtis = new ArrayList<>();
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string(FORM))
        .andExpect(proof(jtis, null))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR)
                .header("DPoP-Nonce", "nonce-1"));
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(content().string(FORM))
        .andExpect(proof(jtis, "nonce-1"))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    AccessGrant grant = client.clientCredentialsAccess(null, binding);

    server.verify();
    assertEquals("tok", grant.getAccessToken());
    assertEquals("DPoP", grant.getTokenType());
    assertEquals(2, jtis.size());
    assertNotEquals(jtis.get(0), jtis.get(1));
    assertEquals("nonce-1", store.get(ORIGIN, binding.thumbprint()));
    assertEquals("https://mydomain.my.salesforce.com", client.getInstanceUrl());
  }

  @Test
  public void aKnownNonceIsUsedOnTheFirstTry() {
    store.put(ORIGIN, binding.thumbprint(), "cached");
    List<String> jtis = new ArrayList<>();
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(proof(jtis, "cached"))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    client.clientCredentialsAccess("api", binding);

    server.verify();
  }

  @Test
  public void aSecondChallengeIsNotRetriedAgain() {
    for (int i = 0; i < 2; i++) {
      server
          .expect(requestTo(TOKEN_URL))
          .andRespond(
              withStatus(HttpStatus.BAD_REQUEST)
                  .contentType(MediaType.APPLICATION_JSON)
                  .body(NONCE_ERROR)
                  .header("DPoP-Nonce", "nonce-" + i));
    }

    assertThrows(
        HttpClientErrorException.class, () -> client.clientCredentialsAccess(null, binding));

    server.verify(); // exactly two requests, a third would have failed the mock
  }

  @Test
  public void otherErrorsAreNotRetried() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"invalid_dpop_proof\",\"error_description\":\"bad\"}")
                .header("DPoP-Nonce", "nonce-x"));

    HttpClientErrorException e =
        assertThrows(
            HttpClientErrorException.class, () -> client.clientCredentialsAccess(null, binding));

    server.verify();
    assertTrue(e.getResponseBodyAsString().contains("invalid_dpop_proof"));
    // a nonce the server volunteered is still remembered
    assertEquals("nonce-x", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void aChallengeWithoutANonceHeaderIsNotRetried() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR));

    assertThrows(
        HttpClientErrorException.class, () -> client.clientCredentialsAccess(null, binding));

    server.verify();
  }

  @Test
  public void aNonceOnASuccessfulResponseIsRemembered() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON).header("DPoP-Nonce", "fresh"));

    client.clientCredentialsAccess(null, binding);

    assertEquals("fresh", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void aTokenThatIsNotDPoPBoundFailsClosed() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withSuccess(
                "{\"access_token\":\"tok\",\"instance_url\":\"https://other.example.com\","
                    + "\"token_type\":\"Bearer\"}",
                MediaType.APPLICATION_JSON));

    DPoPException e =
        assertThrows(DPoPException.class, () -> client.clientCredentialsAccess(null, binding));

    assertTrue(e.getMessage().contains("Bearer"));
    assertFalse(e.getMessage().contains("tok\""));
    assertNull(client.getInstanceUrl());
  }

  @Test
  public void aMissingBindingIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> client.clientCredentialsAccess(null, null));
  }

  @Test
  public void theBearerMethodSendsNoDPoPHeader() {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(headerDoesNotExist("DPoP"))
        .andRespond(
            withSuccess(
                "{\"access_token\":\"tok\",\"token_type\":\"Bearer\"}",
                MediaType.APPLICATION_JSON));

    client.clientCredentialsAccess(null);

    server.verify();
  }

  // ---- nonce provider -------------------------------------------------------------------------

  @Test
  public void refreshAsksTheTokenEndpointWithoutANonceAndStoresTheAnswer() {
    store.put(ORIGIN, binding.thumbprint(), "stale");
    List<String> jtis = new ArrayList<>();
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string(FORM))
        .andExpect(proof(jtis, null)) // deliberately no nonce, even though one is stored
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR)
                .header("DPoP-Nonce", "brand-new"));

    String nonce =
        client
            .dpopNonceProvider()
            .refresh(URI.create(ORIGIN + "/services/data/v68.0/limits"), binding);

    server.verify();
    assertEquals("brand-new", nonce);
    assertEquals("brand-new", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void refreshFailsIfTheEndpointIssuesATokenInsteadOfAChallenge() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    assertThrows(
        IllegalStateException.class,
        () -> client.dpopNonceProvider().refresh(URI.create(ORIGIN + "/x"), binding));
  }

  @Test
  public void refreshFailsIfTheErrorCarriesNoNonce() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"invalid_client\"}"));

    assertThrows(
        IllegalStateException.class,
        () -> client.dpopNonceProvider().refresh(URI.create(ORIGIN + "/x"), binding));
  }

  @Test
  public void currentReturnsTheStoredNonceOrNull() {
    DPoPNonceProvider provider = client.dpopNonceProvider();
    URI uri = URI.create(ORIGIN + "/services/data/v68.0/limits");

    assertNull(provider.current(uri, binding));
    store.put(ORIGIN, binding.thumbprint(), "n");
    assertEquals("n", provider.current(uri, binding));
  }

  @Test
  public void aRequestOnAnotherOriginStartsWithTheTokenOriginsNonce() {
    store.put(ORIGIN, binding.thumbprint(), "token-origin-nonce");

    String seeded =
        client
            .dpopNonceProvider()
            .current(URI.create("https://na1.salesforce.com/services/data/v68.0/limits"), binding);

    assertEquals("token-origin-nonce", seeded);
  }

  @Test
  public void aNonceForAnotherKeyIsNeverUsed() {
    store.put(ORIGIN, DPoPBinding.generate().thumbprint(), "someone-elses");

    assertNull(client.dpopNonceProvider().current(URI.create(ORIGIN + "/x"), binding));
  }

  @Test
  public void concurrentRefreshesForOneKeyShareOneRequest() throws Exception {
    int threads = 6;
    AtomicInteger requests = new AtomicInteger();
    server
        .expect(org.springframework.test.web.client.ExpectedCount.manyTimes(), requestTo(TOKEN_URL))
        .andRespond(
            request -> {
              requests.incrementAndGet();
              sleep(500); // long enough for every other caller to arrive and wait
              return withStatus(HttpStatus.BAD_REQUEST)
                  .contentType(MediaType.APPLICATION_JSON)
                  .body(NONCE_ERROR)
                  .header("DPoP-Nonce", "shared")
                  .createResponse(request);
            });
    DPoPNonceProvider provider = client.dpopNonceProvider();
    CyclicBarrier start = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<String>> results = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      results.add(
          pool.submit(
              () -> {
                start.await();
                return provider.refresh(URI.create(ORIGIN + "/x"), binding);
              }));
    }
    for (Future<String> result : results) {
      assertEquals("shared", result.get());
    }
    pool.shutdown();

    assertEquals(1, requests.get());
  }

  // ---- helpers --------------------------------------------------------------------------------

  /**
   * Matches a request whose {@code DPoP} header holds a valid-looking proof for this endpoint, with
   * the given nonce claim (or none), and records its {@code jti}.
   */
  private RequestMatcher proof(List<String> jtis, String expectedNonce) {
    return request -> {
      String proof = request.getHeaders().getFirst("DPoP");
      assertTrue("no DPoP header", proof != null);
      JsonNode claims = decode(proof, 1);
      assertEquals("POST", claims.get("htm").asText());
      assertEquals(TOKEN_URL, claims.get("htu").asText());
      assertFalse(claims.has("ath"));
      if (expectedNonce == null) {
        assertFalse(claims.has("nonce"));
      } else {
        assertEquals(expectedNonce, claims.get("nonce").asText());
      }
      assertEquals(binding.publicJwk().get("x"), decode(proof, 0).get("jwk").get("x").asText());
      jtis.add(claims.get("jti").asText());
    };
  }

  private static JsonNode decode(String jws, int part) throws java.io.IOException {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(jws.split("\\.")[part]));
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
