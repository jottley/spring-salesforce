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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The key pair a client uses to sign DPoP proofs (RFC 9449), on the NIST P-256 curve with ES256.
 *
 * <p>A binding is what a DPoP-bound token is tied to: a token obtained with one binding can only be
 * used with proofs signed by the same binding, and losing the private key means the token can no
 * longer be used or refreshed. This library does not store bindings. Persist the encoded keys from
 * {@link #privateKeyPkcs8()} and {@link #publicKeyX509()} wherever suits your application (and
 * protect the private key at rest), then rebuild the binding with {@link #of(byte[], byte[])}.
 *
 * <p>Use one binding per authorized client (per user per app) so that exposing one key exposes one
 * session. Instances are immutable and thread-safe. {@link #toString()} never shows key material.
 *
 * @author Jared Ottley
 */
public final class DPoPBinding {

  /** The order of the NIST P-256 curve; identifies the curve of a key. */
  private static final BigInteger P256_ORDER =
      new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

  /** The number of bytes in a P-256 coordinate. */
  private static final int COORDINATE_BYTES = 32;

  /** The private key used to sign proofs. */
  private final PrivateKey privateKey;

  /** The encoded public key, kept so it can be handed out again. */
  private final byte[] publicKeyX509;

  /** The public key as an unmodifiable JWK with only the members required by RFC 7638. */
  private final Map<String, Object> publicJwk;

  /** The RFC 7638 thumbprint of the public key. */
  private final String thumbprint;

  /**
   * Creates a binding from validated keys.
   *
   * @param privateKey the P-256 private key
   * @param publicKey the matching P-256 public key
   */
  private DPoPBinding(PrivateKey privateKey, ECPublicKey publicKey) {
    this.privateKey = privateKey;
    this.publicKeyX509 = publicKey.getEncoded();
    String x = base64Url(unsigned(publicKey.getW().getAffineX()));
    String y = base64Url(unsigned(publicKey.getW().getAffineY()));
    Map<String, Object> jwk = new LinkedHashMap<>();
    jwk.put("kty", "EC");
    jwk.put("crv", "P-256");
    jwk.put("x", x);
    jwk.put("y", y);
    this.publicJwk = Collections.unmodifiableMap(jwk);
    // RFC 7638: required members only, in lexicographic order, no whitespace
    String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
    this.thumbprint = base64Url(sha256(canonical.getBytes(StandardCharsets.UTF_8)));
  }

  /**
   * Generates a new P-256 key pair.
   *
   * @return a new binding
   * @throws IllegalStateException if the JVM has no P-256 support
   */
  public static DPoPBinding generate() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(new ECGenParameterSpec("secp256r1"));
      KeyPair pair = generator.generateKeyPair();
      return new DPoPBinding(pair.getPrivate(), (ECPublicKey) pair.getPublic());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("This JVM cannot generate P-256 keys", e);
    }
  }

  /**
   * Rebuilds a binding from keys previously taken from {@link #privateKeyPkcs8()} and {@link
   * #publicKeyX509()}.
   *
   * @param privateKeyPkcs8 the private key, PKCS#8 encoded
   * @param publicKeyX509 the public key, X.509 SubjectPublicKeyInfo encoded
   * @return the binding
   * @throws IllegalArgumentException if either key is missing, malformed, not on the P-256 curve,
   *     or the two do not belong together
   */
  public static DPoPBinding of(byte[] privateKeyPkcs8, byte[] publicKeyX509) {
    if (privateKeyPkcs8 == null || publicKeyX509 == null) {
      throw new IllegalArgumentException("Both the private and the public key are required");
    }
    try {
      KeyFactory factory = KeyFactory.getInstance("EC");
      PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(privateKeyPkcs8));
      PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(publicKeyX509));
      if (!(privateKey instanceof ECPrivateKey ecPrivate)
          || !(publicKey instanceof ECPublicKey ecPublic)
          || !P256_ORDER.equals(ecPrivate.getParams().getOrder())
          || !P256_ORDER.equals(ecPublic.getParams().getOrder())) {
        throw new IllegalArgumentException("DPoP keys must be EC keys on the P-256 curve");
      }
      requireMatchingPair(privateKey, publicKey);
      return new DPoPBinding(privateKey, ecPublic);
    } catch (GeneralSecurityException e) {
      throw new IllegalArgumentException("The DPoP keys could not be read", e);
    }
  }

  /**
   * Checks that a private key and a public key belong together by signing and verifying a message.
   *
   * @param privateKey the private key
   * @param publicKey the public key
   * @throws GeneralSecurityException if signing or verifying fails to run
   * @throws IllegalArgumentException if the keys do not belong together
   */
  private static void requireMatchingPair(PrivateKey privateKey, PublicKey publicKey)
      throws GeneralSecurityException {
    byte[] message = "dpop-key-check".getBytes(StandardCharsets.US_ASCII);
    Signature signer = Signature.getInstance("SHA256withECDSA");
    signer.initSign(privateKey);
    signer.update(message);
    byte[] signature = signer.sign();
    Signature verifier = Signature.getInstance("SHA256withECDSA");
    verifier.initVerify(publicKey);
    verifier.update(message);
    if (!verifier.verify(signature)) {
      throw new IllegalArgumentException("The DPoP private and public keys do not match");
    }
  }

  /**
   * Returns the RFC 7638 thumbprint of the public key, the value sent as {@code dpop_jkt} when
   * requesting an authorization code.
   *
   * @return the base64url-encoded SHA-256 thumbprint
   */
  public String thumbprint() {
    return thumbprint;
  }

  /**
   * Returns the public key as a JWK, the form placed in the {@code jwk} header of each proof.
   *
   * @return an unmodifiable map with {@code kty}, {@code crv}, {@code x} and {@code y}
   */
  public Map<String, Object> publicJwk() {
    return publicJwk;
  }

  /**
   * Returns the private key for persistence. Treat it as a secret and encrypt it at rest.
   *
   * @return a copy of the PKCS#8 encoding of the private key
   */
  public byte[] privateKeyPkcs8() {
    return privateKey.getEncoded();
  }

  /**
   * Returns the public key for persistence.
   *
   * @return a copy of the X.509 SubjectPublicKeyInfo encoding of the public key
   */
  public byte[] publicKeyX509() {
    return publicKeyX509.clone();
  }

  /**
   * Returns the private key for signing proofs; not part of the public API.
   *
   * @return the private key
   */
  PrivateKey privateKey() {
    return privateKey;
  }

  /**
   * Describes the binding by its thumbprint only.
   *
   * @return a description that never contains key material
   */
  @Override
  public String toString() {
    return "DPoPBinding[thumbprint=" + thumbprint + "]";
  }

  /**
   * Converts a non-negative number to a fixed-width unsigned big-endian array.
   *
   * @param value the number
   * @return {@value #COORDINATE_BYTES} bytes
   */
  private static byte[] unsigned(BigInteger value) {
    byte[] raw = value.toByteArray();
    byte[] fixed = new byte[COORDINATE_BYTES];
    int length = Math.min(raw.length, COORDINATE_BYTES);
    System.arraycopy(raw, raw.length - length, fixed, COORDINATE_BYTES - length, length);
    return fixed;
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

  /**
   * Computes the SHA-256 digest.
   *
   * @param bytes the input
   * @return the digest
   */
  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
