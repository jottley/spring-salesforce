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

import static org.hamcrest.Matchers.containsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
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
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.security.oauth2.client.endpoint.OAuth2ClientCredentialsGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

/**
 * Tests for {@link DPoPClientCredentialsTokenResponseClient}: the signed token request, the nonce
 * challenge, failing closed, and one key per registration.
 *
 * @author Jared Ottley
 */
public class DPoPClientCredentialsTokenResponseClientTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private static final String NONCE_ERROR = "{\"error\":\"use_dpop_nonce\"}";

  private static final String DPOP_TOKEN =
      "{\"access_token\":\"tok\",\"instance_url\":\""
          + ORIGIN
          + "\",\"token_type\":\"DPoP\",\"scope\":\"api\"}";

  private static final String BEARER_TOKEN =
      "{\"access_token\":\"tok\",\"token_type\":\"Bearer\",\"scope\":\"api\"}";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPNonceStore nonces = new InMemoryDPoPNonceStore();

  private final DPoPBindings bindings = new InMemoryDPoPBindings();

  private final List<String> proofs = new ArrayList<>();

  private MockRestServiceServer server;

  private DPoPClientCredentialsTokenResponseClient client;

  @Before
  public void setUp() {
    RestTemplate template = new RestTemplate();
    server = MockRestServiceServer.bindTo(template).build();
    client =
        new DPoPClientCredentialsTokenResponseClient(
            bindings, nonces, builder -> builder.requestFactory(template.getRequestFactory()));
  }

  private static ClientRegistration registration(String id) {
    return ClientRegistration.withRegistrationId(id)
        .clientId("id")
        .clientSecret("secret")
        .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
        .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
        .tokenUri(TOKEN_URL)
        .scope("api")
        .build();
  }

  private void expectChallenge(String nonce) {
    HttpHeaders headers = new HttpHeaders();
    headers.set("DPoP-Nonce", nonce);
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR));
  }

  private void expectToken(String body) {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andExpect(content().string(containsString("grant_type=client_credentials")))
        .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
  }

  private static JsonNode part(String proof, int index) throws Exception {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(proof.split("\\.")[index]));
  }

  @Test
  public void challengeRetryAndADPoPToken() throws Exception {
    expectChallenge("n1");
    expectToken(DPOP_TOKEN);

    OAuth2AccessTokenResponse response =
        client.getTokenResponse(new OAuth2ClientCredentialsGrantRequest(registration("sf")));

    server.verify();
    assertEquals(OAuth2AccessToken.TokenType.DPOP, response.getAccessToken().getTokenType());
    assertEquals("tok", response.getAccessToken().getTokenValue());
    assertEquals(2, proofs.size());
    assertEquals("n1", part(proofs.get(1), 1).get("nonce").asText());
    assertNotEquals(part(proofs.get(0), 1).get("jti"), part(proofs.get(1), 1).get("jti"));
    DPoPBinding binding = bindings.forRegistration("sf");
    assertEquals("n1", nonces.get(ORIGIN, binding.thumbprint()));
  }

  @Test
  public void aBearerTokenFailsClosed() {
    expectChallenge("n1");
    expectToken(BEARER_TOKEN);

    DPoPException e =
        assertThrows(
            DPoPException.class,
            () ->
                client.getTokenResponse(
                    new OAuth2ClientCredentialsGrantRequest(registration("sf"))));

    assertTrue(e.getMessage().contains("not DPoP"));
  }

  @Test
  public void otherErrorsAreOAuthExceptions() {
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"invalid_client\"}"));

    assertThrows(
        OAuth2AuthorizationException.class,
        () -> client.getTokenResponse(new OAuth2ClientCredentialsGrantRequest(registration("sf"))));
  }

  @Test
  public void eachRegistrationSignsWithItsOwnKey() throws Exception {
    expectToken(DPOP_TOKEN);
    expectToken(DPOP_TOKEN);
    expectToken(DPOP_TOKEN);

    client.getTokenResponse(new OAuth2ClientCredentialsGrantRequest(registration("a")));
    client.getTokenResponse(new OAuth2ClientCredentialsGrantRequest(registration("b")));
    client.getTokenResponse(new OAuth2ClientCredentialsGrantRequest(registration("a")));

    server.verify();
    String keyA = part(proofs.get(0), 0).get("jwk").toString();
    String keyB = part(proofs.get(1), 0).get("jwk").toString();
    assertNotEquals(keyA, keyB);
    assertEquals(keyA, part(proofs.get(2), 0).get("jwk").toString());
  }

  @Test
  public void constructorRequiresItsArguments() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPClientCredentialsTokenResponseClient(null, nonces));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPClientCredentialsTokenResponseClient(bindings, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPClientCredentialsTokenResponseClient(bindings, nonces, null));
  }
}
