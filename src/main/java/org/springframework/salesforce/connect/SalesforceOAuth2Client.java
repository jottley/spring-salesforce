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

import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPProofFactory;
import org.springframework.salesforce.dpop.InMemoryDPoPNonceStore;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Salesforce OAuth2 client built on Spring's {@link RestTemplate}.
 *
 * <p>Handles the Salesforce-specific parts of the OAuth2 flows, including capturing the {@code
 * instance_url} from the token response.
 *
 * @author Umut Utkan
 * @author Jared Ottley
 */
public class SalesforceOAuth2Client {

  /** Name of the request header that carries the DPoP proof. */
  private static final String DPOP_HEADER = "DPoP";

  /** Name of the response header that carries a DPoP nonce. */
  private static final String NONCE_HEADER = "DPoP-Nonce";

  /** The token type of a DPoP-bound token. */
  private static final String DPOP_TOKEN_TYPE = "DPoP";

  /** The connected app consumer key. */
  private final String clientId;

  /** The connected app consumer secret. */
  private final String clientSecret;

  /** The OAuth2 authorization endpoint URL. */
  private final String authorizeUrl;

  /** The OAuth2 token endpoint URL. */
  private final String accessTokenUrl;

  /**
   * The OAuth2 token revocation endpoint URL, derived from the token URL; {@code null} if the token
   * URL does not end with {@code /token}.
   */
  private final String revokeUrl;

  /**
   * The {@code instance_url} from the most recent token response that contained one; {@code null}
   * until then. Never reset.
   */
  private String instanceUrl = null;

  /**
   * The rest template used for token requests; it uses Spring's default error handling, not {@link
   * org.springframework.salesforce.client.ErrorHandler}.
   */
  private final RestTemplate restTemplate;

  /** Remembers the DPoP nonces Salesforce issued, per origin and key. */
  private final DPoPNonceStore nonceStore;

  /** Builds the DPoP proofs for token requests. */
  private final DPoPProofFactory proofFactory = new DPoPProofFactory();

  /** Nonce lookups currently running, by key thumbprint, so concurrent callers share one. */
  private final ConcurrentMap<String, CompletableFuture<String>> nonceLookups =
      new ConcurrentHashMap<>();

  /**
   * Creates a client for the given endpoints.
   *
   * @param clientId the connected app consumer key
   * @param clientSecret the connected app consumer secret; {@code null} or blank for a public
   *     client, in which case no secret is sent with the authorization-code and refresh requests
   * @param authorizeUrl the OAuth2 authorization endpoint URL
   * @param accessTokenUrl the OAuth2 token endpoint URL
   */
  public SalesforceOAuth2Client(
      String clientId, String clientSecret, String authorizeUrl, String accessTokenUrl) {
    this(clientId, clientSecret, authorizeUrl, accessTokenUrl, new InMemoryDPoPNonceStore());
  }

  /**
   * Creates a client for the given endpoints that keeps DPoP nonces in the given store, for example
   * one shared between application instances. Without DPoP the store is never used.
   *
   * @param clientId the connected app consumer key
   * @param clientSecret the connected app consumer secret; {@code null} or blank for a public
   *     client, in which case no secret is sent with the authorization-code and refresh requests
   * @param authorizeUrl the OAuth2 authorization endpoint URL
   * @param accessTokenUrl the OAuth2 token endpoint URL
   * @param nonceStore where DPoP nonces are remembered
   */
  public SalesforceOAuth2Client(
      String clientId,
      String clientSecret,
      String authorizeUrl,
      String accessTokenUrl,
      DPoPNonceStore nonceStore) {
    this.nonceStore = nonceStore;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.authorizeUrl = authorizeUrl;
    this.accessTokenUrl = accessTokenUrl;
    this.revokeUrl =
        accessTokenUrl != null && accessTokenUrl.endsWith("/token")
            ? accessTokenUrl.substring(0, accessTokenUrl.length() - "/token".length()) + "/revoke"
            : null;
    this.restTemplate = new RestTemplate();
  }

  /**
   * Builds the authorization URL for the authorization code flow, without PKCE. Apps that require
   * PKCE (the default for new External Client Apps) need {@link #buildAuthorizeUrl(String, String,
   * String, String)}.
   *
   * @param redirectUri the redirect URI; omitted if {@code null}
   * @param scope the space-separated scopes; omitted if {@code null}
   * @param state an opaque state value; omitted if {@code null}
   * @return the URL to send the user to. Characters that would break the URL (spaces, {@code &},
   *     {@code #}, quotes, non-ASCII characters and a {@code %} that does not start an escape) are
   *     percent-encoded. Values you have already encoded are left alone, so {@code %20} and {@code
   *     +} are passed through unchanged; this also means a literal {@code %} or {@code +} cannot be
   *     sent through this method
   */
  public String buildAuthorizeUrl(String redirectUri, String scope, String state) {
    return buildAuthorizeUrl(redirectUri, scope, state, null);
  }

  /**
   * Builds the authorization URL for the authorization code flow, with a PKCE code challenge.
   *
   * <p>Create the challenge from a verifier with {@link Pkce#codeChallenge(String)}, keep the
   * verifier, and pass it to {@link #exchangeForAccess(String, String, String)}.
   *
   * @param redirectUri the redirect URI; omitted if {@code null}
   * @param scope the space-separated scopes; omitted if {@code null}
   * @param state an opaque state value; omitted if {@code null}
   * @param codeChallenge the PKCE code challenge (method {@code S256}); if {@code null} or blank no
   *     PKCE parameters are added
   * @return the URL to send the user to; the encoding rules of {@link #buildAuthorizeUrl(String,
   *     String, String)} apply
   */
  public String buildAuthorizeUrl(
      String redirectUri, String scope, String state, String codeChallenge) {
    org.springframework.web.util.UriComponentsBuilder builder =
        org.springframework.web.util.UriComponentsBuilder.fromUriString(authorizeUrl);
    builder.queryParam("response_type", "code");
    builder.queryParam("client_id", clientId);
    if (redirectUri != null) {
      builder.queryParam("redirect_uri", encodeValue(redirectUri));
    }
    if (scope != null) {
      builder.queryParam("scope", encodeValue(scope));
    }
    if (state != null) {
      builder.queryParam("state", encodeValue(state));
    }
    if (codeChallenge != null && !codeChallenge.isBlank()) {
      builder.queryParam("code_challenge", encodeValue(codeChallenge));
      builder.queryParam("code_challenge_method", "S256");
    }
    return builder.build().toUriString();
  }

  /** Characters, besides letters and digits, that are left as they are in a query value. */
  private static final String UNENCODED_QUERY_CHARACTERS = "-._~!$'()*+,;=:@/?";

  /**
   * Percent-encodes the characters of a query value that would break the URL, without touching
   * characters that are already valid. In particular an existing {@code %XX} escape and a {@code +}
   * pass through unchanged, so callers that encoded their own values (as earlier versions required)
   * are not encoded twice.
   *
   * @param value the value to encode
   * @return the value with unsafe characters percent-encoded as UTF-8
   */
  private static String encodeValue(String value) {
    StringBuilder out = new StringBuilder(value.length());
    byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    for (int i = 0; i < bytes.length; i++) {
      int c = bytes[i] & 0xFF;
      boolean escape =
          c == '%' && i + 2 < bytes.length && isHex(bytes[i + 1]) && isHex(bytes[i + 2]);
      boolean plain =
          c < 0x80 && (Character.isLetterOrDigit(c) || UNENCODED_QUERY_CHARACTERS.indexOf(c) >= 0);
      if (plain || escape) {
        out.append((char) c);
      } else {
        out.append('%')
            .append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
            .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
      }
    }
    return out.toString();
  }

  /**
   * Tells whether a byte is an ASCII hexadecimal digit.
   *
   * @param b the byte
   * @return {@code true} for {@code 0-9}, {@code a-f} and {@code A-F}
   */
  private static boolean isHex(byte b) {
    return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
  }

  /**
   * Exchanges an authorization code for an access token, without a PKCE verifier. Apps that require
   * PKCE (the default for new External Client Apps) need {@link #exchangeForAccess(String, String,
   * String)}.
   *
   * @param authorizationCode the code returned to the redirect URI
   * @param redirectUri the redirect URI used when authorizing; omitted if {@code null}
   * @return the token response
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status or the request fails (the default error handler is used, not {@link
   *     org.springframework.salesforce.client.ErrorHandler})
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant exchangeForAccess(String authorizationCode, String redirectUri) {
    return exchangeForAccess(authorizationCode, redirectUri, null);
  }

  /**
   * Exchanges an authorization code for an access token, proving possession of the PKCE verifier.
   *
   * <p>The client secret is sent only if one was configured, so a public client (no secret) can use
   * this method.
   *
   * @param authorizationCode the code returned to the redirect URI
   * @param redirectUri the redirect URI used when authorizing; omitted if {@code null}
   * @param codeVerifier the verifier whose challenge was sent in {@link #buildAuthorizeUrl(String,
   *     String, String, String)}; omitted if {@code null} or blank
   * @return the token response
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status or the request fails (the default error handler is used, not {@link
   *     org.springframework.salesforce.client.ErrorHandler})
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant exchangeForAccess(
      String authorizationCode, String redirectUri, String codeVerifier) {
    MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
    parameters.add("grant_type", "authorization_code");
    parameters.add("code", authorizationCode);
    parameters.add("client_id", clientId);
    addClientSecret(parameters);
    if (redirectUri != null) {
      parameters.add("redirect_uri", redirectUri);
    }
    if (codeVerifier != null && !codeVerifier.isBlank()) {
      parameters.add("code_verifier", codeVerifier);
    }

    return postForToken(parameters);
  }

  /**
   * Adds the client secret to a token request, unless none is configured (a public client).
   *
   * @param parameters the form parameters for the token request
   */
  private void addClientSecret(MultiValueMap<String, String> parameters) {
    if (clientSecret != null && !clientSecret.isBlank()) {
      parameters.add("client_secret", clientSecret);
    }
  }

  /**
   * Obtains a new access token using a refresh token. The client secret is sent only if one was
   * configured.
   *
   * @param refreshToken the refresh token
   * @return the token response
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status or the request fails (the default error handler is used, not {@link
   *     org.springframework.salesforce.client.ErrorHandler})
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant refreshAccess(String refreshToken) {
    MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
    parameters.add("grant_type", "refresh_token");
    parameters.add("refresh_token", refreshToken);
    parameters.add("client_id", clientId);
    addClientSecret(parameters);

    return postForToken(parameters);
  }

  /**
   * Obtain an access token using the OAuth 2.0 client credentials flow.
   *
   * <p>The token URL must be the org's My Domain URL (for example {@code
   * https://mydomain.my.salesforce.com/services/oauth2/token}); the flow is not supported on
   * login.salesforce.com or test.salesforce.com. The response does not include a refresh token, so
   * request a new token when the current one expires.
   *
   * @param scope optional space-separated scopes; null uses the scopes configured on the app
   * @return the token response
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status or the request fails (the default error handler is used, not {@link
   *     org.springframework.salesforce.client.ErrorHandler})
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant clientCredentialsAccess(String scope) {
    return postForToken(clientCredentialsParameters(scope));
  }

  /**
   * Obtain a DPoP-bound access token using the OAuth 2.0 client credentials flow (RFC 9449).
   *
   * <p>The same rules as {@link #clientCredentialsAccess(String)} apply, and the app must be set up
   * to require DPoP. A proof signed with the binding is sent; if Salesforce answers {@code 400
   * use_dpop_nonce}, the request is repeated once with the nonce from the {@code DPoP-Nonce}
   * header. Use the same binding for every later request made with the returned token. The binding
   * is not stored here; keep it as long as you keep the token.
   *
   * @param scope optional space-separated scopes; null uses the scopes configured on the app
   * @param binding the key the token is bound to
   * @return the token response, whose token type is {@code DPoP}
   * @throws IllegalArgumentException if the binding is null
   * @throws DPoPException if the response is not a DPoP-bound token, which would otherwise end up
   *     used as a Bearer token
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status other than the one nonce challenge, or the request fails
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant clientCredentialsAccess(String scope, DPoPBinding binding) {
    return postForToken(clientCredentialsParameters(scope), binding);
  }

  /**
   * Builds the form parameters of a client credentials request.
   *
   * @param scope optional space-separated scopes; null uses the scopes configured on the app
   * @return the form parameters
   */
  private MultiValueMap<String, String> clientCredentialsParameters(String scope) {
    MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
    parameters.add("grant_type", "client_credentials");
    parameters.add("client_id", clientId);
    parameters.add("client_secret", clientSecret);
    if (scope != null) {
      parameters.add("scope", scope);
    }
    return parameters;
  }

  /**
   * Revokes an access token or a refresh token. Revoking a refresh token also revokes the access
   * tokens issued from it.
   *
   * <p>Only the token is sent; no client id or secret is needed. The token is revoked at the
   * endpoint given by {@link #getRevokeUrl()}, which must be the host that issued it.
   *
   * <p>Salesforce answers {@code 200} on success. Revoking a token that is already revoked or
   * invalid gives a {@code 400} whose body is form-encoded, not JSON, and was observed to be {@code
   * error=unsupported_token_type&error_description=...} (Salesforce documents {@code invalid_token}
   * too). The error is not hidden: it is thrown, and {@link
   * org.springframework.web.client.HttpClientErrorException#getResponseBodyAsString()} returns that
   * body. Code that does not care, such as a logout, can catch the exception and ignore it.
   *
   * @param token the access token or refresh token to revoke
   * @throws IllegalArgumentException if the token is null or blank
   * @throws IllegalStateException if the revoke URL could not be derived from the token URL
   * @throws org.springframework.web.client.HttpClientErrorException if Salesforce returns an error
   *     status (the default error handler is used, not {@link
   *     org.springframework.salesforce.client.ErrorHandler}); the response body names the error
   */
  public void revokeToken(String token) {
    if (token == null || token.isBlank()) {
      throw new IllegalArgumentException("The token to revoke must not be blank");
    }
    if (revokeUrl == null) {
      throw new IllegalStateException(
          "The revoke URL cannot be derived: the token URL does not end with /token");
    }
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
    MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
    parameters.add("token", token);

    restTemplate.exchange(
        revokeUrl, HttpMethod.POST, new HttpEntity<>(parameters, headers), Void.class);
  }

  /**
   * Posts the form parameters to the token endpoint and records the returned instance URL, if any.
   *
   * @param parameters the form parameters for the token request
   * @return the token response
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status or the request fails
   * @throws IllegalStateException if the response has no body
   */
  protected AccessGrant postForToken(MultiValueMap<String, String> parameters) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

    HttpEntity<MultiValueMap<String, String>> request = new HttpEntity<>(parameters, headers);

    ResponseEntity<AccessGrant> response =
        restTemplate.exchange(accessTokenUrl, HttpMethod.POST, request, AccessGrant.class);

    return accept(response.getBody());
  }

  /**
   * Posts the form parameters to the token endpoint with a DPoP proof and records the returned
   * instance URL, if any. If Salesforce answers with a nonce challenge the request is repeated
   * once, with a new proof that carries the nonce.
   *
   * @param parameters the form parameters for the token request
   * @param binding the key to sign the proof with
   * @return the token response
   * @throws IllegalArgumentException if the binding is null
   * @throws DPoPException if the token is not DPoP-bound
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status other than the one nonce challenge, or the request fails
   * @throws IllegalStateException if the response has no body
   */
  protected AccessGrant postForToken(
      MultiValueMap<String, String> parameters, DPoPBinding binding) {
    if (binding == null) {
      throw new IllegalArgumentException("A DPoP binding is required");
    }
    URI uri = URI.create(accessTokenUrl);
    String origin = DPoPNonceStore.originOf(uri);
    String thumbprint = binding.thumbprint();
    boolean retried = false;
    while (true) {
      HttpHeaders headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
      headers.set(
          DPOP_HEADER,
          proofFactory.create(binding, "POST", uri, nonceStore.get(origin, thumbprint), null));
      try {
        ResponseEntity<AccessGrant> response =
            restTemplate.exchange(
                accessTokenUrl,
                HttpMethod.POST,
                new HttpEntity<>(parameters, headers),
                AccessGrant.class);
        rememberNonce(origin, thumbprint, response.getHeaders());
        AccessGrant grant = response.getBody();
        if (grant != null && !DPOP_TOKEN_TYPE.equalsIgnoreCase(grant.getTokenType())) {
          throw new DPoPException(
              "A DPoP proof was sent but the token response has token_type "
                  + grant.getTokenType()
                  + ", not DPoP. Check that the app requires DPoP; the token was not accepted.");
        }
        return accept(grant);
      } catch (HttpClientErrorException e) {
        String nonce =
            e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst(NONCE_HEADER);
        if (nonce != null && !nonce.isBlank()) {
          nonceStore.put(origin, thumbprint, nonce);
        }
        if (retried || !isNonceChallenge(e, nonce)) {
          throw e;
        }
        retried = true;
      }
    }
  }

  /**
   * Checks a token response body and records its instance URL.
   *
   * @param accessGrant the parsed token response
   * @return the same grant
   * @throws IllegalStateException if the response has no body
   */
  private AccessGrant accept(AccessGrant accessGrant) {
    if (accessGrant == null) {
      throw new IllegalStateException("Token response body is null");
    }
    // Extract Salesforce-specific instance_url
    if (accessGrant.getInstanceUrl() != null) {
      this.instanceUrl = accessGrant.getInstanceUrl();
    }

    return accessGrant;
  }

  /**
   * Stores the nonce a response carried, if any.
   *
   * @param origin the origin that sent the response
   * @param thumbprint the thumbprint of the key the request was signed with
   * @param headers the response headers
   */
  private void rememberNonce(String origin, String thumbprint, HttpHeaders headers) {
    String nonce = headers.getFirst(NONCE_HEADER);
    if (nonce != null && !nonce.isBlank()) {
      nonceStore.put(origin, thumbprint, nonce);
    }
  }

  /**
   * Tells whether an error response is Salesforce asking for a nonce: a {@code 400} with error
   * {@code use_dpop_nonce} and a nonce to use.
   *
   * @param e the error response
   * @param nonce the nonce header value, or {@code null} if there was none
   * @return {@code true} if the request should be repeated with that nonce
   */
  private static boolean isNonceChallenge(HttpClientErrorException e, String nonce) {
    return nonce != null
        && !nonce.isBlank()
        && e.getStatusCode().value() == 400
        && e.getResponseBodyAsString().contains("use_dpop_nonce");
  }

  /**
   * Returns a nonce provider backed by this client's token endpoint and nonce store, for signing
   * DPoP requests to the REST API. Salesforce issues nonces only from the token endpoint, so a
   * refresh sends a request with a proof that carries no nonce and reads the nonce from the {@code
   * 400 use_dpop_nonce} answer; no token is issued. The probe is a client credentials request,
   * which is the case that has been verified; whether other grants work as a probe is untested.
   * Concurrent refreshes for one key share a single request.
   *
   * @return the nonce provider
   */
  public DPoPNonceProvider dpopNonceProvider() {
    return new TokenEndpointNonceProvider();
  }

  /** Gets nonces from this client's token endpoint. */
  private final class TokenEndpointNonceProvider implements DPoPNonceProvider {

    /** Creates the provider. */
    private TokenEndpointNonceProvider() {}

    /** {@inheritDoc} */
    @Override
    public String current(URI uri, DPoPBinding binding) {
      String thumbprint = binding.thumbprint();
      String origin = DPoPNonceStore.originOf(uri);
      String nonce = nonceStore.get(origin, thumbprint);
      if (nonce == null) {
        // The nonce from the token endpoint is also accepted by the REST API of the same org
        nonce = nonceStore.get(DPoPNonceStore.originOf(URI.create(accessTokenUrl)), thumbprint);
      }
      return nonce;
    }

    /** {@inheritDoc} */
    @Override
    public String refresh(URI uri, DPoPBinding binding) {
      String thumbprint = binding.thumbprint();
      CompletableFuture<String> mine = new CompletableFuture<>();
      CompletableFuture<String> running = nonceLookups.putIfAbsent(thumbprint, mine);
      String nonce;
      if (running != null) {
        nonce = await(running);
      } else {
        try {
          nonce = probe(binding);
          mine.complete(nonce);
        } catch (RuntimeException e) {
          mine.completeExceptionally(e);
          throw e;
        } finally {
          nonceLookups.remove(thumbprint, mine);
        }
      }
      nonceStore.put(DPoPNonceStore.originOf(uri), thumbprint, nonce);
      return nonce;
    }

    /**
     * Waits for a lookup that another thread is running.
     *
     * @param running the lookup
     * @return its nonce
     */
    private String await(CompletableFuture<String> running) {
      try {
        return running.join();
      } catch (CompletionException e) {
        if (e.getCause() instanceof RuntimeException cause) {
          throw cause;
        }
        throw new IllegalStateException("Could not obtain a DPoP nonce", e.getCause());
      }
    }

    /**
     * Sends a client credentials request whose proof has no nonce and reads the nonce from the
     * challenge.
     *
     * @param binding the key to sign with
     * @return the nonce
     * @throws IllegalStateException if the endpoint did not answer with a nonce challenge
     */
    private String probe(DPoPBinding binding) {
      URI tokenUri = URI.create(accessTokenUrl);
      HttpHeaders headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
      headers.set(DPOP_HEADER, proofFactory.create(binding, "POST", tokenUri, null, null));
      MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
      parameters.add("grant_type", "client_credentials");
      parameters.add("client_id", clientId);
      addClientSecret(parameters);
      try {
        restTemplate.exchange(
            accessTokenUrl, HttpMethod.POST, new HttpEntity<>(parameters, headers), String.class);
      } catch (HttpClientErrorException e) {
        String nonce =
            e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst(NONCE_HEADER);
        if (nonce != null && !nonce.isBlank()) {
          nonceStore.put(DPoPNonceStore.originOf(tokenUri), binding.thumbprint(), nonce);
          return nonce;
        }
        throw new IllegalStateException(
            "The token endpoint answered " + e.getStatusCode().value() + " without a DPoP nonce");
      }
      throw new IllegalStateException(
          "The token endpoint did not ask for a DPoP nonce; it answered the probe with a success");
    }
  }

  /**
   * Returns the instance URL from the most recent token response that contained one.
   *
   * @return the instance URL, or {@code null} if no token response has contained an {@code
   *     instance_url} yet
   */
  public String getInstanceUrl() {
    return instanceUrl;
  }

  /**
   * Returns the consumer key.
   *
   * @return the client id
   */
  public String getClientId() {
    return clientId;
  }

  /**
   * Returns the consumer secret.
   *
   * @return the client secret
   */
  public String getClientSecret() {
    return clientSecret;
  }

  /**
   * Returns the authorization endpoint URL.
   *
   * @return the authorization URL
   */
  public String getAuthorizeUrl() {
    return authorizeUrl;
  }

  /**
   * Returns the token endpoint URL.
   *
   * @return the token URL
   */
  public String getAccessTokenUrl() {
    return accessTokenUrl;
  }

  /**
   * Returns the token revocation endpoint URL, which is the token URL with {@code /token} replaced
   * by {@code /revoke}.
   *
   * @return the revoke URL, or {@code null} if the token URL does not end with {@code /token}
   */
  public String getRevokeUrl() {
    return revokeUrl;
  }

  /**
   * Returns the {@link RestTemplate} used for token requests.
   *
   * @return the rest template
   */
  public RestTemplate getRestTemplate() {
    return restTemplate;
  }
}
