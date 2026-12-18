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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.DPoPTokenRequestInterceptor;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;

/**
 * Refreshes a DPoP-bound token. Set it on a {@code RefreshTokenOAuth2AuthorizedClientProvider}.
 *
 * <p>Spring's refresh request does not say which user it is for, so the key is found by refresh
 * token in {@link DPoPTokenBindings}. If none is recorded nothing is sent, because an unsigned
 * refresh of a bound token fails and an unknown token may already have been rotated.
 *
 * <p>Refresh token rotation makes concurrent refreshes with one token dangerous: a second use of
 * the old token after Salesforce's short grace window revokes the whole family. Refreshes of one
 * token are therefore serialized (in this process only; a multi-instance deployment needs its own
 * lock). The token the first refresh used is forgotten once the rotated one is recorded, so a
 * waiting caller with the old token fails with a {@link DPoPException} instead of reusing it.
 *
 * <p>An {@code invalid_grant} answer (expired, revoked or reused; not the IP restriction variant)
 * forgets the key, and the {@link OAuth2AuthorizationException} is rethrown: the user has to log in
 * again.
 *
 * @author Jared Ottley
 */
public class DPoPRefreshTokenTokenResponseClient
    implements OAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> {

  /** Logs events at debug level, never a token, key, proof or nonce. */
  private static final Logger log =
      LoggerFactory.getLogger(DPoPRefreshTokenTokenResponseClient.class);

  /** The description Salesforce gives for an {@code invalid_grant} that is not a dead token. */
  private static final String IP_RESTRICTED = "IP restricted or invalid login hours";

  /** Where the keys of refresh tokens are recorded. */
  private final DPoPTokenBindings tokenBindings;

  /** Where the nonces from the token endpoint are kept. */
  private final DPoPNonceStore nonces;

  /** Adjusts the {@link RestClient} that sends the token requests. */
  private final Consumer<RestClient.Builder> customizer;

  /** Told about nonce challenges, refreshes and refused tokens. */
  private final DPoPObserver observer;

  /** The lock of each refresh token in use, by digest. */
  private final Map<String, Entry> locks = new HashMap<>();

  /** A lock and the number of callers using it, so unused entries can be removed. */
  private static final class Entry {

    /** The lock. */
    private final ReentrantLock lock = new ReentrantLock();

    /** Callers holding or waiting for the lock. */
    private int users;

    /** Creates an entry. */
    private Entry() {}
  }

  /**
   * Creates the client.
   *
   * @param tokenBindings where the key of each refresh token is recorded
   * @param nonces where nonces are kept
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPRefreshTokenTokenResponseClient(
      DPoPTokenBindings tokenBindings, DPoPNonceStore nonces) {
    this(tokenBindings, nonces, builder -> {});
  }

  /**
   * Creates the client with a customizer for the {@link RestClient} that sends token requests.
   *
   * @param tokenBindings where the key of each refresh token is recorded
   * @param nonces where nonces are kept
   * @param customizer applied to the builder after the converters, error handler and DPoP
   *     interceptor are set
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPRefreshTokenTokenResponseClient(
      DPoPTokenBindings tokenBindings,
      DPoPNonceStore nonces,
      Consumer<RestClient.Builder> customizer) {
    this(tokenBindings, nonces, customizer, DPoPObserver.NONE);
  }

  /**
   * Creates the client with a customizer and an observer.
   *
   * @param tokenBindings where the key of each refresh token is recorded
   * @param nonces where nonces are kept
   * @param customizer applied to the builder after the converters, error handler and DPoP
   *     interceptor are set
   * @param observer told about nonce challenges, refreshes and refused tokens
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPRefreshTokenTokenResponseClient(
      DPoPTokenBindings tokenBindings,
      DPoPNonceStore nonces,
      Consumer<RestClient.Builder> customizer,
      DPoPObserver observer) {
    if (tokenBindings == null || nonces == null || customizer == null || observer == null) {
      throw new IllegalArgumentException(
          "Token bindings, a nonce store, a customizer and an observer are required");
    }
    this.tokenBindings = tokenBindings;
    this.nonces = nonces;
    this.customizer = customizer;
    this.observer = DPoPObserver.guarded(observer);
  }

  /**
   * Refreshes the token.
   *
   * @param grantRequest the grant request
   * @return the token response; its access token has token type {@code DPoP}
   * @throws DPoPException if no key is recorded for the refresh token or the response is not a DPoP
   *     token
   * @throws OAuth2AuthorizationException if the token endpoint returns an error other than the one
   *     nonce challenge
   */
  @Override
  public OAuth2AccessTokenResponse getTokenResponse(OAuth2RefreshTokenGrantRequest grantRequest) {
    String refreshToken = grantRequest.getRefreshToken().getTokenValue();
    String digest = DPoPTokenBindings.digest(refreshToken);
    Entry entry = acquire(digest);
    entry.lock.lock();
    try {
      DPoPBinding binding = tokenBindings.find(refreshToken);
      if (binding == null) {
        log.debug("No DPoP key is recorded for the refresh token; nothing was sent");
        observer.bindingMissing();
        throw new DPoPException(
            "No DPoP key is recorded for this refresh token. It may already have been rotated or"
                + " revoked; the user must log in again.");
      }
      return refresh(grantRequest, refreshToken, binding);
    } finally {
      entry.lock.unlock();
      release(digest, entry);
    }
  }

  /**
   * Sends the signed refresh and records the outcome.
   *
   * @param grantRequest the grant request
   * @param refreshToken the refresh token being used
   * @param binding its key
   * @return the response
   */
  private OAuth2AccessTokenResponse refresh(
      OAuth2RefreshTokenGrantRequest grantRequest, String refreshToken, DPoPBinding binding) {
    ClientHttpRequestInterceptor interceptor =
        new DPoPTokenRequestInterceptor(binding, nonces, observer);
    RestClient.Builder builder =
        RestClient.builder()
            .configureMessageConverters(
                converters ->
                    converters
                        .addCustomConverter(new FormHttpMessageConverter())
                        .addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
            .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
            .requestInterceptor(interceptor);
    customizer.accept(builder);
    RestClientRefreshTokenTokenResponseClient delegate =
        new RestClientRefreshTokenTokenResponseClient();
    delegate.setRestClient(builder.build());
    OAuth2AccessTokenResponse response;
    try {
      response = delegate.getTokenResponse(grantRequest);
    } catch (OAuth2AuthorizationException e) {
      if (isDeadGrant(e)) {
        tokenBindings.remove(refreshToken);
        log.debug("The refresh token no longer works; its key was forgotten");
        observer.reauthorizationRequired();
      }
      throw e;
    }
    OAuth2AccessToken.TokenType type = response.getAccessToken().getTokenType();
    if (!OAuth2AccessToken.TokenType.DPOP.equals(type)) {
      observer.failure(DPoPObserver.DPoPFailure.NOT_A_DPOP_TOKEN);
      throw new DPoPException(
          "A DPoP proof was sent but the token response has token type "
              + type.getValue()
              + ", not DPoP. The token was not accepted.");
    }
    observer.tokenRefreshed();
    OAuth2RefreshToken rotated = response.getRefreshToken();
    if (rotated != null && !rotated.getTokenValue().equals(refreshToken)) {
      tokenBindings.save(rotated.getTokenValue(), binding);
      tokenBindings.remove(refreshToken);
    }
    return response;
  }

  /**
   * Tells whether an error means the grant is gone for good.
   *
   * @param e the error
   * @return {@code true} for {@code invalid_grant} other than the IP restriction variant, and for a
   *     grant that predates DPoP
   */
  private static boolean isDeadGrant(OAuth2AuthorizationException e) {
    String description = e.getError().getDescription();
    if ("invalid_request".equals(e.getError().getErrorCode())) {
      // A grant issued before DPoP was required cannot be bound to a key (checked live)
      return description != null && description.contains("unbound refresh token");
    }
    return "invalid_grant".equals(e.getError().getErrorCode())
        && !IP_RESTRICTED.equals(description);
  }

  /**
   * Gets the lock of a token and counts the caller as a user.
   *
   * @param key the token digest
   * @return the entry
   */
  private Entry acquire(String key) {
    synchronized (locks) {
      Entry entry = locks.computeIfAbsent(key, k -> new Entry());
      entry.users++;
      return entry;
    }
  }

  /**
   * Ends a caller's use of a lock and drops the entry when nobody uses it.
   *
   * @param key the token digest
   * @param entry the entry
   */
  private void release(String key, Entry entry) {
    synchronized (locks) {
      if (--entry.users == 0) {
        locks.remove(key, entry);
      }
    }
  }
}
