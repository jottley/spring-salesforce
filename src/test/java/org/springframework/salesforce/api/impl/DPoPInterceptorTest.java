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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.api.InvalidAuthorizationException;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPProofFactory;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;

/**
 * Tests for DPoP on REST calls made through {@link SalesforceTemplate}: the headers, the single
 * retry on {@code INVALID_AUTH_HEADER}, and failing closed.
 *
 * @author Jared Ottley
 */
public class DPoPInterceptorTest {

  /** The mapper that reads proofs. */
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The instance URL. */
  private static final String INSTANCE = "https://mydomain.my.salesforce.com";

  /** The resource called. */
  private static final String URL = INSTANCE + "/services/data/v68.0/limits";

  /** The error body Salesforce sends for any DPoP defect. */
  private static final String INVALID_AUTH_HEADER =
      "[{\"message\":\"Bad proof\",\"errorCode\":\"INVALID_AUTH_HEADER\"}]";

  /** The key the token is bound to. */
  private DPoPBinding binding;

  /** The proofs seen, in order. */
  private List<String> proofs;

  /** Nonce handed out by the fake provider; {@code null} for none known. */
  private volatile String cachedNonce;

  /** How many refreshes the provider did. */
  private AtomicInteger refreshes;

  /** The template under test. */
  private SalesforceTemplate template;

  /** The mock server. */
  private MockRestServiceServer server;

  /** Builds the template with a fake nonce provider. */
  @Before
  public void setUp() {
    binding = DPoPBinding.generate();
    proofs = new ArrayList<>();
    refreshes = new AtomicInteger();
    cachedNonce = "nonce-1";
    DPoPNonceProvider nonces =
        new DPoPNonceProvider() {
          @Override
          public String current(URI uri, DPoPBinding b) {
            return cachedNonce;
          }

          @Override
          public String refresh(URI uri, DPoPBinding b) {
            refreshes.incrementAndGet();
            cachedNonce = "nonce-" + (refreshes.get() + 1);
            return cachedNonce;
          }
        };
    template = new SalesforceTemplate("DPOP_TOKEN", INSTANCE, binding, nonces);
    server = MockRestServiceServer.createServer(template.getRestTemplate());
  }

  /** A normal call carries the DPoP scheme, a proof for this request and no Bearer header. */
  @Test
  public void sendsDPopHeadersOnANormalCall() {
    server
        .expect(requestTo(URL + "?a=b"))
        .andExpect(method(HttpMethod.GET))
        .andExpect(header("Authorization", "DPoP DPOP_TOKEN"))
        .andExpect(recordProof())
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    template.getRestTemplate().getForObject(URL + "?a=b", String.class);

    server.verify();
    JsonNode claims = claims(proofs.get(0));
    assertEquals("GET", claims.get("htm").asText());
    assertEquals(URL, claims.get("htu").asText());
    assertEquals("nonce-1", claims.get("nonce").asText());
    assertEquals(DPoPProofFactory.accessTokenHash("DPOP_TOKEN"), claims.get("ath").asText());
    assertEquals(0, refreshes.get());
  }

  /** The instance URL can change after construction; the proof follows the request. */
  @Test
  public void proofFollowsTheRequestUri() {
    String other = "https://other.my.salesforce.com/services/data/v68.0/limits";
    server
        .expect(requestTo(other))
        .andExpect(recordProof())
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    template.getRestTemplate().getForObject(other, String.class);

    assertEquals(other, claims(proofs.get(0)).get("htu").asText());
  }

  /** With no nonce known, one is obtained before the first request rather than wasting a call. */
  @Test
  public void obtainsANonceFirstWhenNoneIsKnown() {
    cachedNonce = null;
    server
        .expect(requestTo(URL))
        .andExpect(recordProof())
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    template.getRestTemplate().getForObject(URL, String.class);

    server.verify();
    assertEquals(1, refreshes.get());
    assertEquals("nonce-2", claims(proofs.get(0)).get("nonce").asText());
  }

  /** A stale nonce gives INVALID_AUTH_HEADER: one probe, one retry with a new proof and jti. */
  @Test
  public void retriesOnceWithANewNonceAndJti() {
    server
        .expect(requestTo(URL))
        .andExpect(recordProof())
        .andRespond(
            withStatus(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(INVALID_AUTH_HEADER));
    server
        .expect(requestTo(URL))
        .andExpect(recordProof())
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    template.getRestTemplate().getForObject(URL, String.class);

    server.verify();
    assertEquals(1, refreshes.get());
    JsonNode first = claims(proofs.get(0));
    JsonNode second = claims(proofs.get(1));
    assertEquals("nonce-1", first.get("nonce").asText());
    assertEquals("nonce-2", second.get("nonce").asText());
    assertNotEquals(first.get("jti").asText(), second.get("jti").asText());
  }

  /** A second 401 is not retried again; the usual error mapping applies. */
  @Test
  public void secondFailureIsNotRetried() {
    for (int i = 0; i < 2; i++) {
      server
          .expect(requestTo(URL))
          .andRespond(
              withStatus(HttpStatus.UNAUTHORIZED)
                  .contentType(MediaType.APPLICATION_JSON)
                  .body(INVALID_AUTH_HEADER));
    }

    assertThrows(
        InvalidAuthorizationException.class,
        () -> template.getRestTemplate().getForObject(URL, String.class));

    server.verify();
    assertEquals(1, refreshes.get());
  }

  /** A 401 for another reason is passed on untouched, with its body readable by the handler. */
  @Test
  public void otherUnauthorizedErrorsAreNotRetried() {
    server
        .expect(requestTo(URL))
        .andRespond(
            withStatus(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body("[{\"message\":\"Session expired\",\"errorCode\":\"INVALID_SESSION_ID\"}]"));

    InvalidAuthorizationException e =
        assertThrows(
            InvalidAuthorizationException.class,
            () -> template.getRestTemplate().getForObject(URL, String.class));

    server.verify();
    assertEquals(0, refreshes.get());
    assertEquals(true, e.getMessage().contains("Session expired"));
  }

  /** The body of a POST is sent again intact on the retry. */
  @Test
  public void resendsThePostBodyOnRetry() {
    server
        .expect(requestTo(URL))
        .andExpect(content().string("{\"a\":1}"))
        .andRespond(
            withStatus(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(INVALID_AUTH_HEADER));
    server
        .expect(requestTo(URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string("{\"a\":1}"))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    template
        .getRestTemplate()
        .postForObject(
            URL, new org.springframework.http.HttpEntity<>("{\"a\":1}", headers), String.class);

    server.verify();
  }

  /** A nonce that cannot be obtained fails closed instead of sending a request without one. */
  @Test
  public void failsClosedWhenNoNonceCanBeObtained() {
    DPoPNonceProvider broken =
        new DPoPNonceProvider() {
          @Override
          public String current(URI uri, DPoPBinding b) {
            return null;
          }

          @Override
          public String refresh(URI uri, DPoPBinding b) {
            throw new IllegalStateException("no nonce");
          }
        };
    SalesforceTemplate t = new SalesforceTemplate("DPOP_TOKEN", INSTANCE, binding, broken);
    MockRestServiceServer s = MockRestServiceServer.createServer(t.getRestTemplate());

    assertThrows(DPoPException.class, () -> t.getRestTemplate().getForObject(URL, String.class));

    s.verify();
  }

  /** The DPoP constructor rejects missing parts. */
  @Test
  public void constructorRequiresTokenBindingAndNonces() {
    DPoPNonceProvider nonces = template == null ? null : new NoNonces();
    assertThrows(
        IllegalArgumentException.class,
        () -> new SalesforceTemplate("", INSTANCE, binding, nonces));
    assertThrows(
        IllegalArgumentException.class, () -> new SalesforceTemplate("t", INSTANCE, null, nonces));
    assertThrows(
        IllegalArgumentException.class, () -> new SalesforceTemplate("t", INSTANCE, binding, null));
  }

  /** A plain bearer template is unchanged and sends no DPoP header. */
  @Test
  public void bearerTemplateSendsNoDPoPHeader() {
    SalesforceTemplate bearer = new SalesforceTemplate("TOKEN", INSTANCE);
    MockRestServiceServer s = MockRestServiceServer.createServer(bearer.getRestTemplate());
    s.expect(requestTo(URL))
        .andExpect(header("Authorization", "Bearer TOKEN"))
        .andExpect(request -> assertNull(request.getHeaders().getFirst("DPoP")))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    bearer.getRestTemplate().getForObject(URL, String.class);

    s.verify();
  }

  /**
   * Captures the DPoP header of each request.
   *
   * @return the matcher
   */
  private RequestMatcher recordProof() {
    return request -> proofs.add(request.getHeaders().getFirst("DPoP"));
  }

  /**
   * Decodes the claims of a proof.
   *
   * @param proof the compact JWS
   * @return the claims
   */
  private static JsonNode claims(String proof) {
    try {
      return MAPPER.readTree(Base64.getUrlDecoder().decode(proof.split("\\.")[1]));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** A provider that never has a nonce. */
  private static final class NoNonces implements DPoPNonceProvider {
    @Override
    public String current(URI uri, DPoPBinding b) {
      return null;
    }

    @Override
    public String refresh(URI uri, DPoPBinding b) {
      return "n";
    }
  }
}
