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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.DPoPTokenRequestInterceptor;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2ClientCredentialsGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;

/**
 * Gets DPoP-bound access tokens for the {@code client_credentials} grant. Set it on a {@code
 * ClientCredentialsOAuth2AuthorizedClientProvider} and Spring Security's authorized client manager
 * does the rest.
 *
 * <p>It wraps {@link RestClientClientCredentialsTokenResponseClient}, with a {@link RestClient}
 * whose {@link DPoPTokenRequestInterceptor} signs the token request with the registration's key and
 * answers the server's nonce challenge. It fails closed: a response whose token type is not {@code
 * DPoP} throws a {@link DPoPException}, because a Bearer token from an app that does not require
 * DPoP would silently lose the sender constraint.
 *
 * @author Jared Ottley
 */
public class DPoPClientCredentialsTokenResponseClient
    implements OAuth2AccessTokenResponseClient<OAuth2ClientCredentialsGrantRequest> {

  /** Supplies the key of each registration. */
  private final DPoPBindings bindings;

  /** Where the nonces from the token endpoint are kept. */
  private final DPoPNonceStore nonces;

  /** Adjusts the {@link RestClient} that sends the token requests, for example its timeouts. */
  private final Consumer<RestClient.Builder> customizer;

  /** Told about nonce challenges and refused tokens. */
  private final DPoPObserver observer;

  /** The delegate of each registration, created on first use. */
  private final ConcurrentMap<String, RestClientClientCredentialsTokenResponseClient> delegates =
      new ConcurrentHashMap<>();

  /**
   * Creates the client.
   *
   * @param bindings supplies the key of each registration
   * @param nonces where nonces are kept; share it with {@link SalesforceDPoP} so REST calls start
   *     with the nonce the token endpoint issued
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPClientCredentialsTokenResponseClient(DPoPBindings bindings, DPoPNonceStore nonces) {
    this(bindings, nonces, builder -> {});
  }

  /**
   * Creates the client with a customizer for the {@link RestClient} that sends token requests.
   *
   * @param bindings supplies the key of each registration
   * @param nonces where nonces are kept
   * @param customizer applied to the builder before the client is built, after the converters,
   *     error handler and DPoP interceptor are set
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPClientCredentialsTokenResponseClient(
      DPoPBindings bindings, DPoPNonceStore nonces, Consumer<RestClient.Builder> customizer) {
    this(bindings, nonces, customizer, DPoPObserver.NONE);
  }

  /**
   * Creates the client with a customizer and an observer.
   *
   * @param bindings supplies the key of each registration
   * @param nonces where nonces are kept
   * @param customizer applied to the builder after the converters, error handler and DPoP
   *     interceptor are set
   * @param observer told about nonce challenges and refused tokens
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPClientCredentialsTokenResponseClient(
      DPoPBindings bindings,
      DPoPNonceStore nonces,
      Consumer<RestClient.Builder> customizer,
      DPoPObserver observer) {
    if (bindings == null || nonces == null || customizer == null || observer == null) {
      throw new IllegalArgumentException(
          "Bindings, a nonce store, a customizer and an observer are required");
    }
    this.bindings = bindings;
    this.nonces = nonces;
    this.customizer = customizer;
    this.observer = DPoPObserver.guarded(observer);
  }

  /**
   * Requests a DPoP-bound token for the grant request's registration.
   *
   * @param grantRequest the grant request
   * @return the token response; its access token has token type {@code DPoP}
   * @throws DPoPException if the response is not a DPoP token
   * @throws org.springframework.security.oauth2.core.OAuth2AuthorizationException if the token
   *     endpoint returns an error other than the one nonce challenge
   */
  @Override
  public OAuth2AccessTokenResponse getTokenResponse(
      OAuth2ClientCredentialsGrantRequest grantRequest) {
    String registrationId = grantRequest.getClientRegistration().getRegistrationId();
    OAuth2AccessTokenResponse response =
        delegates.computeIfAbsent(registrationId, this::newDelegate).getTokenResponse(grantRequest);
    OAuth2AccessToken.TokenType type = response.getAccessToken().getTokenType();
    if (!OAuth2AccessToken.TokenType.DPOP.equals(type)) {
      observer.failure(DPoPObserver.DPoPFailure.NOT_A_DPOP_TOKEN);
      throw new DPoPException(
          "A DPoP proof was sent but the token response has token type "
              + type.getValue()
              + ", not DPoP. Check that the app requires DPoP; the token was not accepted.");
    }
    return response;
  }

  /**
   * Builds the delegate for a registration.
   *
   * @param registrationId the registration id
   * @return a client whose requests are signed with the registration's key
   */
  private RestClientClientCredentialsTokenResponseClient newDelegate(String registrationId) {
    DPoPBinding binding = bindings.forRegistration(registrationId);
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
    RestClientClientCredentialsTokenResponseClient delegate =
        new RestClientClientCredentialsTokenResponseClient();
    delegate.setRestClient(builder.build());
    return delegate;
  }
}
