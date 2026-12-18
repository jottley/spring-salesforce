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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
import java.util.Set;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

/**
 * Tests for {@link DPoPAuthorizationCodeTokenResponseClient}: the signed code exchange with the
 * login's key, the nonce challenge, recording the key against the refresh token, failing closed.
 *
 * @author Jared Ottley
 */
public class DPoPAuthorizationCodeTokenResponseClientTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPNonceStore nonces = new InMemoryDPoPNonceStore();

  private final InMemoryDPoPTokenBindings tokenBindings = new InMemoryDPoPTokenBindings();

  private final List<String> proofs = new ArrayList<>();

  private MockRestServiceServer server;

  private DPoPAuthorizationCodeTokenResponseClient client;

  @Before
  public void setUp() {
    RestTemplate template = new RestTemplate();
    server = MockRestServiceServer.bindTo(template).build();
    client =
        new DPoPAuthorizationCodeTokenResponseClient(
            tokenBindings, nonces, builder -> builder.requestFactory(template.getRequestFactory()));
  }

  private static ClientRegistration registration() {
    return ClientRegistration.withRegistrationId("sf")
        .clientId("key")
        .clientSecret("secret")
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .redirectUri("http://localhost/login/oauth2/code/sf")
        .scope("api", "refresh_token")
        .authorizationUri(ORIGIN + "/services/oauth2/authorize")
        .tokenUri(TOKEN_URL)
        .build();
  }

  private static OAuth2AuthorizationCodeGrantRequest grant(boolean withKey) {
    ClientRegistration registration = registration();
    OAuth2AuthorizationRequest request;
    if (withKey) {
      DefaultOAuth2AuthorizationRequestResolver resolver =
          new DefaultOAuth2AuthorizationRequestResolver(
              new InMemoryClientRegistrationRepository(registration), "/oauth2/authorization");
      resolver.setAuthorizationRequestCustomizer(
          new DPoPAuthorizationRequestCustomizer(Set.of("sf")));
      MockHttpServletRequest http = new MockHttpServletRequest("GET", "/oauth2/authorization/sf");
      http.setServletPath("/oauth2/authorization/sf");
      request = resolver.resolve(http);
    } else {
      request =
          OAuth2AuthorizationRequest.authorizationCode()
              .authorizationUri(ORIGIN + "/services/oauth2/authorize")
              .clientId("key")
              .redirectUri("http://localhost/login/oauth2/code/sf")
              .state("s")
              .build();
    }
    OAuth2AuthorizationResponse response =
        OAuth2AuthorizationResponse.success("the-code")
            .redirectUri("http://localhost/login/oauth2/code/sf")
            .state(request.getState())
            .build();
    return new OAuth2AuthorizationCodeGrantRequest(
        registration, new OAuth2AuthorizationExchange(request, response));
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
                .body("{\"error\":\"use_dpop_nonce\"}"));
  }

  private void expectToken(String tokenType) {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(
            withSuccess(
                "{\"access_token\":\"at\",\"refresh_token\":\"rt1\",\"token_type\":\""
                    + tokenType
                    + "\",\"scope\":\"api refresh_token\"}",
                MediaType.APPLICATION_JSON));
  }

  private static JsonNode part(String jwt, int index) throws Exception {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[index]));
  }

  @Test
  public void theCodeIsExchangedWithTheLoginKeyAndTheKeyIsRemembered() throws Exception {
    OAuth2AuthorizationCodeGrantRequest grant = grant(true);
    DPoPBinding expected =
        DPoPAuthorizationRequestCustomizer.bindingOf(
            grant.getAuthorizationExchange().getAuthorizationRequest());
    expectChallenge("n1");
    expectToken("DPoP");

    OAuth2AccessTokenResponse response = client.getTokenResponse(grant);

    server.verify();
    assertEquals("DPoP", response.getAccessToken().getTokenType().getValue());
    assertEquals(2, proofs.size());
    assertNull(part(proofs.get(0), 1).get("nonce"));
    assertEquals("n1", part(proofs.get(1), 1).get("nonce").asText());
    assertEquals(
        expected.publicJwk().get("x"), part(proofs.get(1), 0).get("jwk").get("x").asText());
    assertEquals(expected.thumbprint(), tokenBindings.find("rt1").thumbprint());
  }

  @Test
  public void aBearerResponseIsRejectedAndNothingIsRemembered() {
    expectToken("Bearer");
    assertThrows(DPoPException.class, () -> client.getTokenResponse(grant(true)));
    assertNull(tokenBindings.find("rt1"));
  }

  @Test
  public void aNonceChallengeAndARefusedTokenAreReported() {
    List<String> seen = new ArrayList<>();
    DPoPObserver recorder =
        new DPoPObserver() {
          @Override
          public void nonceChallenge(String origin) {
            seen.add("nonceChallenge");
          }

          @Override
          public void failure(DPoPFailure kind) {
            seen.add("failure:" + kind);
          }
        };
    RestTemplate other = new RestTemplate();
    MockRestServiceServer otherServer = MockRestServiceServer.bindTo(other).build();
    DPoPAuthorizationCodeTokenResponseClient observed =
        new DPoPAuthorizationCodeTokenResponseClient(
            tokenBindings,
            nonces,
            builder -> builder.requestFactory(other.getRequestFactory()),
            recorder);
    HttpHeaders headers = new HttpHeaders();
    headers.set("DPoP-Nonce", "n1");
    otherServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"use_dpop_nonce\"}"));
    otherServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withSuccess(
                "{\"access_token\":\"at\",\"token_type\":\"Bearer\",\"scope\":\"api\"}",
                MediaType.APPLICATION_JSON));

    assertThrows(DPoPException.class, () -> observed.getTokenResponse(grant(true)));

    assertEquals(List.of("nonceChallenge", "failure:NOT_A_DPOP_TOKEN"), seen);
  }

  @Test
  public void aLoginWithoutAKeyIsNotSentUnsigned() {
    assertThrows(DPoPException.class, () -> client.getTokenResponse(grant(false)));
    server.verify();
  }

  @Test
  public void argumentsAreRequired() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPAuthorizationCodeTokenResponseClient(null, nonces));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPAuthorizationCodeTokenResponseClient(tokenBindings, null));
    assertNotNull(client);
  }
}
