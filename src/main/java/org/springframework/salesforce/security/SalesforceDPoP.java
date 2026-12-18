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

import java.net.URI;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.salesforce.api.Salesforce;
import org.springframework.salesforce.api.impl.SalesforceTemplate;
import org.springframework.salesforce.dpop.CachingDPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceProbe;
import org.springframework.salesforce.dpop.DPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.DPoPProofFactory;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * Builds a {@link Salesforce} that makes DPoP-signed calls from an {@link OAuth2AuthorizedClient}
 * obtained with {@link DPoPClientCredentialsTokenResponseClient}.
 *
 * <p>Share the {@link DPoPBindings} and the {@link DPoPNonceStore} with the token response client:
 * the token is bound to the registration's key, and the nonce the token endpoint issued is reused
 * by the first REST call. Salesforce does not send nonces on REST responses, so when one is stale
 * (or unknown) a new one is obtained by sending a {@code client_credentials} request whose proof
 * has no nonce to the token endpoint, with the registration's client authentication, and reading
 * the nonce from the {@code 400 use_dpop_nonce} answer; no token is issued.
 *
 * <p>Spring Security's authorized client does not keep the token response's {@code instance_url},
 * so {@link #api(OAuth2AuthorizedClient)} uses the origin of the registration's token URI, which is
 * the org's My Domain URL when the registration points at it. Pass the instance URL explicitly to
 * {@link #api(OAuth2AuthorizedClient, String)} if the two differ.
 *
 * @author Jared Ottley
 */
public class SalesforceDPoP {

  /** Supplies the key of each registration. */
  private final DPoPBindings bindings;

  /** Where nonces are kept. */
  private final DPoPNonceStore nonces;

  /** Sends the nonce probes. */
  private final RestClient restClient;

  /** Told about nonce refreshes, missing keys and refused tokens. */
  private final DPoPObserver observer;

  /** The nonce provider of each registration, created on first use. */
  private final ConcurrentMap<String, CachingDPoPNonceProvider> providers =
      new ConcurrentHashMap<>();

  /**
   * Creates the factory.
   *
   * @param bindings supplies the key of each registration
   * @param nonces where nonces are kept; share it with the token response client
   * @throws IllegalArgumentException if an argument is missing
   */
  public SalesforceDPoP(DPoPBindings bindings, DPoPNonceStore nonces) {
    this(bindings, nonces, builder -> {});
  }

  /**
   * Creates the factory with a customizer for the {@link RestClient} that sends nonce probes, for
   * example to set timeouts.
   *
   * @param bindings supplies the key of each registration
   * @param nonces where nonces are kept
   * @param customizer applied to the builder before the client is built
   * @throws IllegalArgumentException if an argument is missing
   */
  public SalesforceDPoP(
      DPoPBindings bindings, DPoPNonceStore nonces, Consumer<RestClient.Builder> customizer) {
    this(bindings, nonces, customizer, DPoPObserver.NONE);
  }

  /**
   * Creates the factory with a customizer and an observer. The observer is given to every {@link
   * Salesforce} the factory builds.
   *
   * @param bindings supplies the key of each registration
   * @param nonces where nonces are kept
   * @param customizer applied to the builder before the client is built
   * @param observer told about nonce refreshes, missing keys and refused tokens
   * @throws IllegalArgumentException if an argument is missing
   */
  public SalesforceDPoP(
      DPoPBindings bindings,
      DPoPNonceStore nonces,
      Consumer<RestClient.Builder> customizer,
      DPoPObserver observer) {
    if (bindings == null || nonces == null || customizer == null || observer == null) {
      throw new IllegalArgumentException(
          "Bindings, a nonce store, a customizer and an observer are required");
    }
    this.observer = DPoPObserver.guarded(observer);
    this.bindings = bindings;
    this.nonces = nonces;
    RestClient.Builder builder = RestClient.builder();
    customizer.accept(builder);
    this.restClient = builder.build();
  }

  /**
   * Builds a {@link Salesforce} for the authorized client, using the origin of the registration's
   * token URI as the instance URL.
   *
   * @param client the authorized client, with a DPoP access token
   * @return the API
   * @throws DPoPException if the access token is not a DPoP token
   * @throws IllegalArgumentException if the client is missing
   */
  public Salesforce api(OAuth2AuthorizedClient client) {
    requireClient(client);
    String tokenUri = client.getClientRegistration().getProviderDetails().getTokenUri();
    return api(client, DPoPNonceStore.originOf(URI.create(tokenUri)));
  }

  /**
   * Builds a {@link Salesforce} for the authorized client and instance URL.
   *
   * @param client the authorized client, with a DPoP access token
   * @param instanceUrl the instance URL, which must be a My Domain URL for DPoP
   * @return the API
   * @throws DPoPException if the access token is not a DPoP token
   * @throws IllegalArgumentException if the client is missing
   */
  public Salesforce api(OAuth2AuthorizedClient client, String instanceUrl) {
    requireClient(client);
    return build(
        client,
        instanceUrl,
        bindings.forRegistration(client.getClientRegistration().getRegistrationId()));
  }

  /**
   * Builds a {@link Salesforce} for a user's authorized client (authorization code), using the
   * origin of the registration's token URI as the instance URL. The key is the one recorded for the
   * client's refresh token, not a per-registration key.
   *
   * @param client the authorized client, with a DPoP access token and a refresh token
   * @param tokenBindings where the key of each refresh token is recorded
   * @return the API
   * @throws DPoPException if the access token is not a DPoP token, the client has no refresh token,
   *     or no key is recorded for it; nothing is sent unsigned
   * @throws IllegalArgumentException if an argument is missing
   */
  public Salesforce userApi(OAuth2AuthorizedClient client, DPoPTokenBindings tokenBindings) {
    requireClient(client);
    String tokenUri = client.getClientRegistration().getProviderDetails().getTokenUri();
    return userApi(client, tokenBindings, DPoPNonceStore.originOf(URI.create(tokenUri)));
  }

  /**
   * Builds a {@link Salesforce} for a user's authorized client and instance URL.
   *
   * @param client the authorized client, with a DPoP access token and a refresh token
   * @param tokenBindings where the key of each refresh token is recorded
   * @param instanceUrl the instance URL, which must be a My Domain URL for DPoP
   * @return the API
   * @throws DPoPException if the access token is not a DPoP token, the client has no refresh token,
   *     or no key is recorded for it
   * @throws IllegalArgumentException if an argument is missing
   */
  public Salesforce userApi(
      OAuth2AuthorizedClient client, DPoPTokenBindings tokenBindings, String instanceUrl) {
    requireClient(client);
    if (tokenBindings == null) {
      throw new IllegalArgumentException("Token bindings are required");
    }
    if (client.getRefreshToken() == null) {
      throw new DPoPException(
          "The authorized client has no refresh token, so its DPoP key cannot be found."
              + " Request the refresh_token scope.");
    }
    DPoPBinding binding = tokenBindings.find(client.getRefreshToken().getTokenValue());
    if (binding == null) {
      observer.bindingMissing();
      throw new DPoPException(
          "No DPoP key is recorded for the client's refresh token; the user must log in again.");
    }
    return build(client, instanceUrl, binding);
  }

  /**
   * Returns the nonce provider of a registration, for signing requests that do not go through a
   * {@link Salesforce}, for example fetching a profile photo. It reuses the nonce the token
   * endpoint issued and obtains a new one when it is unknown or stale.
   *
   * @param registration the registration whose token endpoint issues the nonces
   * @return the provider, shared with the {@code Salesforce} objects built for the registration
   * @throws IllegalArgumentException if the registration is missing
   */
  public DPoPNonceProvider nonceProvider(ClientRegistration registration) {
    if (registration == null) {
      throw new IllegalArgumentException("A registration is required");
    }
    return providers.computeIfAbsent(
        registration.getRegistrationId(), key -> newProvider(registration));
  }

  /**
   * Builds the API once the key is known.
   *
   * @param client the authorized client
   * @param instanceUrl the instance URL
   * @param binding the key the token is bound to
   * @return the API
   * @throws DPoPException if the access token is not a DPoP token
   */
  private Salesforce build(OAuth2AuthorizedClient client, String instanceUrl, DPoPBinding binding) {
    OAuth2AccessToken token = client.getAccessToken();
    if (!OAuth2AccessToken.TokenType.DPOP.equals(token.getTokenType())) {
      observer.failure(DPoPObserver.DPoPFailure.NOT_A_DPOP_TOKEN);
      throw new DPoPException(
          "The access token has token type "
              + token.getTokenType().getValue()
              + ", not DPoP; it cannot be used for DPoP-signed calls.");
    }
    ClientRegistration registration = client.getClientRegistration();
    String id = registration.getRegistrationId();
    return new SalesforceTemplate(
        token.getTokenValue(),
        instanceUrl,
        binding,
        providers.computeIfAbsent(id, key -> newProvider(registration)),
        observer);
  }

  /**
   * Checks the authorized client.
   *
   * @param client the client
   * @throws IllegalArgumentException if it is missing
   */
  private static void requireClient(OAuth2AuthorizedClient client) {
    if (client == null) {
      throw new IllegalArgumentException("An authorized client is required");
    }
  }

  /**
   * Builds the nonce provider of a registration.
   *
   * @param registration the registration
   * @return a provider whose probe uses the registration's client authentication
   */
  private CachingDPoPNonceProvider newProvider(ClientRegistration registration) {
    URI tokenUri = URI.create(registration.getProviderDetails().getTokenUri());
    DPoPNonceProbe probe = (uri, proof) -> probe(registration, uri, proof);
    return new CachingDPoPNonceProvider(tokenUri, nonces, new DPoPProofFactory(), probe);
  }

  /**
   * Sends a {@code client_credentials} request with a proof that has no nonce and returns the nonce
   * from the challenge.
   *
   * @param registration the registration whose client authentication is used
   * @param tokenUri the token endpoint
   * @param proof the proof without a nonce
   * @return the nonce
   * @throws IllegalStateException if the endpoint did not answer with a nonce
   */
  private String probe(ClientRegistration registration, URI tokenUri, String proof) {
    MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
    form.add("grant_type", "client_credentials");
    boolean basic =
        ClientAuthenticationMethod.CLIENT_SECRET_BASIC.equals(
            registration.getClientAuthenticationMethod());
    if (!basic) {
      form.add("client_id", registration.getClientId());
      form.add("client_secret", registration.getClientSecret());
    }
    String nonce =
        restClient
            .post()
            .uri(tokenUri)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .headers(
                headers -> {
                  headers.set("DPoP", proof);
                  if (basic) {
                    headers.setBasicAuth(
                        registration.getClientId(), registration.getClientSecret());
                  }
                })
            .body(form)
            .exchange(
                (request, response) -> {
                  HttpHeaders headers = response.getHeaders();
                  return headers.getFirst("DPoP-Nonce");
                });
    if (nonce == null || nonce.isBlank()) {
      throw new IllegalStateException("The token endpoint did not answer with a DPoP nonce");
    }
    return nonce;
  }
}
