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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/**
 * Signs REST API requests with DPoP (RFC 9449) instead of sending a Bearer token.
 *
 * <p>Every request gets {@code Authorization: DPoP <token>} and a new {@code DPoP} proof carrying
 * the access token hash and the current nonce. A Bearer header is never sent, because Salesforce
 * answers a Bearer call made with a DPoP-bound token as if the session had expired.
 *
 * <p>Salesforce does not send nonces on REST responses, and a stale nonce looks like any other
 * proof defect: {@code 401 INVALID_AUTH_HEADER}. So on that answer the interceptor asks the {@link
 * DPoPNonceProvider} for a new nonce and repeats the request once with a new proof (new {@code
 * jti}, since Salesforce rejects a replayed one). A second {@code 401} is returned as it is, for
 * the error handler to map. When no nonce is known yet one is obtained before the first request.
 *
 * @author Jared Ottley
 */
public class DPoPClientHttpRequestInterceptor implements ClientHttpRequestInterceptor {

  /** Name of the request header that carries the DPoP proof. */
  private static final String DPOP_HEADER = "DPoP";

  /** The error code Salesforce returns for every unacceptable DPoP proof or nonce. */
  private static final String INVALID_AUTH_HEADER = "INVALID_AUTH_HEADER";

  /** The access token the requests are made with. */
  private final String accessToken;

  /** The key the token is bound to. */
  private final DPoPBinding binding;

  /** Where nonces come from. */
  private final DPoPNonceProvider nonces;

  /** Builds the proofs. */
  private final DPoPProofFactory proofFactory;

  /**
   * Creates the interceptor.
   *
   * @param accessToken the DPoP-bound access token
   * @param binding the key the token is bound to
   * @param nonces the source of nonces
   * @throws IllegalArgumentException if any argument is missing
   */
  public DPoPClientHttpRequestInterceptor(
      String accessToken, DPoPBinding binding, DPoPNonceProvider nonces) {
    this(accessToken, binding, nonces, new DPoPProofFactory());
  }

  /**
   * Creates the interceptor with the given proof factory, so tests can fix the time.
   *
   * @param accessToken the DPoP-bound access token
   * @param binding the key the token is bound to
   * @param nonces the source of nonces
   * @param proofFactory builds the proofs
   * @throws IllegalArgumentException if any argument is missing
   */
  public DPoPClientHttpRequestInterceptor(
      String accessToken,
      DPoPBinding binding,
      DPoPNonceProvider nonces,
      DPoPProofFactory proofFactory) {
    if (accessToken == null || accessToken.isBlank()) {
      throw new IllegalArgumentException("An access token is required");
    }
    if (binding == null || nonces == null || proofFactory == null) {
      throw new IllegalArgumentException(
          "A binding, a nonce provider and a proof factory are required");
    }
    this.accessToken = accessToken;
    this.binding = binding;
    this.nonces = nonces;
    this.proofFactory = proofFactory;
  }

  /**
   * Signs and sends the request, repeating it once with a new nonce if Salesforce rejects it with
   * {@code INVALID_AUTH_HEADER}.
   *
   * @param request the request
   * @param body the request body, which is repeatable
   * @param execution the execution chain
   * @return the response
   * @throws IOException if the request fails
   * @throws DPoPException if no nonce could be obtained
   */
  @Override
  public @NonNull ClientHttpResponse intercept(
      @NonNull HttpRequest request,
      @NonNull byte[] body,
      @NonNull ClientHttpRequestExecution execution)
      throws IOException {
    URI uri = request.getURI();
    String nonce = nonces.current(uri, binding);
    if (nonce == null) {
      nonce = refresh(uri);
    }
    sign(request, nonce);
    ClientHttpResponse response = execution.execute(request, body);
    if (response.getStatusCode().value() != 401) {
      return response;
    }

    // The body can be read only once, so keep it for the caller if this is not the error we retry
    BufferedResponse buffered = new BufferedResponse(response);
    if (!buffered.bodyContains(INVALID_AUTH_HEADER)) {
      return buffered;
    }
    buffered.close();
    sign(request, refresh(uri));
    return execution.execute(request, body);
  }

  /**
   * Obtains a new nonce, failing closed if that is not possible.
   *
   * @param uri the request URI
   * @return the nonce
   * @throws DPoPException if the provider could not supply one
   */
  private String refresh(URI uri) {
    try {
      return nonces.refresh(uri, binding);
    } catch (IllegalStateException e) {
      throw new DPoPException("Could not obtain a DPoP nonce for " + DPoPNonceStore.originOf(uri));
    }
  }

  /**
   * Sets the {@code Authorization} and {@code DPoP} headers, replacing any earlier ones.
   *
   * @param request the request
   * @param nonce the nonce to put in the proof
   */
  private void sign(HttpRequest request, String nonce) {
    HttpHeaders headers = request.getHeaders();
    headers.set(HttpHeaders.AUTHORIZATION, "DPoP " + accessToken);
    headers.set(
        DPOP_HEADER,
        proofFactory.create(
            binding, request.getMethod().name(), request.getURI(), nonce, accessToken));
  }

  /** A response whose body has been read into memory so it can be inspected and still returned. */
  private static final class BufferedResponse implements ClientHttpResponse {

    /** The original response, kept for its status and headers. */
    private final ClientHttpResponse delegate;

    /** The body. */
    private final byte[] bytes;

    /** The stream handed out by {@link #getBody()}; callers may ask for it repeatedly. */
    private final InputStream stream;

    /**
     * Reads and closes the original response.
     *
     * @param delegate the response to buffer
     * @throws IOException if the body cannot be read
     */
    private BufferedResponse(ClientHttpResponse delegate) throws IOException {
      this.delegate = delegate;
      try (InputStream in = delegate.getBody()) {
        this.bytes = in.readAllBytes();
      }
      this.stream = new ByteArrayInputStream(bytes);
    }

    /**
     * Tells whether the body contains the text.
     *
     * @param text the text to look for
     * @return {@code true} if the body contains it
     */
    private boolean bodyContains(String text) {
      return new String(bytes, java.nio.charset.StandardCharsets.UTF_8).contains(text);
    }

    /** {@inheritDoc} */
    @Override
    public @NonNull HttpStatusCode getStatusCode() throws IOException {
      return delegate.getStatusCode();
    }

    /** {@inheritDoc} */
    @Override
    public @NonNull String getStatusText() throws IOException {
      return delegate.getStatusText();
    }

    /** {@inheritDoc} */
    @Override
    public @NonNull HttpHeaders getHeaders() {
      return delegate.getHeaders();
    }

    /** {@inheritDoc} */
    @Override
    public @NonNull InputStream getBody() {
      return stream;
    }

    /** {@inheritDoc} */
    @Override
    public void close() {
      delegate.close();
    }
  }
}
