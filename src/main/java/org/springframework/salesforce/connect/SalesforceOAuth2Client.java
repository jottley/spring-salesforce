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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.salesforce.dpop.CachingDPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.salesforce.dpop.DPoPNonceProvider;
import org.springframework.salesforce.dpop.DPoPNonceStore;
import org.springframework.salesforce.dpop.DPoPObserver;
import org.springframework.salesforce.dpop.DPoPProofFactory;
import org.springframework.salesforce.dpop.DPoPTokenRequestInterceptor;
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

  /** The nonce provider handed out by {@link #dpopNonceProvider()}, created on first use. */
  private CachingDPoPNonceProvider nonceProvider;

  /** Told what happens in the DPoP code; ignores everything until one is set. */
  private volatile DPoPObserver dpopObserver = DPoPObserver.NONE;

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
    return authorizeUrl(redirectUri, scope, state, codeChallenge, null);
  }

  /**
   * Builds the authorization URL for the authorization code flow with PKCE and DPoP (RFC 9449). The
   * URL carries {@code dpop_jkt}, the thumbprint of the binding's key, which binds the code to that
   * key; Salesforce rejects the request without it when the app requires DPoP. So the key must
   * exist before the redirect: create it with {@link DPoPBinding#generate()}, keep it next to the
   * PKCE verifier and {@code state} until the callback, and pass it to {@link
   * #exchangeForAccess(String, String, String, DPoPBinding)}.
   *
   * <p>The authorization endpoint must be on the org's My Domain URL; the {@code
   * login.salesforce.com} and {@code test.salesforce.com} gateways are not expected to work with
   * DPoP.
   *
   * @param redirectUri the redirect URI; omitted if {@code null}
   * @param scope the space-separated scopes; omitted if {@code null}
   * @param state an opaque state value; omitted if {@code null}
   * @param codeChallenge the PKCE code challenge (method {@code S256}), required
   * @param binding the key the tokens will be bound to
   * @return the URL to send the user to; the encoding rules of {@link #buildAuthorizeUrl(String,
   *     String, String)} apply
   * @throws IllegalArgumentException if the binding is null or the code challenge is null or blank
   *     (DPoP is meant to be used together with PKCE)
   */
  public String buildAuthorizeUrl(
      String redirectUri, String scope, String state, String codeChallenge, DPoPBinding binding) {
    if (binding == null) {
      throw new IllegalArgumentException("A DPoP binding is required");
    }
    if (codeChallenge == null || codeChallenge.isBlank()) {
      throw new IllegalArgumentException("A PKCE code challenge is required with DPoP");
    }
    return authorizeUrl(redirectUri, scope, state, codeChallenge, binding.thumbprint());
  }

  /**
   * Builds the authorization URL.
   *
   * @param redirectUri the redirect URI; omitted if {@code null}
   * @param scope the space-separated scopes; omitted if {@code null}
   * @param state an opaque state value; omitted if {@code null}
   * @param codeChallenge the PKCE code challenge; omitted if {@code null} or blank
   * @param dpopJkt the key thumbprint for {@code dpop_jkt}; omitted if {@code null}
   * @return the URL
   */
  private String authorizeUrl(
      String redirectUri, String scope, String state, String codeChallenge, String dpopJkt) {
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
    if (dpopJkt != null) {
      // The thumbprint is base64url, so it needs no encoding
      builder.queryParam("dpop_jkt", dpopJkt);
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
    return postForToken(codeParameters(authorizationCode, redirectUri, codeVerifier));
  }

  /**
   * Exchanges an authorization code for DPoP-bound tokens (RFC 9449). The request carries a proof
   * signed with the binding's key, which must be the key whose thumbprint was sent as {@code
   * dpop_jkt} in {@link #buildAuthorizeUrl(String, String, String, String, DPoPBinding)}. If
   * Salesforce answers with a nonce challenge the request is repeated once, with a new proof that
   * carries the nonce.
   *
   * <p>The response carries the refresh token. Keep it together with the binding: the token is
   * useless without the key, and the key is useless without the token.
   *
   * @param authorizationCode the code returned to the redirect URI
   * @param redirectUri the redirect URI used when authorizing; omitted if {@code null}
   * @param codeVerifier the PKCE verifier; omitted if {@code null} or blank
   * @param binding the key the code was bound to
   * @return the token response
   * @throws IllegalArgumentException if the binding is null
   * @throws DPoPException if the token is not DPoP-bound
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status other than the one nonce challenge, or the request fails
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant exchangeForAccess(
      String authorizationCode, String redirectUri, String codeVerifier, DPoPBinding binding) {
    return postForToken(codeParameters(authorizationCode, redirectUri, codeVerifier), binding);
  }

  /**
   * Builds the form parameters of an authorization code exchange.
   *
   * @param authorizationCode the code
   * @param redirectUri the redirect URI; omitted if {@code null}
   * @param codeVerifier the PKCE verifier; omitted if {@code null} or blank
   * @return the parameters
   */
  private MultiValueMap<String, String> codeParameters(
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
    return parameters;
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
    return postForToken(refreshParameters(refreshToken));
  }

  /**
   * Obtains a new access token using a DPoP-bound refresh token (RFC 9449). The request carries a
   * proof signed with the key the token is bound to; if Salesforce answers with a nonce challenge
   * the request is repeated once, with a new proof that carries the nonce.
   *
   * <p>With refresh token rotation (which apps that use DPoP are expected to have) the response
   * carries a <b>new refresh token</b>, and the old one stops working after a short grace window,
   * after which replaying it revokes the whole token family. Store the new refresh token before you
   * use the new access token, and never run two refreshes for one token at once; {@link
   * DPoPRefreshCoordinator} does both.
   *
   * <p>A refresh signed with a key other than the token's fails with {@code invalid_dpop_proof} and
   * does not revoke anything. {@code invalid_grant} (an HTTP 400) means the refresh token is
   * expired, revoked or was replayed after rotation; Salesforce does not say which, and the user
   * must authorize again.
   *
   * @param refreshToken the refresh token
   * @param binding the key the refresh token is bound to
   * @return the token response, with the rotated refresh token
   * @throws IllegalArgumentException if the binding is null
   * @throws DPoPException if the token is not DPoP-bound
   * @throws org.springframework.web.client.RestClientException if the token endpoint returns an
   *     error status other than the one nonce challenge, or the request fails
   * @throws IllegalStateException if the response has no body
   */
  public AccessGrant refreshAccess(String refreshToken, DPoPBinding binding) {
    return postForToken(refreshParameters(refreshToken), binding);
  }

  /**
   * Builds the form parameters of a refresh.
   *
   * @param refreshToken the refresh token
   * @return the parameters
   */
  private MultiValueMap<String, String> refreshParameters(String refreshToken) {
    MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
    parameters.add("grant_type", "refresh_token");
    parameters.add("refresh_token", refreshToken);
    parameters.add("client_id", clientId);
    addClientSecret(parameters);
    return parameters;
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
   * Revokes a token that is bound to a DPoP key (RFC 9449). Salesforce requires the proof: {@link
   * #revokeToken(String)}, which sends none, fails with a misleading {@code invalid_token} and
   * leaves a DPoP-bound session alive. If Salesforce answers with a nonce challenge the request is
   * repeated once, with a new proof that carries the nonce.
   *
   * <p>Revoking the refresh token also ends the access token. Afterwards REST calls with the access
   * token fail with {@code 401 INVALID_AUTH_HEADER}, like any other bad DPoP request.
   *
   * @param token the refresh token or the access token to revoke
   * @param binding the key the token is bound to
   * @throws IllegalArgumentException if the token is null or blank, or the binding is null
   * @throws IllegalStateException if the revoke URL could not be derived from the token URL
   * @throws org.springframework.web.client.HttpClientErrorException if Salesforce returns an error
   *     status other than the one nonce challenge
   */
  public void revokeToken(String token, DPoPBinding binding) {
    if (token == null || token.isBlank()) {
      throw new IllegalArgumentException("The token to revoke must not be blank");
    }
    if (binding == null) {
      throw new IllegalArgumentException("A DPoP binding is required");
    }
    if (revokeUrl == null) {
      throw new IllegalStateException(
          "The revoke URL cannot be derived: the token URL does not end with /token");
    }
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
    MultiValueMap<String, String> parameters = new LinkedMultiValueMap<>();
    parameters.add("token", token);

    dpopTemplate(binding)
        .exchange(revokeUrl, HttpMethod.POST, new HttpEntity<>(parameters, headers), Void.class);
  }

  /**
   * Builds a template whose requests are signed with the binding's key and answer a nonce
   * challenge. A template of its own per call: the interceptor is bound to one key, and these
   * requests are rare. It shares the request factory of the main template.
   *
   * @param binding the key to sign with
   * @return the template
   */
  private RestTemplate dpopTemplate(DPoPBinding binding) {
    RestTemplate dpopTemplate = new RestTemplate(restTemplate.getRequestFactory());
    dpopTemplate
        .getInterceptors()
        .add(new DPoPTokenRequestInterceptor(binding, nonceStore, dpopObserver));
    return dpopTemplate;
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
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
    ResponseEntity<AccessGrant> response =
        dpopTemplate(binding)
            .exchange(
                accessTokenUrl,
                HttpMethod.POST,
                new HttpEntity<>(parameters, headers),
                AccessGrant.class);
    AccessGrant grant = response.getBody();
    if (grant != null && !DPOP_TOKEN_TYPE.equalsIgnoreCase(grant.getTokenType())) {
      throw new DPoPException(
          "A DPoP proof was sent but the token response has token_type "
              + grant.getTokenType()
              + ", not DPoP. Check that the app requires DPoP; the token was not accepted.");
    }
    return accept(grant);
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
   * Sets the observer told what happens in the DPoP code of this client: nonce challenges on the
   * token endpoint, and, for the {@code Salesforce} objects and the {@link DPoPRefreshCoordinator}
   * made from it, REST nonce refreshes, refreshes and re-authorizations. The observer is called on
   * the working thread, must not throw (an exception is caught and logged at debug level) and never
   * receives a token, key, proof or nonce.
   *
   * @param observer the observer, or {@code null} for none
   */
  public void setDPoPObserver(DPoPObserver observer) {
    this.dpopObserver = DPoPObserver.guarded(observer);
  }

  /**
   * Returns the observer set with {@link #setDPoPObserver(DPoPObserver)}.
   *
   * @return the observer, never {@code null}
   */
  public DPoPObserver dpopObserver() {
    return dpopObserver;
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
  public synchronized DPoPNonceProvider dpopNonceProvider() {
    if (nonceProvider == null) {
      nonceProvider =
          new CachingDPoPNonceProvider(
              URI.create(accessTokenUrl), nonceStore, new DPoPProofFactory(), this::probe);
    }
    return nonceProvider;
  }

  /**
   * Sends a client credentials request whose proof has no nonce and reads the nonce from the
   * challenge.
   *
   * @param tokenUri the token endpoint
   * @param proof the proof, which has no nonce
   * @return the nonce
   * @throws IllegalStateException if the endpoint did not answer with a nonce challenge
   */
  private String probe(URI tokenUri, String proof) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
    headers.set(DPOP_HEADER, proof);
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
        return nonce;
      }
      throw new IllegalStateException(
          "The token endpoint answered " + e.getStatusCode().value() + " without a DPoP nonce");
    }
    throw new IllegalStateException(
        "The token endpoint did not ask for a DPoP nonce; it answered the probe with a success");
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
