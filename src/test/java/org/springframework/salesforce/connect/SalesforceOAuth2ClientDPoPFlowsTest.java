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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Tests for the DPoP authorization code, refresh and revoke paths of {@link
 * SalesforceOAuth2Client}.
 *
 * @author Jared Ottley
 */
public class SalesforceOAuth2ClientDPoPFlowsTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String AUTHORIZE_URL = ORIGIN + "/services/oauth2/authorize";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private static final String REVOKE_URL = ORIGIN + "/services/oauth2/revoke";

  private static final String NONCE_ERROR = "{\"error\":\"use_dpop_nonce\"}";

  private static final String CODE_FORM =
      "grant_type=authorization_code&code=the-code&client_id=id&client_secret=secret"
          + "&redirect_uri=https%3A%2F%2Fapp%2Fcb&code_verifier=verifier";

  private static final String REFRESH_FORM =
      "grant_type=refresh_token&refresh_token=rt0&client_id=id&client_secret=secret";

  private static final String DPOP_TOKEN =
      "{\"access_token\":\"tok\",\"refresh_token\":\"rt1\",\"instance_url\":\""
          + ORIGIN
          + "\",\"token_type\":\"DPoP\",\"scope\":\"refresh_token api\"}";

  private static final String BEARER_TOKEN =
      "{\"access_token\":\"tok\",\"refresh_token\":\"rt1\",\"token_type\":\"Bearer\"}";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPBinding binding = DPoPBinding.generate();

  private DPoPNonceStore store;

  private SalesforceOAuth2Client client;

  private MockRestServiceServer server;

  @Before
  public void setUp() {
    store = new InMemoryDPoPNonceStore();
    client = new SalesforceOAuth2Client("id", "secret", AUTHORIZE_URL, TOKEN_URL, store);
    server = MockRestServiceServer.createServer(client.getRestTemplate());
  }

  /** Records the proof's {@code jti} and checks its nonce ({@code null} for none). */
  private static RequestMatcher proof(List<String> jtis, String nonce) {
    return request -> {
      String jwt = request.getHeaders().getFirst("DPoP");
      JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
      jtis.add(claims.get("jti").asText());
      assertEquals(nonce, claims.has("nonce") ? claims.get("nonce").asText() : null);
      assertFalse("a token endpoint proof has no ath", claims.has("ath"));
    };
  }

  // ---- authorize URL --------------------------------------------------------------------------

  @Test
  public void authorizeUrlCarriesTheKeyThumbprintAndPkce() {
    String url =
        client.buildAuthorizeUrl("https://app/cb", "api refresh_token", "s", "chal", binding);

    assertTrue(url.contains("dpop_jkt=" + binding.thumbprint()));
    assertTrue(url.contains("code_challenge=chal"));
    assertTrue(url.contains("code_challenge_method=S256"));
    assertTrue(url.startsWith(AUTHORIZE_URL + "?response_type=code&client_id=id"));
  }

  @Test
  public void authorizeUrlWithoutABindingHasNoThumbprint() {
    assertFalse(
        client.buildAuthorizeUrl("https://app/cb", "api", "s", "chal").contains("dpop_jkt"));
  }

  @Test
  public void authorizeUrlWithABindingRequiresPkce() {
    assertThrows(
        IllegalArgumentException.class,
        () -> client.buildAuthorizeUrl("https://app/cb", "api", "s", null, binding));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.buildAuthorizeUrl("https://app/cb", "api", "s", " ", binding));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.buildAuthorizeUrl("https://app/cb", "api", "s", "chal", null));
  }

  // ---- code exchange --------------------------------------------------------------------------

  @Test
  public void codeExchangeAnswersTheNonceChallengeAndReturnsTheRefreshToken() {
    List<String> jtis = new ArrayList<>();
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string(CODE_FORM))
        .andExpect(proof(jtis, null))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR)
                .header("DPoP-Nonce", "nonce-1"));
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(content().string(CODE_FORM))
        .andExpect(proof(jtis, "nonce-1"))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    AccessGrant grant = client.exchangeForAccess("the-code", "https://app/cb", "verifier", binding);

    server.verify();
    assertEquals("tok", grant.getAccessToken());
    assertEquals("rt1", grant.getRefreshToken());
    assertEquals("DPoP", grant.getTokenType());
    assertNotEquals(jtis.get(0), jtis.get(1));
    assertEquals("nonce-1", store.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void codeExchangeFailsClosedOnABearerToken() {
    store.put(ORIGIN, binding.thumbprint(), "n");
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(withSuccess(BEARER_TOKEN, MediaType.APPLICATION_JSON));

    DPoPException e =
        assertThrows(
            DPoPException.class,
            () -> client.exchangeForAccess("the-code", "https://app/cb", "verifier", binding));

    assertTrue(e.getMessage().contains("not DPoP"));
  }

  @Test
  public void codeExchangeWithoutABindingSendsNoProof() {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(headerDoesNotExist("DPoP"))
        .andRespond(withSuccess(BEARER_TOKEN, MediaType.APPLICATION_JSON));

    client.exchangeForAccess("the-code", "https://app/cb", "verifier");

    server.verify();
  }

  @Test
  public void codeExchangeAsAPublicClientSendsNoSecret() {
    SalesforceOAuth2Client publicClient =
        new SalesforceOAuth2Client("id", null, AUTHORIZE_URL, TOKEN_URL, store);
    MockRestServiceServer publicServer =
        MockRestServiceServer.createServer(publicClient.getRestTemplate());
    publicServer
        .expect(requestTo(TOKEN_URL))
        .andExpect(
            content()
                .string(
                    "grant_type=authorization_code&code=the-code&client_id=id"
                        + "&redirect_uri=https%3A%2F%2Fapp%2Fcb&code_verifier=verifier"))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    publicClient.exchangeForAccess("the-code", "https://app/cb", "verifier", binding);

    publicServer.verify();
  }

  // ---- refresh --------------------------------------------------------------------------------

  @Test
  public void refreshIsSignedAndReturnsTheRotatedToken() {
    List<String> jtis = new ArrayList<>();
    store.put(ORIGIN, binding.thumbprint(), "cached");
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(content().string(REFRESH_FORM))
        .andExpect(proof(jtis, "cached"))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    AccessGrant grant = client.refreshAccess("rt0", binding);

    server.verify();
    assertEquals("rt1", grant.getRefreshToken());
    assertEquals("DPoP", grant.getTokenType());
  }

  @Test
  public void refreshWithAStaleNonceIsRetriedOnce() {
    List<String> jtis = new ArrayList<>();
    store.put(ORIGIN, binding.thumbprint(), "stale");
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(proof(jtis, "stale"))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR)
                .header("DPoP-Nonce", "fresh"));
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(proof(jtis, "fresh"))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    client.refreshAccess("rt0", binding);

    server.verify();
    assertNotEquals(jtis.get(0), jtis.get(1));
  }

  @Test
  public void refreshWithTheWrongKeyIsReportedAsIs() {
    store.put(ORIGIN, binding.thumbprint(), "n");
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    "{\"error\":\"invalid_dpop_proof\","
                        + "\"error_description\":\"dpop thumbprint invalid for token\"}"));

    HttpClientErrorException e =
        assertThrows(HttpClientErrorException.class, () -> client.refreshAccess("rt0", binding));

    server.verify();
    assertTrue(e.getResponseBodyAsString().contains("invalid_dpop_proof"));
  }

  @Test
  public void refreshWithoutAProofIsRefusedByTheServer() {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(headerDoesNotExist("DPoP"))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    "{\"error\":\"invalid_request\","
                        + "\"error_description\":\"app requires proof of possession\"}"));

    HttpClientErrorException e =
        assertThrows(HttpClientErrorException.class, () -> client.refreshAccess("rt0"));

    assertTrue(e.getResponseBodyAsString().contains("proof of possession"));
  }

  @Test
  public void refreshRequiresABinding() {
    assertThrows(IllegalArgumentException.class, () -> client.refreshAccess("rt0", null));
  }

  // ---- revoke ---------------------------------------------------------------------------------

  @Test
  public void revokeSendsAProofAndAnswersTheNonceChallenge() {
    List<String> jtis = new ArrayList<>();
    server
        .expect(requestTo(REVOKE_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string("token=rt1"))
        .andExpect(proof(jtis, null))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR)
                .header("DPoP-Nonce", "nonce-1"));
    server
        .expect(requestTo(REVOKE_URL))
        .andExpect(content().string("token=rt1"))
        .andExpect(proof(jtis, "nonce-1"))
        .andRespond(withStatus(HttpStatus.OK));

    client.revokeToken("rt1", binding);

    server.verify();
    assertNotEquals(jtis.get(0), jtis.get(1));
  }

  @Test
  public void revokeAnswersTheFormEncodedNonceChallengeSalesforceSends() {
    // Checked live: the revoke endpoint answers in form encoding, not JSON
    List<String> jtis = new ArrayList<>();
    server
        .expect(requestTo(REVOKE_URL))
        .andExpect(proof(jtis, null))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(
                    "error=use_dpop_nonce&error_description=authorization%20server%20requires%20nonce%20in%20DPoP%20proof")
                .header("DPoP-Nonce", "nonce-1"));
    server
        .expect(requestTo(REVOKE_URL))
        .andExpect(proof(jtis, "nonce-1"))
        .andRespond(withStatus(HttpStatus.OK));

    client.revokeToken("rt1", binding);

    server.verify();
  }

  @Test
  public void revokeWithoutABindingStillSendsNoProof() {
    server
        .expect(requestTo(REVOKE_URL))
        .andExpect(header("Content-Type", "application/x-www-form-urlencoded"))
        .andExpect(headerDoesNotExist("DPoP"))
        .andRespond(withStatus(HttpStatus.OK));

    client.revokeToken("rt1");

    server.verify();
  }

  @Test
  public void revokeChecksItsArguments() {
    assertThrows(IllegalArgumentException.class, () -> client.revokeToken(" ", binding));
    assertThrows(IllegalArgumentException.class, () -> client.revokeToken("rt1", null));
    SalesforceOAuth2Client odd =
        new SalesforceOAuth2Client("id", "secret", AUTHORIZE_URL, ORIGIN + "/odd");
    assertThrows(IllegalStateException.class, () -> odd.revokeToken("rt1", binding));
  }

  @Test
  public void revokeErrorsAreNotHidden() {
    store.put(ORIGIN, binding.thumbprint(), "n");
    server
        .expect(requestTo(REVOKE_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body("error=unsupported_token_type"));

    HttpClientErrorException e =
        assertThrows(HttpClientErrorException.class, () -> client.revokeToken("rt1", binding));

    assertTrue(e.getResponseBodyAsString().contains("unsupported_token_type"));
  }
}
