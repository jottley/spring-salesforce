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
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;

/**
 * A response whose body has been read into memory so it can be inspected and still returned to the
 * caller, which may ask for the body stream more than once.
 *
 * @author Jared Ottley
 */
final class BufferedClientHttpResponse implements ClientHttpResponse {

  /** The original response, kept for its status and headers. */
  private final ClientHttpResponse delegate;

  /** The body. */
  private final byte[] bytes;

  /** The stream handed out by {@link #getBody()}. */
  private final InputStream stream;

  /**
   * Reads the original response's body.
   *
   * @param delegate the response to buffer
   * @throws IOException if the body cannot be read
   */
  BufferedClientHttpResponse(ClientHttpResponse delegate) throws IOException {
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
  boolean bodyContains(String text) {
    return new String(bytes, StandardCharsets.UTF_8).contains(text);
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
