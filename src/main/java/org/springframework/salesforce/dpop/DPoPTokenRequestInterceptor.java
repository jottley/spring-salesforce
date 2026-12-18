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

import java.io.IOException;
import java.net.URI;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/**
 * Signs token endpoint requests with a DPoP proof (RFC 9449), with no access token hash because
 * there is no token yet.
 *
 * <p>The proof carries the nonce stored for the endpoint's origin and the key. Every {@code
 * DPoP-Nonce} response header is stored. On {@code 400 use_dpop_nonce} the request is repeated once
 * with the new nonce and a new proof (a replayed {@code jti} is rejected). Any other answer, and a
 * second challenge, is passed through for the caller's error handling.
 *
 * @author Jared Ottley
 */
public class DPoPTokenRequestInterceptor implements ClientHttpRequestInterceptor {

  /** Logs events at debug level, never a token, key, proof or nonce. */
  private static final Logger log = LoggerFactory.getLogger(DPoPTokenRequestInterceptor.class);

  /** Name of the request header that carries the DPoP proof. */
  private static final String DPOP_HEADER = "DPoP";

  /** Name of the response header that carries a nonce. */
  private static final String NONCE_HEADER = "DPoP-Nonce";

  /** The key the proofs are signed with. */
  private final DPoPBinding binding;

  /** Where nonces are kept. */
  private final DPoPNonceStore nonces;

  /** Builds the proofs. */
  private final DPoPProofFactory proofFactory;

  /** Told when a nonce challenge is answered. */
  private final DPoPObserver observer;

  /**
   * Creates the interceptor.
   *
   * @param binding the key to sign with
   * @param nonces where nonces are kept
   * @throws IllegalArgumentException if any argument is missing
   */
  public DPoPTokenRequestInterceptor(DPoPBinding binding, DPoPNonceStore nonces) {
    this(binding, nonces, new DPoPProofFactory(), DPoPObserver.NONE);
  }

  /**
   * Creates the interceptor with an observer.
   *
   * @param binding the key to sign with
   * @param nonces where nonces are kept
   * @param observer told when a nonce challenge is answered
   * @throws IllegalArgumentException if any argument is missing
   */
  public DPoPTokenRequestInterceptor(
      DPoPBinding binding, DPoPNonceStore nonces, DPoPObserver observer) {
    this(binding, nonces, new DPoPProofFactory(), observer);
  }

  /**
   * Creates the interceptor with the given proof factory, so tests can fix the time.
   *
   * @param binding the key to sign with
   * @param nonces where nonces are kept
   * @param proofFactory builds the proofs
   * @throws IllegalArgumentException if any argument is missing
   */
  public DPoPTokenRequestInterceptor(
      DPoPBinding binding, DPoPNonceStore nonces, DPoPProofFactory proofFactory) {
    this(binding, nonces, proofFactory, DPoPObserver.NONE);
  }

  /**
   * Creates the interceptor with the given proof factory and an observer.
   *
   * @param binding the key to sign with
   * @param nonces where nonces are kept
   * @param proofFactory builds the proofs
   * @param observer told when a nonce challenge is answered
   * @throws IllegalArgumentException if any argument is missing
   */
  public DPoPTokenRequestInterceptor(
      DPoPBinding binding,
      DPoPNonceStore nonces,
      DPoPProofFactory proofFactory,
      DPoPObserver observer) {
    if (binding == null || nonces == null || proofFactory == null || observer == null) {
      throw new IllegalArgumentException(
          "A binding, a nonce store, a proof factory and an observer are required");
    }
    this.observer = DPoPObserver.guarded(observer);
    this.binding = binding;
    this.nonces = nonces;
    this.proofFactory = proofFactory;
  }

  /**
   * Signs and sends the request, repeating it once if the server asks for a nonce.
   *
   * @param request the request
   * @param body the request body, which is repeatable
   * @param execution the execution chain
   * @return the response
   * @throws IOException if the request fails
   */
  @Override
  public @NonNull ClientHttpResponse intercept(
      @NonNull HttpRequest request,
      @NonNull byte[] body,
      @NonNull ClientHttpRequestExecution execution)
      throws IOException {
    URI uri = request.getURI();
    String origin = DPoPNonceStore.originOf(uri);
    String thumbprint = binding.thumbprint();
    sign(request, nonces.get(origin, thumbprint));
    ClientHttpResponse response = execution.execute(request, body);
    String nonce = remember(origin, thumbprint, response.getHeaders());
    if (nonce == null || response.getStatusCode().value() != 400) {
      return response;
    }

    // The body can be read only once, so keep it for the caller if this is not the challenge
    BufferedClientHttpResponse buffered = new BufferedClientHttpResponse(response);
    if (!buffered.bodyContains("use_dpop_nonce")) {
      return buffered;
    }
    buffered.close();
    log.debug("Token endpoint {} asked for a DPoP nonce; sending the request again", origin);
    observer.nonceChallenge(origin);
    sign(request, nonce);
    ClientHttpResponse retry = execution.execute(request, body);
    remember(origin, thumbprint, retry.getHeaders());
    return retry;
  }

  /**
   * Stores the nonce a response carried, if any.
   *
   * @param origin the origin that sent the response
   * @param thumbprint the thumbprint of the signing key
   * @param headers the response headers
   * @return the nonce, or {@code null} if the response had none
   */
  private String remember(String origin, String thumbprint, HttpHeaders headers) {
    String nonce = headers.getFirst(NONCE_HEADER);
    if (nonce == null || nonce.isBlank()) {
      return null;
    }
    nonces.put(origin, thumbprint, nonce);
    return nonce;
  }

  /**
   * Sets the {@code DPoP} header, replacing any earlier one.
   *
   * @param request the request
   * @param nonce the nonce to put in the proof, or {@code null} for none
   */
  private void sign(HttpRequest request, String nonce) {
    request
        .getHeaders()
        .set(
            DPOP_HEADER,
            proofFactory.create(
                binding, request.getMethod().name(), request.getURI(), nonce, null));
  }
}
