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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.connect.AccessGrant;
import org.springframework.salesforce.connect.DPoPReauthorizationRequiredException;
import org.springframework.salesforce.connect.DPoPRefreshCoordinator;
import org.springframework.salesforce.connect.DPoPRefreshStore.Credential;
import org.springframework.salesforce.connect.InMemoryDPoPRefreshStore;
import org.springframework.salesforce.connect.RotatedTokenNotPersistedException;
import org.springframework.salesforce.connect.SalesforceOAuth2Client;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPClientHttpRequestInterceptor;
import org.springframework.salesforce.dpop.DPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.DPoPObserver.DPoPFailure;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Tests for {@link DPoPObserver}: each event fires once at the right point, an observer that throws
 * never affects the work, and no argument is anything but an origin or an enum.
 *
 * @author Jared Ottley
 */
public class DPoPObserverTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private final List<String> seen = new ArrayList<>();

  private final DPoPBinding binding = DPoPBinding.generate();

  private DPoPObserver recorder() {
    return new DPoPObserver() {
      @Override
      public void nonceChallenge(String origin) {
        seen.add("nonceChallenge:" + origin);
      }

      @Override
      public void restNonceRefreshed(String origin) {
        seen.add("restNonceRefreshed:" + origin);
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

  @Test
  public void anObserverThatThrowsNeverBreaksTheCaller() {
    DPoPObserver throwing =
        new DPoPObserver() {
          @Override
          public void tokenRefreshed() {
            throw new IllegalStateException("boom");
          }

          @Override
          public void failure(DPoPFailure kind) {
            throw new IllegalStateException("boom");
          }
        };
    DPoPObserver guarded = DPoPObserver.guarded(throwing);
    guarded.tokenRefreshed();
    guarded.failure(DPoPFailure.NOT_A_DPOP_TOKEN);
    guarded.nonceChallenge(ORIGIN);
  }

  @Test
  public void guardingNothingGivesTheNoOpObserver() {
    assertSame(DPoPObserver.NONE, DPoPObserver.guarded(null));
    assertSame(DPoPObserver.NONE, DPoPObserver.guarded(DPoPObserver.NONE));
  }

  @Test
  public void severalObserversAreAllCalled() {
    List<String> second = new ArrayList<>();
    DPoPObserver other =
        new DPoPObserver() {
          @Override
          public void bindingMissing() {
            second.add("bindingMissing");
          }

          @Override
          public void nonceChallenge(String origin) {
            second.add("nonceChallenge");
          }

          @Override
          public void restNonceRefreshed(String origin) {
            second.add("restNonceRefreshed");
          }

          @Override
          public void tokenRefreshed() {
            second.add("tokenRefreshed");
          }

          @Override
          public void reauthorizationRequired() {
            second.add("reauthorizationRequired");
          }

          @Override
          public void failure(DPoPFailure kind) {
            second.add("failure");
          }
        };
    DPoPObserver all = DPoPObserver.all(recorder(), other);
    all.nonceChallenge(ORIGIN);
    all.restNonceRefreshed(ORIGIN);
    all.tokenRefreshed();
    all.bindingMissing();
    all.reauthorizationRequired();
    all.failure(DPoPFailure.REJECTED_AFTER_RETRY);

    assertEquals(6, seen.size());
    assertEquals(
        List.of(
            "nonceChallenge",
            "restNonceRefreshed",
            "tokenRefreshed",
            "bindingMissing",
            "reauthorizationRequired",
            "failure"),
        second);
  }

  @Test
  public void aRestCallThatIsRejectedAfterANewNonceIsReported() {
    RestTemplate template = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(template).build();
    int[] refreshes = {0};
    DPoPNonceProvider nonces =
        new DPoPNonceProvider() {
          @Override
          public String current(URI uri, DPoPBinding b) {
            return null;
          }

          @Override
          public String refresh(URI uri, DPoPBinding b) {
            return "n" + (++refreshes[0]);
          }
        };
    template
        .getInterceptors()
        .add(new DPoPClientHttpRequestInterceptor("at", binding, nonces, recorder()));
    String url = ORIGIN + "/services/data/v68.0/limits";
    String body = "[{\"message\":\"Bad proof\",\"errorCode\":\"INVALID_AUTH_HEADER\"}]";
    for (int i = 0; i < 2; i++) {
      server
          .expect(requestTo(url))
          .andExpect(method(HttpMethod.GET))
          .andRespond(
              withStatus(HttpStatus.UNAUTHORIZED)
                  .contentType(MediaType.APPLICATION_JSON)
                  .body(body));
    }

    assertThrows(HttpClientErrorException.class, () -> template.getForObject(url, String.class));

    server.verify();
    assertEquals(
        List.of(
            "restNonceRefreshed:" + ORIGIN,
            "restNonceRefreshed:" + ORIGIN,
            "failure:REJECTED_AFTER_RETRY"),
        seen);
  }

  /** A client whose refresh is scripted. */
  private class ScriptedClient extends SalesforceOAuth2Client {

    private final RuntimeException failure;

    ScriptedClient(RuntimeException failure) {
      super("id", "secret", ORIGIN + "/services/oauth2/authorize", TOKEN_URL);
      this.failure = failure;
      setDPoPObserver(recorder());
    }

    @Override
    public AccessGrant refreshAccess(String refreshToken, DPoPBinding b) {
      if (failure != null) {
        throw failure;
      }
      AccessGrant grant = new AccessGrant();
      grant.setAccessToken("at2");
      grant.setRefreshToken("rt2");
      grant.setTokenType("DPoP");
      return grant;
    }
  }

  private InMemoryDPoPRefreshStore store() {
    InMemoryDPoPRefreshStore store = new InMemoryDPoPRefreshStore();
    store.save("u", new Credential("rt1", binding, ORIGIN));
    return store;
  }

  @Test
  public void theCoordinatorReportsARefresh() {
    new DPoPRefreshCoordinator(new ScriptedClient(null), store()).refresh("u");
    assertEquals(List.of("tokenRefreshed"), seen);
  }

  @Test
  public void theCoordinatorReportsAMissingCredential() {
    assertThrows(
        org.springframework.salesforce.dpop.DPoPException.class,
        () -> new DPoPRefreshCoordinator(new ScriptedClient(null), store()).refresh("nobody"));
    assertEquals(List.of("bindingMissing"), seen);
  }

  @Test
  public void theCoordinatorReportsADeadGrant() {
    HttpClientErrorException dead =
        HttpClientErrorException.create(
            HttpStatus.BAD_REQUEST,
            "Bad Request",
            new HttpHeaders(),
            "{\"error\":\"invalid_grant\",\"error_description\":\"expired access/refresh token\"}"
                .getBytes(StandardCharsets.UTF_8),
            StandardCharsets.UTF_8);
    assertThrows(
        DPoPReauthorizationRequiredException.class,
        () -> new DPoPRefreshCoordinator(new ScriptedClient(dead), store()).refresh("u"));
    assertEquals(List.of("reauthorizationRequired"), seen);
  }

  @Test
  public void theCoordinatorReportsARotatedTokenThatCouldNotBeSaved() {
    InMemoryDPoPRefreshStore failing =
        new InMemoryDPoPRefreshStore() {
          @Override
          public void save(String key, Credential credential) {
            throw new IllegalStateException("disk full");
          }
        };
    Credential credential = new Credential("rt1", binding, ORIGIN);
    InMemoryDPoPRefreshStore loading =
        new InMemoryDPoPRefreshStore() {
          @Override
          public Credential load(String key) {
            return credential;
          }

          @Override
          public void save(String key, Credential c) {
            failing.save(key, c);
          }
        };
    assertThrows(
        RotatedTokenNotPersistedException.class,
        () -> new DPoPRefreshCoordinator(new ScriptedClient(null), loading).refresh("u"));
    assertEquals(List.of("tokenRefreshed", "failure:ROTATED_TOKEN_NOT_PERSISTED"), seen);
  }
}
