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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.DefaultResponseCreator;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Tests for {@link DPoPTokenRequestInterceptor}: the proof, the nonce challenge and its single
 * retry.
 *
 * @author Jared Ottley
 */
public class DPoPTokenRequestInterceptorTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private static final String NONCE_ERROR = "{\"error\":\"use_dpop_nonce\"}";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPBinding binding = DPoPBinding.generate();

  private final DPoPNonceStore store = new InMemoryDPoPNonceStore();

  private final List<String> proofs = new ArrayList<>();

  private RestTemplate restTemplate;

  private MockRestServiceServer server;

  @Before
  public void setUp() {
    restTemplate = new RestTemplate();
    restTemplate.getInterceptors().add(new DPoPTokenRequestInterceptor(binding, store));
    server = MockRestServiceServer.bindTo(restTemplate).build();
  }

  private void respond(DefaultResponseCreator response) {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(response);
  }

  private static DefaultResponseCreator error(String body, String nonce) {
    DefaultResponseCreator creator =
        withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(body);
    if (nonce != null) {
      HttpHeaders headers = new HttpHeaders();
      headers.set("DPoP-Nonce", nonce);
      creator.headers(headers);
    }
    return creator;
  }

  private static DefaultResponseCreator ok(String nonce) {
    DefaultResponseCreator creator = withSuccess("{}", MediaType.APPLICATION_JSON);
    if (nonce != null) {
      HttpHeaders headers = new HttpHeaders();
      headers.set("DPoP-Nonce", nonce);
      creator.headers(headers);
    }
    return creator;
  }

  private static JsonNode payload(String proof) throws Exception {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(proof.split("\\.")[1]));
  }

  private void post() {
    restTemplate.postForObject(TOKEN_URL, "grant_type=client_credentials", String.class);
  }

  @Test
  public void challengeIsRetriedOnceWithTheNonceAndANewProof() throws Exception {
    respond(error(NONCE_ERROR, "n1"));
    respond(ok(null));

    post();

    server.verify();
    assertEquals(2, proofs.size());
    assertFalse(payload(proofs.get(0)).has("nonce"));
    assertEquals("n1", payload(proofs.get(1)).get("nonce").asText());
    assertNotEquals(payload(proofs.get(0)).get("jti"), payload(proofs.get(1)).get("jti"));
    assertEquals("n1", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void secondChallengeIsNotRetried() {
    respond(error(NONCE_ERROR, "n1"));
    respond(error(NONCE_ERROR, "n2"));

    assertThrows(HttpClientErrorException.class, this::post);

    server.verify();
    assertEquals(2, proofs.size());
    assertEquals("n2", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void otherBadRequestIsNotRetriedEvenWithANonce() {
    respond(error("{\"error\":\"invalid_client\"}", "n1"));

    HttpClientErrorException e = assertThrows(HttpClientErrorException.class, this::post);

    server.verify();
    assertEquals(1, proofs.size());
    assertEquals("invalid_client", e.getResponseBodyAsString().replaceAll(".*:\"|\".*", ""));
    assertEquals("n1", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void challengeWithoutANonceIsNotRetried() {
    respond(error(NONCE_ERROR, null));

    assertThrows(HttpClientErrorException.class, this::post);

    server.verify();
    assertEquals(1, proofs.size());
  }

  @Test
  public void nonceOnASuccessIsRememberedForTheNextRequest() throws Exception {
    respond(ok("n1"));
    respond(ok(null));

    post();
    post();

    server.verify();
    assertFalse(payload(proofs.get(0)).has("nonce"));
    assertEquals("n1", payload(proofs.get(1)).get("nonce").asText());
  }

  @Test
  public void proofHasNoAccessTokenHash() throws Exception {
    respond(ok(null));

    post();

    JsonNode payload = payload(proofs.get(0));
    assertFalse(payload.has("ath"));
    assertEquals("POST", payload.get("htm").asText());
    assertEquals(TOKEN_URL, payload.get("htu").asText());
  }

  @Test
  public void constructorRequiresItsArguments() {
    assertThrows(
        IllegalArgumentException.class, () -> new DPoPTokenRequestInterceptor(null, store));
    assertThrows(
        IllegalArgumentException.class, () -> new DPoPTokenRequestInterceptor(binding, null));
  }
}
