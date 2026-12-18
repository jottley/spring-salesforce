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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.salesforce.connect.DPoPRefreshStore.Credential;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Tests for {@link DPoPRefreshCoordinator}, {@link InMemoryDPoPRefreshStore} and the credential
 * record.
 *
 * @author Jared Ottley
 */
public class DPoPRefreshCoordinatorTest {

  private static final String ORIGIN = "https://mydomain.my.salesforce.com";

  private static final String TOKEN_URL = ORIGIN + "/services/oauth2/token";

  private final DPoPBinding binding = DPoPBinding.generate();

  private final List<String> events = Collections.synchronizedList(new ArrayList<>());

  private final ExecutorService pool = Executors.newFixedThreadPool(4);

  /** A client whose refresh is scripted and counts down a rotation chain rt0, rt1, rt2... */
  private class ScriptedClient extends SalesforceOAuth2Client {

    private int calls;

    ScriptedClient() {
      super("id", "secret", ORIGIN + "/services/oauth2/authorize", TOKEN_URL);
    }

    @Override
    public synchronized AccessGrant refreshAccess(String refreshToken, DPoPBinding b) {
      events.add("refresh:" + refreshToken);
      assertSame(binding, b);
      AccessGrant grant = new AccessGrant();
      grant.setAccessToken("at" + (++calls));
      grant.setRefreshToken("rt" + calls);
      grant.setTokenType("DPoP");
      return grant;
    }
  }

  private final InMemoryDPoPRefreshStore store = new InMemoryDPoPRefreshStore();

  @Before
  public void setUp() {
    store.save("u", new Credential("rt0", binding, ORIGIN));
  }

  @After
  public void tearDown() {
    pool.shutdownNow();
  }

  @Test
  public void theRotatedTokenIsSavedBeforeTheGrantIsReturned() {
    DPoPRefreshStore recording =
        new InMemoryDPoPRefreshStore() {
          @Override
          public void save(String key, Credential credential) {
            events.add("save:" + credential.refreshToken());
            super.save(key, credential);
          }
        };
    recording.save("u", new Credential("rt0", binding, ORIGIN));
    events.clear();

    AccessGrant grant = new DPoPRefreshCoordinator(new ScriptedClient(), recording).refresh("u");
    events.add("returned");

    assertEquals("at1", grant.getAccessToken());
    assertEquals(List.of("refresh:rt0", "save:rt1", "returned"), events);
    assertEquals("rt1", recording.load("u").refreshToken());
  }

  @Test
  public void aSecondRefreshUsesTheTokenTheFirstSaved() {
    DPoPRefreshCoordinator coordinator = new DPoPRefreshCoordinator(new ScriptedClient(), store);

    coordinator.refresh("u");
    coordinator.refresh("u");

    assertEquals(List.of("refresh:rt0", "refresh:rt1"), events);
    assertEquals("rt2", store.load("u").refreshToken());
  }

  @Test
  public void concurrentRefreshesForOneKeyRunOneAfterTheOther() throws Exception {
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean overlap = new AtomicBoolean();
    AtomicBoolean running = new AtomicBoolean();
    ScriptedClient slow =
        new ScriptedClient() {
          @Override
          public AccessGrant refreshAccess(String refreshToken, DPoPBinding b) {
            if (!running.compareAndSet(false, true)) {
              overlap.set(true);
            }
            inside.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            try {
              return super.refreshAccess(refreshToken, b);
            } finally {
              running.set(false);
            }
          }
        };
    DPoPRefreshCoordinator coordinator = new DPoPRefreshCoordinator(slow, store);

    Future<AccessGrant> first = pool.submit(() -> coordinator.refresh("u"));
    assertTrue(inside.await(5, TimeUnit.SECONDS));
    Future<AccessGrant> second = pool.submit(() -> coordinator.refresh("u"));
    Thread.sleep(150);
    release.countDown();
    first.get(5, TimeUnit.SECONDS);
    second.get(5, TimeUnit.SECONDS);

    assertTrue("refreshes must not overlap", !overlap.get());
    assertEquals(List.of("refresh:rt0", "refresh:rt1"), events);
  }

  @Test
  public void differentKeysDoNotBlockEachOther() throws Exception {
    store.save("v", new Credential("rtv", binding, ORIGIN));
    CountDownLatch uInside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ScriptedClient client =
        new ScriptedClient() {
          @Override
          public AccessGrant refreshAccess(String refreshToken, DPoPBinding b) {
            if (refreshToken.equals("rt0")) {
              uInside.countDown();
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return super.refreshAccess(refreshToken, b);
          }
        };
    DPoPRefreshCoordinator coordinator = new DPoPRefreshCoordinator(client, store);

    Future<AccessGrant> u = pool.submit(() -> coordinator.refresh("u"));
    assertTrue(uInside.await(5, TimeUnit.SECONDS));
    // v completes while u is still held
    assertNotNull(pool.submit(() -> coordinator.refresh("v")).get(2, TimeUnit.SECONDS));
    release.countDown();
    u.get(5, TimeUnit.SECONDS);
  }

  @Test
  public void aSaveFailureSurfacesTheGrant() {
    DPoPRefreshStore failing =
        new InMemoryDPoPRefreshStore() {
          @Override
          public void save(String key, Credential credential) {
            if (credential.refreshToken().equals("rt1")) {
              throw new IllegalStateException("disk full");
            }
            super.save(key, credential);
          }
        };
    failing.save("u", new Credential("rt0", binding, ORIGIN));

    RotatedTokenNotPersistedException e =
        assertThrows(
            RotatedTokenNotPersistedException.class,
            () -> new DPoPRefreshCoordinator(new ScriptedClient(), failing).refresh("u"));

    assertEquals("rt1", e.getGrant().getRefreshToken());
    assertEquals("at1", e.getGrant().getAccessToken());
    assertTrue(e.getCause() instanceof IllegalStateException);
    assertTrue(!e.getMessage().contains("rt1"));
  }

  @Test
  public void aMissingCredentialIsReported() {
    assertThrows(
        DPoPException.class,
        () -> new DPoPRefreshCoordinator(new ScriptedClient(), store).refresh("nobody"));
    assertTrue(events.isEmpty());
  }

  @Test
  public void withoutRotationTheOldTokenIsKept() {
    SalesforceOAuth2Client noRotation =
        new SalesforceOAuth2Client("id", "secret", ORIGIN + "/a", TOKEN_URL) {
          @Override
          public AccessGrant refreshAccess(String refreshToken, DPoPBinding b) {
            AccessGrant grant = new AccessGrant();
            grant.setAccessToken("at");
            grant.setTokenType("DPoP");
            return grant;
          }
        };

    new DPoPRefreshCoordinator(noRotation, store).refresh("u");

    assertEquals("rt0", store.load("u").refreshToken());
    assertEquals(ORIGIN, store.load("u").instanceUrl());
  }

  // ---- invalid_grant, through the real client ---------------------------------------------------

  private HttpClientErrorException refreshFailing(HttpStatus status, String body) {
    SalesforceOAuth2Client real =
        new SalesforceOAuth2Client("id", "secret", ORIGIN + "/a", TOKEN_URL);
    MockRestServiceServer server = MockRestServiceServer.createServer(real.getRestTemplate());
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
    return assertThrows(
        HttpClientErrorException.class, () -> new DPoPRefreshCoordinator(real, store).refresh("u"));
  }

  @Test
  public void invalidGrantInvalidatesAndAsksForReauthorization() {
    SalesforceOAuth2Client real =
        new SalesforceOAuth2Client("id", "secret", ORIGIN + "/a", TOKEN_URL);
    MockRestServiceServer server = MockRestServiceServer.createServer(real.getRestTemplate());
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"invalid_grant\",\"error_description\":\"expired\"}"));

    DPoPReauthorizationRequiredException e =
        assertThrows(
            DPoPReauthorizationRequiredException.class,
            () -> new DPoPRefreshCoordinator(real, store).refresh("u"));

    assertNull(store.load("u"));
    assertTrue(e.getMessage().contains("expired, revoked or reused"));
    assertTrue(e.getCause() instanceof HttpClientErrorException);
    assertTrue(!e.getMessage().contains("rt0"));
  }

  @Test
  public void aGrantThatPredatesDPoPAsksForReauthorizationWithItsOwnMessage() {
    SalesforceOAuth2Client real =
        new SalesforceOAuth2Client("id", "secret", ORIGIN + "/a", TOKEN_URL);
    MockRestServiceServer server = MockRestServiceServer.createServer(real.getRestTemplate());
    // The answer Salesforce gave live for a Bearer refresh token after "Require DPoP" was turned on
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    "{\"error\":\"invalid_request\",\"error_description\":\"cannot bind an already unbound refresh token\"}"));

    DPoPReauthorizationRequiredException e =
        assertThrows(
            DPoPReauthorizationRequiredException.class,
            () -> new DPoPRefreshCoordinator(real, store).refresh("u"));

    assertNull(store.load("u"));
    assertTrue(e.getMessage().contains("predates DPoP"));
  }

  @Test
  public void otherFailuresKeepTheCredential() {
    refreshFailing(HttpStatus.BAD_REQUEST, "{\"error\":\"invalid_dpop_proof\"}");
    assertEquals("rt0", store.load("u").refreshToken());

    refreshFailing(HttpStatus.BAD_REQUEST, "{\"error\":\"invalid_client\"}");
    assertEquals("rt0", store.load("u").refreshToken());

    refreshFailing(
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"IP restricted or invalid login hours\"}");
    assertEquals("rt0", store.load("u").refreshToken());

    refreshFailing(HttpStatus.UNAUTHORIZED, "{\"error\":\"invalid_grant\"}");
    assertEquals("rt0", store.load("u").refreshToken());

    refreshFailing(HttpStatus.BAD_REQUEST, "not json");
    assertEquals("rt0", store.load("u").refreshToken());
  }

  @Test
  public void aReplayedRotatedOutTokenIsDeadAndNotRetried() {
    // rt0 was rotated to rt1; the server now answers invalid_grant for rt0
    SalesforceOAuth2Client real =
        new SalesforceOAuth2Client("id", "secret", ORIGIN + "/a", TOKEN_URL);
    MockRestServiceServer server = MockRestServiceServer.createServer(real.getRestTemplate());
    server
        .expect(requestTo(TOKEN_URL))
        .andRespond(
            withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    "{\"error\":\"invalid_grant\",\"error_description\":\"expired access/refresh token\"}"));
    DPoPRefreshCoordinator coordinator = new DPoPRefreshCoordinator(real, store);

    assertThrows(DPoPReauthorizationRequiredException.class, () -> coordinator.refresh("u"));
    // the store is empty now, so a second call never reaches the server
    assertThrows(DPoPException.class, () -> coordinator.refresh("u"));
    server.verify();
  }

  // ---- restart ----------------------------------------------------------------------------------

  @Test
  public void aRestartedProcessRefreshesWithTheRestoredKey() {
    byte[] privateKey = binding.privateKeyPkcs8();
    byte[] publicKey = binding.publicKeyX509();
    DPoPBinding restored = DPoPBinding.of(privateKey, publicKey);
    InMemoryDPoPRefreshStore reloaded = new InMemoryDPoPRefreshStore();
    reloaded.save("u", new Credential("rt0", restored, ORIGIN));

    SalesforceOAuth2Client real =
        new SalesforceOAuth2Client("id", "secret", ORIGIN + "/a", TOKEN_URL);
    MockRestServiceServer server = MockRestServiceServer.createServer(real.getRestTemplate());
    server
        .expect(requestTo(TOKEN_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().string(org.hamcrest.Matchers.containsString("refresh_token=rt0")))
        .andRespond(
            request -> {
              assertTrue(request.getHeaders().getFirst("DPoP") != null);
              return withSuccess(
                      "{\"access_token\":\"at\",\"refresh_token\":\"rt1\",\"token_type\":\"DPoP\"}",
                      MediaType.APPLICATION_JSON)
                  .createResponse(request);
            });

    AccessGrant grant = new DPoPRefreshCoordinator(real, reloaded).refresh("u");

    assertEquals("at", grant.getAccessToken());
    assertEquals("rt1", reloaded.load("u").refreshToken());
    assertEquals(binding.thumbprint(), reloaded.load("u").binding().thumbprint());
    server.verify();
  }

  // ---- store and record -------------------------------------------------------------------------

  @Test
  public void theInMemoryStoreSavesLoadsAndInvalidates() {
    InMemoryDPoPRefreshStore s = new InMemoryDPoPRefreshStore();
    assertNull(s.load("x"));
    Credential c = new Credential("t", binding, null);
    s.save("x", c);
    assertSame(c, s.load("x"));
    s.invalidate("x");
    assertNull(s.load("x"));
  }

  @Test
  public void aCredentialNeedsATokenAndAKeyAndShowsNoSecrets() {
    assertThrows(IllegalArgumentException.class, () -> new Credential(" ", binding, null));
    assertThrows(IllegalArgumentException.class, () -> new Credential(null, binding, null));
    assertThrows(IllegalArgumentException.class, () -> new Credential("t", null, null));
    assertTrue(!new Credential("secret-rt", binding, ORIGIN).toString().contains("secret-rt"));
  }

  @Test
  public void theCoordinatorNeedsAClientAndAStore() {
    assertThrows(IllegalArgumentException.class, () -> new DPoPRefreshCoordinator(null, store));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DPoPRefreshCoordinator(new ScriptedClient(), null));
  }
}
