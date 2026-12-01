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
package org.springframework.salesforce.dpop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Builds DPoP proof JWTs (RFC 9449) signed with ES256.
 *
 * <p>Create a new proof for every request, including a retry of the same request: Salesforce
 * rejects a proof whose {@code jti} it has already seen, and a proof is only accepted if its {@code
 * iat} is close to the server's clock (observed: up to about two minutes old). Each call returns a
 * proof with a new random {@code jti} and an {@code iat} taken from the clock at that moment.
 *
 * <p>Instances are thread-safe.
 *
 * @author Jared Ottley
 */
public class DPoPProofFactory {

  /** Writes the header and claims; thread-safe once configured. */
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Source of {@code jti} values. */
  private static final SecureRandom RANDOM = new SecureRandom();

  /** The number of random bytes in a {@code jti}. */
  private static final int JTI_BYTES = 16;

  /** The clock {@code iat} is read from. */
  private final Clock clock;

  /** Creates a factory that reads the time from the system clock. */
  public DPoPProofFactory() {
    this(Clock.systemUTC());
  }

  /**
   * Creates a factory with the given clock, so tests can fix the time.
   *
   * @param clock the clock {@code iat} is read from
   */
  public DPoPProofFactory(Clock clock) {
    this.clock = clock;
  }

  /**
   * Creates a signed proof for one request.
   *
   * @param binding the key to sign with
   * @param method the HTTP method of the request, as sent (for example {@code POST})
   * @param uri the absolute {@code http} or {@code https} URI of the request; the query, fragment
   *     and any user info are left out of the {@code htu} claim
   * @param nonce the server-provided nonce to include, or {@code null} or blank for none
   * @param accessToken the access token the proof accompanies, whose hash goes in the {@code ath}
   *     claim; {@code null} or blank for token endpoint requests
   * @return the compact JWS
   * @throws IllegalArgumentException if the binding, method or URI is missing or the URI is not an
   *     absolute http(s) URI
   * @throws IllegalStateException if the proof could not be signed
   */
  public String create(
      DPoPBinding binding,
      String method,
      URI uri,
      @Nullable String nonce,
      @Nullable String accessToken) {
    if (binding == null) {
      throw new IllegalArgumentException("A DPoP binding is required");
    }
    if (method == null || method.isBlank()) {
      throw new IllegalArgumentException("The HTTP method is required");
    }
    String htu = htu(uri);

    Map<String, Object> header = new LinkedHashMap<>();
    header.put("typ", "dpop+jwt");
    header.put("alg", "ES256");
    header.put("jwk", binding.publicJwk());

    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("jti", newJti());
    claims.put("htm", method);
    claims.put("htu", htu);
    claims.put("iat", clock.instant().getEpochSecond());
    if (nonce != null && !nonce.isBlank()) {
      claims.put("nonce", nonce);
    }
    if (accessToken != null && !accessToken.isBlank()) {
      claims.put("ath", accessTokenHash(accessToken));
    }

    String signingInput = encodeJson(header) + "." + encodeJson(claims);
    return signingInput + "." + base64Url(sign(binding, signingInput));
  }

  /**
   * Computes the {@code ath} claim: the base64url-encoded SHA-256 hash of the ASCII access token.
   *
   * @param accessToken the access token
   * @return the unpadded base64url hash
   * @throws IllegalArgumentException if the token is null or blank
   */
  public static String accessTokenHash(String accessToken) {
    if (accessToken == null || accessToken.isBlank()) {
      throw new IllegalArgumentException("An access token is required");
    }
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256")
              .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
      return base64Url(hash);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /**
   * Builds the {@code htu} claim: the request URI without query, fragment or user info, with the
   * scheme and host in lower case.
   *
   * @param uri the request URI
   * @return the {@code htu} value
   * @throws IllegalArgumentException if the URI is missing or not an absolute http(s) URI
   */
  private static String htu(URI uri) {
    if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
      throw new IllegalArgumentException("The request URI must be absolute: " + uri);
    }
    String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("https") && !scheme.equals("http")) {
      throw new IllegalArgumentException("The request URI must be http or https: " + uri);
    }
    String path = uri.getRawPath() == null ? "" : uri.getRawPath();
    String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
    return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + port + path;
  }

  /**
   * Creates a new random {@code jti}.
   *
   * @return 128 random bits, base64url-encoded
   */
  private static String newJti() {
    byte[] bytes = new byte[JTI_BYTES];
    RANDOM.nextBytes(bytes);
    return base64Url(bytes);
  }

  /**
   * Signs the JWS signing input with ES256, producing the raw {@code R || S} form JWS requires.
   *
   * @param binding the key to sign with
   * @param signingInput the {@code header.claims} text
   * @return the 64-byte signature
   */
  private static byte[] sign(DPoPBinding binding, String signingInput) {
    try {
      Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
      signature.initSign(binding.privateKey());
      signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
      return signature.sign();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("The DPoP proof could not be signed", e);
    }
  }

  /**
   * Serializes a map as JSON and encodes it as unpadded base64url.
   *
   * @param value the header or claims
   * @return the encoded JSON
   */
  private static String encodeJson(Map<String, Object> value) {
    try {
      return base64Url(MAPPER.writeValueAsBytes(value));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("The DPoP proof could not be encoded", e);
    }
  }

  /**
   * Encodes bytes as unpadded base64url.
   *
   * @param bytes the bytes
   * @return the encoded text
   */
  private static String base64Url(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
