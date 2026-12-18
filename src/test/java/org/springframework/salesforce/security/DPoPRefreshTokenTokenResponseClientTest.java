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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.api.Salesforce;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

/**
 * Tests for {@link DPoPRefreshTokenTokenResponseClient}, {@link DPoPOAuth2AuthorizedClientService}
 * and {@link SalesforceDPoP#userApi}: the signed refresh with the key found by token, rotation,
 * failing closed, and forgetting dead tokens.
 *
 * @author Jared Ottley
 */
public class DPoPRefreshTokenTokenResponseClientTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPNonceStore nonces = new InMemoryDPoPNonceStore();

  private final InMemoryDPoPTokenBindings tokenBindings = new InMemoryDPoPTokenBindings();

  private final List<String> proofs = new ArrayList<>();

  private final DPoPBinding binding = DPoPBinding.generate();

  private MockRestServiceServer server;

  private RestTemplate template;

  private DPoPRefreshTokenTokenResponseClient client;

  @Before
  public void setUp() {
    template = new RestTemplate();
    server = MockRestServiceServer.bindTo(template).build();
    client =
        new DPoPRefreshTokenTokenResponseClient(
            tokenBindings, nonces, builder -> builder.requestFactory(template.getRequestFactory()));
    tokenBindings.save("rt1", binding);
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

  private static OAuth2AccessToken accessToken(OAuth2AccessToken.TokenType type) {
    return new OAuth2AccessToken(type, "at", Instant.now(), Instant.now().plusSeconds(3600));
  }

  private static OAuth2RefreshTokenGrantRequest grant(String refreshToken) {
    return new OAuth2RefreshTokenGrantRequest(
        registration(),
        accessToken(OAuth2AccessToken.TokenType.DPOP),
        new OAuth2RefreshToken(refreshToken, Instant.now()));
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

  private void expectToken(String tokenType, String refreshTokenJson) {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(
            withSuccess(
                "{\"access_token\":\"at2\",\"token_type\":\""
                    + tokenType
                    + "\",\"scope\":\"api\""
                    + refreshTokenJson
                    + "}",
                MediaType.APPLICATION_JSON));
  }

  private void expectError(String error, String description) {
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    "{\"error\":\"" + error + "\",\"error_description\":\"" + description + "\"}"));
  }

  private static JsonNode part(String jwt, int index) throws Exception {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[index]));
  }

  @Test
  public void aRefreshIsSignedWithTheKeyFoundByTokenAndTheKeyMovesToTheRotatedToken()
      throws Exception {
    expectChallenge("n1");
    expectToken("DPoP", ",\"refresh_token\":\"rt2\"");

    OAuth2AccessTokenResponse response = client.getTokenResponse(grant("rt1"));

    server.verify();
    assertEquals("at2", response.getAccessToken().getTokenValue());
    assertEquals("n1", part(proofs.get(1), 1).get("nonce").asText());
    assertEquals(binding.publicJwk().get("x"), part(proofs.get(1), 0).get("jwk").get("x").asText());
    assertEquals(binding.thumbprint(), tokenBindings.find("rt2").thumbprint());
    assertNull(tokenBindings.find("rt1"));
  }

  private final List<String> seen = new ArrayList<>();

  private DPoPObserver recorder() {
    return new DPoPObserver() {
      @Override
      public void nonceChallenge(String origin) {
        seen.add("nonceChallenge");
      }

      @Override
      public void tokenRefreshed() {
        seen.add("tokenRefreshed");
      }

      @Override
      public void bindingMissing() {
        seen.add("bindingMissing");
      }

      @Override
      public void reauthorizationRequired() {
        seen.add("reauthorizationRequired");
      }

      @Override
      public void failure(DPoPFailure kind) {
        seen.add("failure:" + kind);
      }
    };
  }

  private DPoPRefreshTokenTokenResponseClient observed() {
    return new DPoPRefreshTokenTokenResponseClient(
        tokenBindings,
        nonces,
        builder -> builder.requestFactory(template.getRequestFactory()),
        recorder());
  }

  @Test
  public void aRefreshIsReported() {
    expectChallenge("n1");
    expectToken("DPoP", ",\"refresh_token\":\"rt2\"");
    observed().getTokenResponse(grant("rt1"));
    assertEquals(List.of("nonceChallenge", "tokenRefreshed"), seen);
  }

  @Test
  public void aMissingKeyIsReported() {
    assertThrows(DPoPException.class, () -> observed().getTokenResponse(grant("other")));
    assertEquals(List.of("bindingMissing"), seen);
  }

  @Test
  public void aDeadGrantIsReportedButAnIpRestrictionIsNot() {
    expectError("invalid_grant", "IP restricted or invalid login hours");
    assertThrows(
        OAuth2AuthorizationException.class, () -> observed().getTokenResponse(grant("rt1")));
    assertEquals(List.of(), seen);
    server.reset();
    expectError("invalid_grant", "expired access/refresh token");
    assertThrows(
        OAuth2AuthorizationException.class, () -> observed().getTokenResponse(grant("rt1")));
    assertEquals(List.of("reauthorizationRequired"), seen);
  }

  @Test
  public void aGrantThatPredatesDPoPForgetsTheKeyAndIsReported() {
    expectError("invalid_request", "cannot bind an already unbound refresh token");
    assertThrows(
        OAuth2AuthorizationException.class, () -> observed().getTokenResponse(grant("rt1")));
    assertEquals(List.of("reauthorizationRequired"), seen);
  }

  @Test
  public void aBearerResponseIsReported() {
    expectChallenge("n1");
    expectToken("Bearer", ",\"refresh_token\":\"rt2\"");
    assertThrows(DPoPException.class, () -> observed().getTokenResponse(grant("rt1")));
    assertEquals(List.of("nonceChallenge", "failure:NOT_A_DPOP_TOKEN"), seen);
  }

  @Test
  public void aUserApiReportsAMissingKeyAndABearerToken() {
    SalesforceDPoP dpop =
        new SalesforceDPoP(new InMemoryDPoPBindings(), nonces, builder -> {}, recorder());
    assertThrows(
        DPoPException.class,
        () -> dpop.userApi(authorized("unknown", OAuth2AccessToken.TokenType.DPOP), tokenBindings));
    assertThrows(
        DPoPException.class,
        () -> dpop.userApi(authorized("rt1", OAuth2AccessToken.TokenType.BEARER), tokenBindings));
    assertEquals(List.of("bindingMissing", "failure:NOT_A_DPOP_TOKEN"), seen);
  }

  @Test
  public void aTokenWithoutRotationKeepsItsKey() {
    expectChallenge("n1");
    expectToken("DPoP", "");
    client.getTokenResponse(grant("rt1"));
    assertNotNull(tokenBindings.find("rt1"));
  }

  @Test
  public void anUnknownTokenSendsNothing() {
    DPoPException e =
        assertThrows(DPoPException.class, () -> client.getTokenResponse(grant("other")));
    server.verify();
    assertEquals(false, e.getMessage().contains("other"));
  }

  @Test
  public void aSecondUseOfARotatedTokenSendsNothing() {
    expectChallenge("n1");
    expectToken("DPoP", ",\"refresh_token\":\"rt2\"");
    client.getTokenResponse(grant("rt1"));
    assertThrows(DPoPException.class, () -> client.getTokenResponse(grant("rt1")));
    server.verify();
  }

  @Test
  public void aBearerResponseIsRejected() {
    expectChallenge("n1");
    expectToken("Bearer", ",\"refresh_token\":\"rt2\"");
    assertThrows(DPoPException.class, () -> client.getTokenResponse(grant("rt1")));
    assertNull(tokenBindings.find("rt2"));
  }

  @Test
  public void aDeadGrantForgetsTheKey() {
    expectError("invalid_grant", "expired access/refresh token");
    assertThrows(OAuth2AuthorizationException.class, () -> client.getTokenResponse(grant("rt1")));
    assertNull(tokenBindings.find("rt1"));
  }

  @Test
  public void anIpRestrictionKeepsTheKey() {
    expectError("invalid_grant", "IP restricted or invalid login hours");
    assertThrows(OAuth2AuthorizationException.class, () -> client.getTokenResponse(grant("rt1")));
    assertNotNull(tokenBindings.find("rt1"));
  }

  @Test
  public void otherErrorsKeepTheKey() {
    expectError("invalid_dpop_proof", "bad proof");
    assertThrows(OAuth2AuthorizationException.class, () -> client.getTokenResponse(grant("rt1")));
    assertNotNull(tokenBindings.find("rt1"));
  }

  @Test
  public void concurrentRefreshesOfOneTokenAreSerialized() throws Exception {
    // Slow the lookup so that, without the lock, both callers would find the key and both send.
    InMemoryDPoPTokenBindings slow =
        new InMemoryDPoPTokenBindings() {
          @Override
          public DPoPBinding find(String refreshToken) {
            DPoPBinding found = super.find(refreshToken);
            try {
              Thread.sleep(150);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return found;
          }
        };
    slow.save("rt1", binding);
    DPoPRefreshTokenTokenResponseClient serial =
        new DPoPRefreshTokenTokenResponseClient(
            slow, nonces, builder -> builder.requestFactory(template.getRequestFactory()));
    expectChallenge("n1");
    expectToken("DPoP", ",\"refresh_token\":\"rt2\"");

    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      List<java.util.concurrent.Future<Object>> results = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        results.add(
            pool.submit(
                () -> {
                  try {
                    return serial.getTokenResponse(grant("rt1"));
                  } catch (DPoPException e) {
                    return e;
                  }
                }));
      }
      int ok = 0;
      int refused = 0;
      for (java.util.concurrent.Future<Object> f : results) {
        if (f.get() instanceof OAuth2AccessTokenResponse) {
          ok++;
        } else {
          refused++;
        }
      }
      assertEquals(1, ok);
      assertEquals(1, refused);
      server.verify();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void argumentsAreRequired() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPRefreshTokenTokenResponseClient(null, nonces));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPRefreshTokenTokenResponseClient(tokenBindings, null));
  }

  private OAuth2AuthorizedClient authorized(String refreshToken, OAuth2AccessToken.TokenType type) {
    OAuth2RefreshToken rt =
        refreshToken == null ? null : new OAuth2RefreshToken(refreshToken, Instant.now());
    return new OAuth2AuthorizedClient(registration(), "user", accessToken(type), rt);
  }

  @Test
  public void removingAnAuthorizedClientForgetsItsKey() {
    InMemoryOAuth2AuthorizedClientService delegate =
        new InMemoryOAuth2AuthorizedClientService(
            new InMemoryClientRegistrationRepository(registration()));
    DPoPOAuth2AuthorizedClientService service =
        new DPoPOAuth2AuthorizedClientService(delegate, tokenBindings);
    OAuth2AuthorizedClient authorized = authorized("rt1", OAuth2AccessToken.TokenType.DPOP);
    service.saveAuthorizedClient(
        authorized,
        new org.springframework.security.authentication.TestingAuthenticationToken("user", "x"));
    assertNotNull(service.loadAuthorizedClient("sf", "user"));

    service.removeAuthorizedClient("sf", "user");

    assertNull(tokenBindings.find("rt1"));
    assertNull(service.loadAuthorizedClient("sf", "user"));
    service.removeAuthorizedClient("sf", "nobody");
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPOAuth2AuthorizedClientService(null, tokenBindings));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPOAuth2AuthorizedClientService(delegate, null));
  }

  @Test
  public void aUserApiSignsWithTheKeyOfTheRefreshToken() {
    SalesforceDPoP dpop = new SalesforceDPoP(new InMemoryDPoPBindings(), nonces);
    Salesforce api =
        dpop.userApi(authorized("rt1", OAuth2AccessToken.TokenType.DPOP), tokenBindings);
    assertNotNull(api);
    assertNotNull(
        dpop.userApi(authorized("rt1", OAuth2AccessToken.TokenType.DPOP), tokenBindings, ORIGIN));
  }

  @Test
  public void theNonceProviderOfARegistrationIsShared() {
    SalesforceDPoP dpop = new SalesforceDPoP(new InMemoryDPoPBindings(), nonces);
    assertEquals(dpop.nonceProvider(registration()), dpop.nonceProvider(registration()));
    assertThrows(IllegalArgumentException.class, () -> dpop.nonceProvider(null));
  }

  @Test
  public void aUserApiFailsClosed() {
    SalesforceDPoP dpop = new SalesforceDPoP(new InMemoryDPoPBindings(), nonces);
    assertThrows(
        DPoPException.class,
        () -> dpop.userApi(authorized(null, OAuth2AccessToken.TokenType.DPOP), tokenBindings));
    assertThrows(
        DPoPException.class,
        () -> dpop.userApi(authorized("unknown", OAuth2AccessToken.TokenType.DPOP), tokenBindings));
    assertThrows(
        DPoPException.class,
        () -> dpop.userApi(authorized("rt1", OAuth2AccessToken.TokenType.BEARER), tokenBindings));
    assertThrows(
        IllegalArgumentException.class,
        () -> dpop.userApi(authorized("rt1", OAuth2AccessToken.TokenType.DPOP), null, ORIGIN));
    assertThrows(IllegalArgumentException.class, () -> dpop.userApi(null, tokenBindings));
  }
}
