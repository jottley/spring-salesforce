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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Map;
import org.junit.Test;

/**
 * Tests for {@link DPoPBinding}: key generation, persistence round trip, validation and the RFC
 * 7638 thumbprint.
 *
 * @author Jared Ottley
 */
public class DPoPBindingTest {

  @Test
  public void generateProducesAP256KeyWithAPublicJwk() {
    DPoPBinding binding = DPoPBinding.generate();

    Map<String, Object> jwk = binding.publicJwk();
    assertEquals("EC", jwk.get("kty"));
    assertEquals("P-256", jwk.get("crv"));
    assertEquals(43, ((String) jwk.get("x")).length());
    assertEquals(43, ((String) jwk.get("y")).length());
    assertEquals(4, jwk.size()); // never the private member "d"
  }

  @Test
  public void twoGeneratedBindingsHaveDifferentThumbprints() {
    assertNotEquals(DPoPBinding.generate().thumbprint(), DPoPBinding.generate().thumbprint());
  }

  @Test
  public void thumbprintMatchesAnIndependentRfc7638Computation() throws Exception {
    DPoPBinding binding = DPoPBinding.generate();
    Map<String, Object> jwk = binding.publicJwk();
    // RFC 7638: required members only, in lexicographic order, no whitespace
    String canonical =
        "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\""
            + jwk.get("x")
            + "\",\"y\":\""
            + jwk.get("y")
            + "\"}";
    byte[] hash =
        MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));

    assertEquals(
        Base64.getUrlEncoder().withoutPadding().encodeToString(hash), binding.thumbprint());
  }

  @Test
  public void encodedKeysRestoreTheSameBinding() {
    DPoPBinding original = DPoPBinding.generate();

    DPoPBinding restored = DPoPBinding.of(original.privateKeyPkcs8(), original.publicKeyX509());

    assertEquals(original.thumbprint(), restored.thumbprint());
    assertEquals(original.publicJwk(), restored.publicJwk());
  }

  @Test
  public void encodedKeysAreCopies() {
    DPoPBinding binding = DPoPBinding.generate();
    byte[] first = binding.privateKeyPkcs8();
    first[0] ^= 0x7F;

    assertFalse(java.util.Arrays.equals(first, binding.privateKeyPkcs8()));
    // and the binding still works after the caller changed its copy
    DPoPBinding.of(binding.privateKeyPkcs8(), binding.publicKeyX509());
  }

  @Test
  public void ofRejectsAPrivateKeyThatDoesNotMatchThePublicKey() {
    DPoPBinding one = DPoPBinding.generate();
    DPoPBinding other = DPoPBinding.generate();

    assertThrows(
        IllegalArgumentException.class,
        () -> DPoPBinding.of(one.privateKeyPkcs8(), other.publicKeyX509()));
  }

  @Test
  public void ofRejectsAKeyOnAnotherCurve() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp384r1"));
    KeyPair p384 = generator.generateKeyPair();

    assertThrows(
        IllegalArgumentException.class,
        () -> DPoPBinding.of(p384.getPrivate().getEncoded(), p384.getPublic().getEncoded()));
  }

  @Test
  public void ofRejectsGarbageAndNulls() {
    assertThrows(
        IllegalArgumentException.class, () -> DPoPBinding.of(new byte[] {1, 2, 3}, new byte[] {4}));
    assertThrows(IllegalArgumentException.class, () -> DPoPBinding.of(null, new byte[] {1}));
    assertThrows(IllegalArgumentException.class, () -> DPoPBinding.of(new byte[] {1}, null));
  }

  @Test
  public void toStringShowsTheThumbprintAndNoKeyMaterial() {
    DPoPBinding binding = DPoPBinding.generate();
    String text = binding.toString();

    assertTrue(text.contains(binding.thumbprint()));
    String privateKey = Base64.getEncoder().encodeToString(binding.privateKeyPkcs8());
    assertFalse(text.contains(privateKey));
    assertFalse(text.contains(binding.publicJwk().get("x").toString()));
  }
}
