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

import java.util.function.Consumer;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.DPoPTokenRequestInterceptor;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;

/**
 * Exchanges an authorization code for a DPoP-bound token. Set it on the authorization code grant of
 * {@code oauth2Login} or {@code oauth2Client}, together with {@link
 * DPoPAuthorizationRequestCustomizer} on the authorization request resolver.
 *
 * <p>The key is the one the login's authorization request carries, so the token is bound to the key
 * whose thumbprint was sent as {@code dpop_jkt}. The code exchange is signed and the server's nonce
 * challenge is answered once. On success the key is recorded against the refresh token in {@link
 * DPoPTokenBindings}, before the response goes back to Spring Security, so a later refresh can find
 * it. It fails closed: a response whose token type is not {@code DPoP} throws a {@link
 * DPoPException}.
 *
 * @author Jared Ottley
 */
public class DPoPAuthorizationCodeTokenResponseClient
    implements OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> {

  /** Where the keys of refresh tokens are recorded. */
  private final DPoPTokenBindings tokenBindings;

  /** Where the nonces from the token endpoint are kept. */
  private final DPoPNonceStore nonces;

  /** Adjusts the {@link RestClient} that sends the token requests. */
  private final Consumer<RestClient.Builder> customizer;

  /** Told about nonce challenges, refreshes and refused tokens. */
  private final DPoPObserver observer;

  /**
   * Creates the client.
   *
   * @param tokenBindings where the key of each refresh token is recorded
   * @param nonces where nonces are kept
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPAuthorizationCodeTokenResponseClient(
      DPoPTokenBindings tokenBindings, DPoPNonceStore nonces) {
    this(tokenBindings, nonces, builder -> {});
  }

  /**
   * Creates the client with a customizer for the {@link RestClient} that sends token requests, for
   * example to set timeouts.
   *
   * @param tokenBindings where the key of each refresh token is recorded
   * @param nonces where nonces are kept
   * @param customizer applied to the builder after the converters, error handler and DPoP
   *     interceptor are set
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPAuthorizationCodeTokenResponseClient(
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
  public DPoPAuthorizationCodeTokenResponseClient(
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
   * Exchanges the code.
   *
   * @param grantRequest the grant request
   * @return the token response; its access token has token type {@code DPoP}
   * @throws DPoPException if the login carries no key or the response is not a DPoP token
   * @throws org.springframework.security.oauth2.core.OAuth2AuthorizationException if the token
   *     endpoint returns an error other than the one nonce challenge
   */
  @Override
  public OAuth2AccessTokenResponse getTokenResponse(
      OAuth2AuthorizationCodeGrantRequest grantRequest) {
    DPoPBinding binding =
        DPoPAuthorizationRequestCustomizer.bindingOf(
            grantRequest.getAuthorizationExchange().getAuthorizationRequest());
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
    RestClientAuthorizationCodeTokenResponseClient delegate =
        new RestClientAuthorizationCodeTokenResponseClient();
    delegate.setRestClient(builder.build());
    OAuth2AccessTokenResponse response = delegate.getTokenResponse(grantRequest);
    OAuth2AccessToken.TokenType type = response.getAccessToken().getTokenType();
    if (!OAuth2AccessToken.TokenType.DPOP.equals(type)) {
      observer.failure(DPoPObserver.DPoPFailure.NOT_A_DPOP_TOKEN);
      throw new DPoPException(
          "A DPoP proof was sent but the token response has token type "
              + type.getValue()
              + ", not DPoP. Check that the app requires DPoP; the token was not accepted.");
    }
    if (response.getRefreshToken() != null) {
      tokenBindings.save(response.getRefreshToken().getTokenValue(), binding);
    }
    return response;
  }
}
