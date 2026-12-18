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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.salesforce.connect.DPoPRefreshCoordinator;
import org.springframework.salesforce.connect.DPoPRefreshStore.Credential;
import org.springframework.salesforce.connect.InMemoryDPoPRefreshStore;
import org.springframework.salesforce.connect.SalesforceOAuth2Client;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPClientHttpRequestInterceptor;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * The promise that no token, key, proof or nonce reaches a log line, an exception message or a
 * {@code toString()}: distinctive values are planted and driven through every flow, on success and
 * on every failure path, and the library's output is searched for them. A guard, not a proof: it
 * can only find the values it plants.
 *
 * @author Jared Ottley
 */
public class DPoPNoSecretsTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";
  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";
  private static final String REVOKE_URL = ORIGIN + "/services/oauth2/revoke";
  private static final String LIMITS_URL = ORIGIN + "/services/data/v68.0/limits";

  private static final String ACCESS = "SECRET-ACCESS-7f3a9c";
  private static final String REFRESH = "SECRET-REFRESH-91bc4d";
  private static final String ROTATED = "SECRET-ROTATED-55de02";
  private static final String CLIENT_SECRET = "SECRET-CLIENTSECRET-0a1b2c";
  private static final String NONCE = "SECRET-NONCE-c0de11";

  private final DPoPBinding binding = DPoPBinding.generate();

  /** Everything the library said: log lines, exception messages and toString values. */
  private final StringBuilder seen = new StringBuilder();

  /** Every proof sent, which must never be logged. */
  private final List<String> proofs = new ArrayList<>();

  /** Captures what the library logs; the appender is declared in logback-test.xml. */
  public static class Capture extends AppenderBase<ILoggingEvent> {
    static final List<ILoggingEvent> EVENTS = new CopyOnWriteArrayList<>();

    /** Creates the appender. */
    public Capture() {}

    @Override
    protected void append(ILoggingEvent event) {
      EVENTS.add(event);
    }
  }

  @Before
  public void clearLogs() {
    Capture.EVENTS.clear();
  }

  private boolean dirty;

  /** A mock server refuses new expectations once it has served a request. */
  private void prepare(MockRestServiceServer server) {
    if (dirty) {
      server.reset();
      dirty = false;
    }
  }

  /** Runs a scenario, recording what any exception says. */
  private void run(Runnable scenario) {
    dirty = true;
    try {
      scenario.run();
    } catch (RuntimeException e) {
      for (Throwable t = e; t != null; t = t.getCause()) {
        seen.append(t).append('\n').append(t.getMessage()).append('\n');
        if (t instanceof HttpClientErrorException h) {
          // The response body is Salesforce's, so it is allowed to appear in the message
          seen.append(h.getStatusText()).append('\n');
        }
        if (t.getCause() == t) {
          break;
        }
      }
    }
  }

  private static String tokenJson(String type, String access, String refresh) {
    return "{\"access_token\":\""
        + access
        + "\",\"refresh_token\":\""
        + refresh
        + "\",\"token_type\":\""
        + type
        + "\",\"scope\":\"api refresh_token\",\"instance_url\":\""
        + ORIGIN
        + "\"}";
  }

  private void expectChallenge(MockRestServiceServer server, String url) {
    prepare(server);
    HttpHeaders headers = new HttpHeaders();
    headers.set("DPoP-Nonce", NONCE);
    server
        .expect(requestTo(url))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"use_dpop_nonce\"}"));
  }

  private void expectJson(
      MockRestServiceServer server, String url, HttpStatus status, String body) {
    prepare(server);
    server
        .expect(requestTo(url))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
  }

  // ---- the native client -----------------------------------------------------------------------

  private void nativeFlows() {
    DPoPNonceStore store = new InMemoryDPoPNonceStore();
    SalesforceOAuth2Client client =
        new SalesforceOAuth2Client(
            "id", CLIENT_SECRET, ORIGIN + "/services/oauth2/authorize", TOKEN_URL, store);
    MockRestServiceServer server = MockRestServiceServer.createServer(client.getRestTemplate());

    expectChallenge(server, TOKEN_URL);
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("DPoP", ACCESS, REFRESH));
    run(() -> client.exchangeForAccess("the-code", "https://app/cb", "verifier", binding));

    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("DPoP", ACCESS, ROTATED));
    run(() -> client.refreshAccess(REFRESH, binding));

    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("Bearer", ACCESS, ROTATED));
    run(() -> client.refreshAccess(ROTATED, binding));

    expectJson(
        server,
        TOKEN_URL,
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"expired access/refresh token\"}");
    run(() -> client.refreshAccess(ROTATED, binding));

    expectJson(server, REVOKE_URL, HttpStatus.OK, "");
    run(() -> client.revokeToken(ROTATED, binding));
  }

  // ---- the coordinator -------------------------------------------------------------------------

  private void coordinatorFlows() {
    SalesforceOAuth2Client client =
        new SalesforceOAuth2Client(
            "id", CLIENT_SECRET, ORIGIN + "/services/oauth2/authorize", TOKEN_URL);
    MockRestServiceServer server = MockRestServiceServer.createServer(client.getRestTemplate());
    InMemoryDPoPRefreshStore store = new InMemoryDPoPRefreshStore();
    store.save("u", new Credential(REFRESH, binding, ORIGIN));
    DPoPRefreshCoordinator coordinator = new DPoPRefreshCoordinator(client, store);

    expectChallenge(server, TOKEN_URL);
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("DPoP", ACCESS, ROTATED));
    run(() -> coordinator.refresh("u"));

    run(() -> coordinator.refresh("nobody"));

    expectJson(
        server,
        TOKEN_URL,
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"expired access/refresh token\"}");
    run(() -> coordinator.refresh("u"));

    boolean[] down = {false};
    InMemoryDPoPRefreshStore failing =
        new InMemoryDPoPRefreshStore() {
          @Override
          public void save(String key, Credential credential) {
            if (down[0]) {
              throw new IllegalStateException("the store is down");
            }
            super.save(key, credential);
          }
        };
    failing.save("u", new Credential(REFRESH, binding, ORIGIN));
    down[0] = true;
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("DPoP", ACCESS, ROTATED));
    run(() -> new DPoPRefreshCoordinator(client, failing).refresh("u"));
  }

  // ---- the Spring Security clients -------------------------------------------------------------

  private ClientRegistration registration() {
    return ClientRegistration.withRegistrationId("sf")
        .clientId("key")
        .clientSecret(CLIENT_SECRET)
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .redirectUri("http://localhost/login/oauth2/code/sf")
        .scope("api", "refresh_token")
        .authorizationUri(ORIGIN + "/services/oauth2/authorize")
        .tokenUri(TOKEN_URL)
        .build();
  }

  private void springFlows() {
    InMemoryDPoPTokenBindings tokenBindings = new InMemoryDPoPTokenBindings();
    DPoPNonceStore nonces = new InMemoryDPoPNonceStore();
    RestTemplate template = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(template).build();
    java.util.function.Consumer<org.springframework.web.client.RestClient.Builder> http =
        builder -> builder.requestFactory(template.getRequestFactory());
    DPoPAuthorizationCodeTokenResponseClient code =
        new DPoPAuthorizationCodeTokenResponseClient(tokenBindings, nonces, http);
    DPoPRefreshTokenTokenResponseClient refresh =
        new DPoPRefreshTokenTokenResponseClient(tokenBindings, nonces, http);

    // The login: a request with a key, then the exchange
    DefaultOAuth2AuthorizationRequestResolver resolver =
        new DefaultOAuth2AuthorizationRequestResolver(
            new InMemoryClientRegistrationRepository(registration()), "/oauth2/authorization");
    resolver.setAuthorizationRequestCustomizer(
        new DPoPAuthorizationRequestCustomizer(Set.of("sf")));
    MockHttpServletRequest http1 = new MockHttpServletRequest("GET", "/oauth2/authorization/sf");
    http1.setServletPath("/oauth2/authorization/sf");
    OAuth2AuthorizationRequest request = resolver.resolve(http1);
    OAuth2AuthorizationResponse response =
        OAuth2AuthorizationResponse.success("the-code")
            .redirectUri("http://localhost/login/oauth2/code/sf")
            .state(request.getState())
            .build();
    OAuth2AuthorizationCodeGrantRequest grant =
        new OAuth2AuthorizationCodeGrantRequest(
            registration(), new OAuth2AuthorizationExchange(request, response));

    expectChallenge(server, TOKEN_URL);
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("DPoP", ACCESS, REFRESH));
    run(() -> code.getTokenResponse(grant));

    expectChallenge(server, TOKEN_URL);
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("Bearer", ACCESS, REFRESH));
    run(() -> code.getTokenResponse(grant));

    // Refresh: success (rotates), a token nobody knows, a Bearer answer, a dead grant
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("DPoP", ACCESS, ROTATED));
    run(() -> refresh.getTokenResponse(refreshGrant(REFRESH)));
    run(() -> refresh.getTokenResponse(refreshGrant("SECRET-UNKNOWN-REFRESH-aa11")));
    expectJson(server, TOKEN_URL, HttpStatus.OK, tokenJson("Bearer", ACCESS, "SECRET-NEXT-ee66"));
    run(() -> refresh.getTokenResponse(refreshGrant(ROTATED)));
    expectJson(
        server,
        TOKEN_URL,
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"expired access/refresh token\"}");
    run(() -> refresh.getTokenResponse(refreshGrant(ROTATED)));

    // The user API, with and without a key
    InMemoryDPoPTokenBindings known = new InMemoryDPoPTokenBindings();
    known.save(REFRESH, binding);
    SalesforceDPoP dpop = new SalesforceDPoP(new InMemoryDPoPBindings(), nonces);
    OAuth2AccessToken at =
        new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.DPOP, ACCESS, Instant.now(), Instant.now().plusSeconds(60));
    run(
        () ->
            dpop.userApi(
                new org.springframework.security.oauth2.client.OAuth2AuthorizedClient(
                    registration(), "u", at, new OAuth2RefreshToken(REFRESH, Instant.now())),
                new InMemoryDPoPTokenBindings()));
    seen.append(known).append('\n').append(binding).append('\n');
  }

  private OAuth2RefreshTokenGrantRequest refreshGrant(String refreshToken) {
    return new OAuth2RefreshTokenGrantRequest(
        registration(),
        new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.DPOP, ACCESS, Instant.now(), Instant.now().plusSeconds(60)),
        new OAuth2RefreshToken(refreshToken, Instant.now()));
  }

  // ---- REST ------------------------------------------------------------------------------------

  private void restFlows() {
    RestTemplate template = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(template).build();
    template
        .getInterceptors()
        .add(
            new DPoPClientHttpRequestInterceptor(
                ACCESS,
                binding,
                new org.springframework.salesforce.dpop.DPoPNonceProvider() {
                  @Override
                  public String current(URI uri, DPoPBinding b) {
                    return NONCE;
                  }

                  @Override
                  public String refresh(URI uri, DPoPBinding b) {
                    return NONCE + "-2";
                  }
                }));
    String rejected = "[{\"message\":\"Bad proof\",\"errorCode\":\"INVALID_AUTH_HEADER\"}]";
    expectJson(server, LIMITS_URL, HttpStatus.UNAUTHORIZED, rejected);
    expectJson(server, LIMITS_URL, HttpStatus.UNAUTHORIZED, rejected);
    run(() -> template.getForObject(LIMITS_URL, String.class));

    expectJson(server, LIMITS_URL, HttpStatus.UNAUTHORIZED, rejected);
    prepare(server);
    server
        .expect(requestTo(LIMITS_URL))
        .andExpect(request -> proofs.add(request.getHeaders().getFirst("DPoP")))
        .andRespond(withSuccess("{\"ok\":true}", MediaType.APPLICATION_JSON));
    run(() -> template.getForObject(LIMITS_URL, String.class));
  }

  // ---- the check -------------------------------------------------------------------------------

  @Test
  public void noSecretReachesALogAMessageOrAToString() {
    nativeFlows();
    coordinatorFlows();
    springFlows();
    restFlows();

    StringBuilder out = new StringBuilder(seen);
    for (ILoggingEvent event : Capture.EVENTS) {
      out.append(event.getFormattedMessage()).append('\n');
      for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
        out.append(t.getMessage()).append('\n');
      }
    }
    String everything = out.toString();

    assertTrue(
        "something must have been logged, or this test proves nothing", Capture.EVENTS.size() >= 5);
    for (String secret : List.of(ACCESS, REFRESH, ROTATED, CLIENT_SECRET, NONCE)) {
      assertFalse("leaked " + secret.substring(0, 14), everything.contains(secret));
    }
    assertFalse(
        "leaked the private key",
        everything.contains(Base64.getEncoder().encodeToString(binding.privateKeyPkcs8())));
    assertFalse(
        "leaked the private key",
        everything.contains(Base64.getUrlEncoder().encodeToString(binding.privateKeyPkcs8())));
    assertTrue("proofs were sent", proofs.size() > 10);
    for (String proof : proofs) {
      assertFalse("leaked a proof", everything.contains(proof));
      assertFalse(
          "leaked a proof signature",
          everything.contains(proof.substring(proof.lastIndexOf('.') + 1)));
    }
  }
}
