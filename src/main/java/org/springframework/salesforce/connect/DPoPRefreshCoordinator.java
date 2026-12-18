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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.salesforce.connect.DPoPRefreshStore.Credential;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Refreshes a DPoP-bound session safely under refresh token rotation. For each refresh it takes a
 * lock for the key, loads the credential, refreshes, and <b>saves the rotated refresh token before
 * returning</b> the new access token, so a crash or a concurrent caller never holds a token that
 * Salesforce has already retired.
 *
 * <p>Salesforce revokes the whole token family when a rotated-out refresh token is replayed, so two
 * refreshes for one key must never overlap. The lock here is <b>in-process only</b>: if several
 * application instances can refresh the same key, guard it with a lock of your own (a database row
 * lock, for instance) around {@link #refresh(String)}.
 *
 * @author Jared Ottley
 */
public class DPoPRefreshCoordinator {

  /** Logs events at debug level, never a token, key, proof or nonce. */
  private static final Logger log = LoggerFactory.getLogger(DPoPRefreshCoordinator.class);

  /** Parses error bodies. */
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The client that talks to the token endpoint. */
  private final SalesforceOAuth2Client client;

  /** Where credentials are kept. */
  private final DPoPRefreshStore store;

  /** The lock of each key that is being refreshed, with the number of threads using it. */
  private final Map<String, Entry> locks = new HashMap<>();

  /** A lock and the number of threads that hold or wait for it. */
  private static final class Entry {

    /** The lock. */
    private final ReentrantLock lock = new ReentrantLock();

    /** Threads that hold or wait for the lock; guarded by the map's monitor. */
    private int users;

    /** Creates an unused entry. */
    private Entry() {
      // nothing to set up
    }
  }

  /**
   * Creates a coordinator.
   *
   * @param client the OAuth2 client of the connected app
   * @param store where credentials are kept
   */
  public DPoPRefreshCoordinator(SalesforceOAuth2Client client, DPoPRefreshStore store) {
    if (client == null || store == null) {
      throw new IllegalArgumentException("A client and a store are required");
    }
    this.client = client;
    this.store = store;
  }

  /**
   * Refreshes the access token of a user or session.
   *
   * <p>If Salesforce answers {@code invalid_grant} the credential is invalidated and the user has
   * to authorize again.
   *
   * @param key the user or session key used with the store
   * @return the token response; its refresh token has already been saved
   * @throws DPoPException if the store holds no credential for the key
   * @throws DPoPReauthorizationRequiredException if the refresh token is expired, revoked or was
   *     replayed
   * @throws RotatedTokenNotPersistedException if the refresh worked but the store failed to save
   *     the rotated token; the exception carries the grant
   */
  public AccessGrant refresh(String key) {
    Entry entry = acquire(key);
    try {
      Credential credential = store.load(key);
      if (credential == null) {
        log.debug("No DPoP credential is stored for the key");
        client.dpopObserver().bindingMissing();
        throw new DPoPException("No DPoP credential is stored for this key");
      }
      AccessGrant grant;
      try {
        grant = client.refreshAccess(credential.refreshToken(), credential.binding());
      } catch (HttpClientErrorException e) {
        boolean legacy = isLegacyGrant(e);
        if (!legacy && !isDeadGrant(e)) {
          throw e;
        }
        store.invalidate(key);
        log.debug("The refresh token no longer works; the credential was invalidated");
        client.dpopObserver().reauthorizationRequired();
        if (legacy) {
          throw new DPoPReauthorizationRequiredException(
              "The stored grant predates DPoP: its refresh token was issued as a Bearer token and"
                  + " cannot be bound to a key; the user must authorize again",
              e);
        }
        throw new DPoPReauthorizationRequiredException(
            "The refresh token no longer works (expired, revoked or reused after rotation: "
                + "Salesforce does not say which); the user must authorize again",
            e);
      }
      // Without rotation Salesforce sends no new refresh token: keep the old one
      String next = grant.getRefreshToken();
      client.dpopObserver().tokenRefreshed();
      Credential updated =
          new Credential(
              next == null || next.isBlank() ? credential.refreshToken() : next,
              credential.binding(),
              grant.getInstanceUrl() != null ? grant.getInstanceUrl() : credential.instanceUrl());
      try {
        store.save(key, updated);
      } catch (RuntimeException e) {
        log.debug("The rotated refresh token could not be saved: {}", e.getClass().getName());
        client.dpopObserver().failure(DPoPObserver.DPoPFailure.ROTATED_TOKEN_NOT_PERSISTED);
        throw new RotatedTokenNotPersistedException(grant, e);
      }
      return grant;
    } finally {
      release(key, entry);
    }
  }

  /**
   * Tells whether Salesforce refused to bind a refresh token that was issued before DPoP was
   * required: a 400 {@code invalid_request} whose description says the token is already unbound
   * (checked live). Such a grant cannot be converted; the user has to authorize again.
   *
   * @param e the failure
   * @return whether the stored grant predates DPoP
   */
  private static boolean isLegacyGrant(HttpClientErrorException e) {
    if (e.getStatusCode().value() != 400) {
      return false;
    }
    try {
      JsonNode body = MAPPER.readTree(e.getResponseBodyAsString());
      return "invalid_request".equals(body.path("error").asText())
          && body.path("error_description").asText().contains("unbound refresh token");
    } catch (java.io.IOException | RuntimeException ignored) {
      return false;
    }
  }

  /**
   * Tells whether a token endpoint failure is {@code invalid_grant}: a 400 with that error. The
   * DPoP requests use the default error handling, so it arrives as an HTTP exception. A grant
   * refused for IP restrictions or login hours is not dead, so that description is excluded.
   *
   * @param e the failure
   * @return whether the refresh token no longer works
   */
  private static boolean isDeadGrant(HttpClientErrorException e) {
    if (e.getStatusCode().value() != 400) {
      return false;
    }
    try {
      JsonNode body = MAPPER.readTree(e.getResponseBodyAsString());
      return "invalid_grant".equals(body.path("error").asText())
          && !"IP restricted or invalid login hours"
              .equals(body.path("error_description").asText());
    } catch (java.io.IOException | RuntimeException ignored) {
      return false;
    }
  }

  /**
   * Takes the lock of a key, waiting for any refresh already running for it.
   *
   * @param key the key
   * @return the entry whose lock is held
   */
  private Entry acquire(String key) {
    Entry entry;
    synchronized (locks) {
      entry = locks.computeIfAbsent(key, k -> new Entry());
      entry.users++;
    }
    entry.lock.lock();
    return entry;
  }

  /**
   * Releases the lock of a key and forgets it when nobody else uses it.
   *
   * @param key the key
   * @param entry the entry returned by {@link #acquire(String)}
   */
  private void release(String key, Entry entry) {
    entry.lock.unlock();
    synchronized (locks) {
      if (--entry.users == 0) {
        locks.remove(key);
      }
    }
  }
}
