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

import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.jspecify.annotations.Nullable;

/**
 * A {@link DPoPNonceProvider} that keeps nonces in a {@link DPoPNonceStore} and gets new ones from
 * the token endpoint through a {@link DPoPNonceProbe}.
 *
 * <p>Salesforce issues nonces only from the token endpoint, and the nonce from there is also
 * accepted by the REST API of the same org, so {@link #current} falls back to the token endpoint's
 * origin. Concurrent refreshes for one key share a single probe; a failed probe fails every waiter
 * and is not remembered.
 *
 * @author Jared Ottley
 */
public class CachingDPoPNonceProvider implements DPoPNonceProvider {

  /** The token endpoint. */
  private final URI tokenUri;

  /** Where nonces are kept. */
  private final DPoPNonceStore store;

  /** Builds the probe's proof. */
  private final DPoPProofFactory proofFactory;

  /** Sends the probe. */
  private final DPoPNonceProbe probe;

  /** The probe running for each key thumbprint. */
  private final ConcurrentMap<String, CompletableFuture<String>> lookups =
      new ConcurrentHashMap<>();

  /**
   * Creates the provider.
   *
   * @param tokenUri the absolute token endpoint URI
   * @param store where nonces are kept
   * @param proofFactory builds the probe's proof
   * @param probe sends the probe
   * @throws IllegalArgumentException if any argument is missing or the token URI is not absolute
   */
  public CachingDPoPNonceProvider(
      URI tokenUri, DPoPNonceStore store, DPoPProofFactory proofFactory, DPoPNonceProbe probe) {
    if (tokenUri == null || store == null || proofFactory == null || probe == null) {
      throw new IllegalArgumentException(
          "A token URI, a nonce store, a proof factory and a probe are required");
    }
    DPoPNonceStore.originOf(tokenUri);
    this.tokenUri = tokenUri;
    this.store = store;
    this.proofFactory = proofFactory;
    this.probe = probe;
  }

  /** {@inheritDoc} */
  @Override
  public @Nullable String current(URI uri, DPoPBinding binding) {
    String thumbprint = binding.thumbprint();
    String nonce = store.get(DPoPNonceStore.originOf(uri), thumbprint);
    if (nonce == null) {
      nonce = store.get(DPoPNonceStore.originOf(tokenUri), thumbprint);
    }
    return nonce;
  }

  /** {@inheritDoc} */
  @Override
  public String refresh(URI uri, DPoPBinding binding) {
    String thumbprint = binding.thumbprint();
    CompletableFuture<String> mine = new CompletableFuture<>();
    CompletableFuture<String> running = lookups.putIfAbsent(thumbprint, mine);
    String nonce;
    if (running != null) {
      nonce = await(running);
    } else {
      try {
        nonce = probe.probe(tokenUri, proofFactory.create(binding, "POST", tokenUri, null, null));
        if (nonce == null || nonce.isBlank()) {
          throw new IllegalStateException("The token endpoint did not return a DPoP nonce");
        }
        mine.complete(nonce);
      } catch (RuntimeException e) {
        mine.completeExceptionally(e);
        throw e;
      } finally {
        lookups.remove(thumbprint, mine);
      }
    }
    store.put(DPoPNonceStore.originOf(tokenUri), thumbprint, nonce);
    store.put(DPoPNonceStore.originOf(uri), thumbprint, nonce);
    return nonce;
  }

  /**
   * Waits for a probe that another thread is running.
   *
   * @param running the probe
   * @return its nonce
   */
  private static String await(CompletableFuture<String> running) {
    try {
      return running.join();
    } catch (CompletionException e) {
      if (e.getCause() instanceof RuntimeException cause) {
        throw cause;
      }
      throw new IllegalStateException("Could not obtain a DPoP nonce", e.getCause());
    }
  }
}
