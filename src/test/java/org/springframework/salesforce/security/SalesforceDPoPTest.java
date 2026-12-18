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
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.joor.Reflect;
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
import org.springframework.salesforce.dpop.DPoPProofFactory;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

/**
 * Tests for {@link SalesforceDPoP}: the signed REST call, the nonce refresh, and the whole path
 * through Spring Security's {@link AuthorizedClientServiceOAuth2AuthorizedClientManager}.
 *
 * @author Jared Ottley
 */
public class SalesforceDPoPTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private static final String LIMITS_URL = ORIGIN + "/services/data/v68.0/limits";

  private static final String NONCE_ERROR = "{\"error\":\"use_dpop_nonce\"}";

  private static final String INVALID_AUTH_HEADER =
      "[{\"message\":\"Bad proof\",\"errorCode\":\"INVALID_AUTH_HEADER\"}]";

  private static final String DPOP_TOKEN =
      "{\"access_token\":\"tok\",\"token_type\":\"DPoP\",\"scope\":\"api\",\"expires_in\":3600}";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final DPoPNonceStore nonces = new InMemoryDPoPNonceStore();

  private final DPoPBindings bindings = new InMemoryDPoPBindings();

  private final List<String> proofs = new ArrayList<>();

  private MockRestServiceServer tokenServer;

  private RestTemplate tokenTemplate;

  private SalesforceDPoP salesforceDPoP;

  @Before
  public void setUp() {
    tokenTemplate = new RestTemplate();
    tokenServer = MockRestServiceServer.bindTo(tokenTemplate).build();
    salesforceDPoP =
        new SalesforceDPoP(
            bindings, nonces, builder -> builder.requestFactory(tokenTemplate.getRequestFactory()));
  }

  private static ClientRegistration registration(ClientAuthenticationMethod method) {
    return ClientRegistration.withRegistrationId("sf")
        .clientId("id")
        .clientSecret("secret")
        .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
        .clientAuthenticationMethod(method)
        .tokenUri(TOKEN_URL)
        .scope("api")
        .build();
  }

  private static OAuth2AuthorizedClient authorized(
      ClientRegistration registration, OAuth2AccessToken.TokenType type) {
    OAuth2AccessToken token =
        new OAuth2AccessToken(type, "tok", Instant.now(), Instant.now().plusSeconds(3600));
    return new OAuth2AuthorizedClient(registration, "app", token);
  }

  private static OAuth2AuthorizedClient dpopClient() {
    return authorized(
        registration(ClientAuthenticationMethod.CLIENT_SECRET_POST),
        OAuth2AccessToken.TokenType.DPOP);
  }

  private static RestTemplate restTemplateOf(Salesforce api) {
    return Reflect.on(api).call("getRestTemplate").get();
  }

  private static JsonNode claims(String proof) throws Exception {
    return MAPPER.readTree(Base64.getUrlDecoder().decode(proof.split("\\.")[1]));
  }

  private static HttpHeaders nonceHeader(String nonce) {
    HttpHeaders headers = new HttpHeaders();
    headers.set("DPoP-Nonce", nonce);
    return headers;
  }

  private void expectChallenge(String nonce) {
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .headers(nonceHeader(nonce))
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR));
  }

  private void expectProbe(String nonce, String formContains) {
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string(containsString("grant_type=client_credentials")))
        .andExpect(content().string(containsString(formContains)))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .headers(nonceHeader(nonce))
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR));
  }

  @Test
  public void restCallIsSignedWithTheStoredNonce() throws Exception {
    DPoPBinding binding = bindings.forRegistration("sf");
    nonces.put(ORIGIN, binding.thumbprint(), "n1");
    Salesforce api = salesforceDPoP.api(dpopClient());
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    rest.expect(requestTo(LIMITS_URL))
        .andExpect(header("Authorization", "DPoP tok"))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    restTemplateOf(api).getForObject(LIMITS_URL, String.class);

    rest.verify();
    tokenServer.verify();
    JsonNode claims = claims(proofs.get(0));
    assertEquals("GET", claims.get("htm").asText());
    assertEquals(LIMITS_URL, claims.get("htu").asText());
    assertEquals("n1", claims.get("nonce").asText());
    assertEquals(DPoPProofFactory.accessTokenHash("tok"), claims.get("ath").asText());
  }

  @Test
  public void staleNonceCausesOneProbeAndOneRetry() throws Exception {
    DPoPBinding binding = bindings.forRegistration("sf");
    nonces.put(ORIGIN, binding.thumbprint(), "stale");
    Salesforce api = salesforceDPoP.api(dpopClient());
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    rest.expect(requestTo(LIMITS_URL))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(
            withStatus(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(INVALID_AUTH_HEADER));
    expectProbe("fresh", "client_secret=secret");
    rest.expect(requestTo(LIMITS_URL))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    restTemplateOf(api).getForObject(LIMITS_URL, String.class);

    rest.verify();
    tokenServer.verify();
    assertEquals("stale", claims(proofs.get(0)).get("nonce").asText());
    assertFalse(claims(proofs.get(1)).has("nonce"));
    assertEquals("fresh", claims(proofs.get(2)).get("nonce").asText());
  }

  @Test
  public void unknownNonceIsFetchedBeforeTheFirstCall() throws Exception {
    Salesforce api = salesforceDPoP.api(dpopClient());
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    expectProbe("first", "client_id=id");
    rest.expect(requestTo(LIMITS_URL))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    restTemplateOf(api).getForObject(LIMITS_URL, String.class);

    rest.verify();
    tokenServer.verify();
    assertEquals("first", claims(proofs.get(1)).get("nonce").asText());
  }

  @Test
  public void basicAuthRegistrationsAuthenticateTheProbeWithBasic() {
    OAuth2AuthorizedClient client =
        authorized(
            registration(ClientAuthenticationMethod.CLIENT_SECRET_BASIC),
            OAuth2AccessToken.TokenType.DPOP);
    Salesforce api = salesforceDPoP.api(client);
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    String basic =
        "Basic " + Base64.getEncoder().encodeToString("id:secret".getBytes(StandardCharsets.UTF_8));
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andExpect(header("Authorization", basic))
        .andExpect(content().string(not(containsString("client_secret"))))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .headers(nonceHeader("n"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(NONCE_ERROR));
    rest.expect(requestTo(LIMITS_URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    restTemplateOf(api).getForObject(LIMITS_URL, String.class);

    tokenServer.verify();
    rest.verify();
  }

  @Test
  public void probeThatGetsNoNonceFailsClosed() {
    Salesforce api = salesforceDPoP.api(dpopClient());
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"invalid_client\"}"));

    assertThrows(
        DPoPException.class, () -> restTemplateOf(api).getForObject(LIMITS_URL, String.class));
    tokenServer.verify();
    rest.verify();
  }

  @Test
  public void explicitInstanceUrlIsUsed() {
    String instance = "https://other.my.salesforce.com";
    String url = instance + "/services/data/v68.0/limits";
    DPoPBinding binding = bindings.forRegistration("sf");
    nonces.put(ORIGIN, binding.thumbprint(), "n1");
    Salesforce api = salesforceDPoP.api(dpopClient(), instance);
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    rest.expect(requestTo(url)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    restTemplateOf(api).getForObject(url, String.class);

    rest.verify();
    assertNotNull(api.limitsOperations());
  }

  @Test
  public void aBearerTokenIsRefused() {
    OAuth2AuthorizedClient bearer =
        authorized(
            registration(ClientAuthenticationMethod.CLIENT_SECRET_POST),
            OAuth2AccessToken.TokenType.BEARER);

    assertThrows(DPoPException.class, () -> salesforceDPoP.api(bearer));
  }

  @Test
  public void argumentsAreRequired() {
    assertThrows(IllegalArgumentException.class, () -> salesforceDPoP.api(null));
    assertThrows(IllegalArgumentException.class, () -> new SalesforceDPoP(null, nonces));
    assertThrows(IllegalArgumentException.class, () -> new SalesforceDPoP(bindings, null));
    assertThrows(IllegalArgumentException.class, () -> new SalesforceDPoP(bindings, nonces, null));
  }

  /**
   * Authorizes through Spring Security's manager, calls the REST API with the token, and authorizes
   * again: the unexpired token is reused and no second token request is made.
   */
  @Test
  public void endToEndThroughTheAuthorizedClientManager() throws Exception {
    ClientRegistration registration = registration(ClientAuthenticationMethod.CLIENT_SECRET_POST);
    InMemoryClientRegistrationRepository repository =
        new InMemoryClientRegistrationRepository(registration);
    DPoPClientCredentialsTokenResponseClient tokens =
        new DPoPClientCredentialsTokenResponseClient(
            bindings, nonces, builder -> builder.requestFactory(tokenTemplate.getRequestFactory()));
    AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
        new AuthorizedClientServiceOAuth2AuthorizedClientManager(
            repository, new InMemoryOAuth2AuthorizedClientService(repository));
    manager.setAuthorizedClientProvider(
        OAuth2AuthorizedClientProviderBuilder.builder()
            .clientCredentials(c -> c.accessTokenResponseClient(tokens))
            .build());
    OAuth2AuthorizeRequest request =
        OAuth2AuthorizeRequest.withClientRegistrationId("sf").principal("app").build();

    // token request: the nonce challenge, then the token
    expectChallenge("n1");
    tokenServer
        .expect(requestTo(TOKEN_URL))
        .andRespond(withSuccess(DPOP_TOKEN, MediaType.APPLICATION_JSON));

    OAuth2AuthorizedClient client = manager.authorize(request);

    assertNotNull(client);
    assertEquals(OAuth2AccessToken.TokenType.DPOP, client.getAccessToken().getTokenType());
    Salesforce api = salesforceDPoP.api(client);
    MockRestServiceServer rest = MockRestServiceServer.createServer(restTemplateOf(api));
    rest.expect(requestTo(LIMITS_URL))
        .andExpect(header("Authorization", "DPoP tok"))
        .andExpect(sent -> proofs.add(sent.getHeaders().getFirst("DPoP")))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
    restTemplateOf(api).getForObject(LIMITS_URL, String.class);

    rest.verify();
    // the nonce the token endpoint issued was reused, so no probe was needed
    assertEquals("n1", claims(proofs.get(0)).get("nonce").asText());

    OAuth2AuthorizedClient again = manager.authorize(request);
    tokenServer.verify();
    assertEquals(client.getAccessToken().getTokenValue(), again.getAccessToken().getTokenValue());
  }
}
