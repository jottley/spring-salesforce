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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

/**
 * Tests for {@link DPoPProofFactory}: header, claims, signature and the access token hash.
 *
 * @author Jared Ottley
 */
public class DPoPProofFactoryTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The access token and {@code ath} from the example in RFC 9449. */
  private static final String RFC_TOKEN = "Kz~8mXK1EalYznwH-LC-1fBAo.4Ljp~zsPE_NeO.gxU";

  private static final String RFC_ATH = "fUHyO2r2Z3DZ53EsNrWBb0xWXoaNy59IiKCAqksmQEo";

  private static final URI TOKEN_URI =
      URI.create("https://mydomain.my.salesforce.com/services/oauth2/token");

  private final DPoPBinding binding = DPoPBinding.generate();

  private final DPoPProofFactory factory = new DPoPProofFactory();

  @Test
  public void headerHasTypAlgAndOnlyThePublicJwk() throws Exception {
    JsonNode header = part(factory.create(binding, "POST", TOKEN_URI, null, null), 0);

    assertEquals("dpop+jwt", header.get("typ").asText());
    assertEquals("ES256", header.get("alg").asText());
    JsonNode jwk = header.get("jwk");
    assertEquals(4, jwk.size());
    assertEquals(binding.publicJwk().get("x"), jwk.get("x").asText());
    assertEquals(binding.publicJwk().get("y"), jwk.get("y").asText());
    assertNull(jwk.get("d"));
  }

  @Test
  public void claimsCarryJtiHtmHtuAndIatFromTheClock() throws Exception {
    Clock fixed = Clock.fixed(Instant.ofEpochSecond(1_796_000_000L), ZoneOffset.UTC);
    DPoPProofFactory clocked = new DPoPProofFactory(fixed);

    JsonNode claims = part(clocked.create(binding, "POST", TOKEN_URI, null, null), 1);

    assertEquals("POST", claims.get("htm").asText());
    assertEquals(TOKEN_URI.toString(), claims.get("htu").asText());
    assertEquals(1_796_000_000L, claims.get("iat").asLong());
    assertTrue(claims.get("jti").asText().length() >= 22);
    assertFalse(claims.has("nonce"));
    assertFalse(claims.has("ath"));
  }

  @Test
  public void htuDropsQueryFragmentAndUserInfo() throws Exception {
    URI uri =
        URI.create("https://user:secret@Host.example.com/services/data/v68.0/query?q=a+b#frag");

    JsonNode claims = part(factory.create(binding, "GET", uri, null, null), 1);

    assertEquals("https://host.example.com/services/data/v68.0/query", claims.get("htu").asText());
  }

  @Test
  public void htuKeepsAnExplicitPort() throws Exception {
    JsonNode claims =
        part(
            factory.create(binding, "GET", URI.create("https://h.example.com:8443/x"), null, null),
            1);

    assertEquals("https://h.example.com:8443/x", claims.get("htu").asText());
  }

  @Test
  public void nonceIsIncludedOnlyWhenGiven() throws Exception {
    assertEquals(
        "n-1",
        part(factory.create(binding, "POST", TOKEN_URI, "n-1", null), 1).get("nonce").asText());
    assertFalse(part(factory.create(binding, "POST", TOKEN_URI, "", null), 1).has("nonce"));
    assertFalse(part(factory.create(binding, "POST", TOKEN_URI, "  ", null), 1).has("nonce"));
  }

  @Test
  public void athIsIncludedOnlyWhenATokenIsGiven() throws Exception {
    JsonNode with = part(factory.create(binding, "GET", TOKEN_URI, null, RFC_TOKEN), 1);
    JsonNode without = part(factory.create(binding, "GET", TOKEN_URI, null, null), 1);

    assertEquals(RFC_ATH, with.get("ath").asText());
    assertFalse(without.has("ath"));
    assertFalse(part(factory.create(binding, "GET", TOKEN_URI, null, ""), 1).has("ath"));
  }

  @Test
  public void accessTokenHashMatchesTheRfc9449Example() {
    assertEquals(RFC_ATH, DPoPProofFactory.accessTokenHash(RFC_TOKEN));
  }

  @Test
  public void everyProofHasANewJti() throws Exception {
    Set<String> ids = new HashSet<>();
    for (int i = 0; i < 500; i++) {
      ids.add(part(factory.create(binding, "GET", TOKEN_URI, "n", "t"), 1).get("jti").asText());
    }

    assertEquals(500, ids.size());
  }

  @Test
  public void signatureVerifiesAgainstTheJwkInTheHeader() throws Exception {
    String proof = factory.create(binding, "GET", TOKEN_URI, "n", RFC_TOKEN);

    assertTrue(verify(proof, publicKeyFromHeader(proof)));
  }

  @Test
  public void signatureDoesNotVerifyAgainstAnotherKey() throws Exception {
    String proof = factory.create(binding, "GET", TOKEN_URI, "n", RFC_TOKEN);
    String other = factory.create(DPoPBinding.generate(), "GET", TOKEN_URI, "n", RFC_TOKEN);

    assertFalse(verify(proof, publicKeyFromHeader(other)));
  }

  @Test
  public void aTamperedPayloadFailsVerification() throws Exception {
    String proof = factory.create(binding, "GET", TOKEN_URI, "n", RFC_TOKEN);
    String[] parts = proof.split("\\.");
    String forgedClaims =
        new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
            .replace("\"GET\"", "\"POST\"");
    String forged =
        parts[0]
            + "."
            + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(forgedClaims.getBytes(StandardCharsets.UTF_8))
            + "."
            + parts[2];

    assertFalse(verify(forged, publicKeyFromHeader(proof)));
  }

  @Test
  public void aRestoredBindingSignsProofsThatVerifyAgainstTheSameJwk() throws Exception {
    DPoPBinding restored = DPoPBinding.of(binding.privateKeyPkcs8(), binding.publicKeyX509());

    String proof = factory.create(restored, "GET", TOKEN_URI, "n", null);

    assertTrue(verify(proof, publicKeyFromHeader(proof)));
    assertEquals(binding.publicJwk().get("x"), part(proof, 0).get("jwk").get("x").asText());
  }

  @Test
  public void badArgumentsAreRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> factory.create(null, "GET", TOKEN_URI, null, null));
    assertThrows(
        IllegalArgumentException.class, () -> factory.create(binding, "", TOKEN_URI, null, null));
    assertThrows(
        IllegalArgumentException.class, () -> factory.create(binding, null, TOKEN_URI, null, null));
    assertThrows(
        IllegalArgumentException.class, () -> factory.create(binding, "GET", null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory.create(binding, "GET", URI.create("/relative/path"), null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory.create(binding, "GET", URI.create("ftp://example.com/x"), null, null));
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** Decodes part 0 (header), 1 (claims) of a compact JWS. */
  private static JsonNode part(String jws, int index) throws Exception {
    String[] parts = jws.split("\\.");
    assertEquals(3, parts.length);
    return MAPPER.readTree(Base64.getUrlDecoder().decode(parts[index]));
  }

  private static PublicKey publicKeyFromHeader(String jws) throws Exception {
    JsonNode jwk = part(jws, 0).get("jwk");
    AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
    parameters.init(new ECGenParameterSpec("secp256r1"));
    ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
    ECPoint point =
        new ECPoint(
            new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("x").asText())),
            new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("y").asText())));
    return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
  }

  /** Verifies the JWS signature, independently of the factory, as raw R||S (RFC 7518 3.4). */
  private static boolean verify(String jws, PublicKey key) throws Exception {
    String[] parts = jws.split("\\.");
    Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
    verifier.initVerify(key);
    verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
    assertEquals(64, signature.length);
    return verifier.verify(signature);
  }
}
