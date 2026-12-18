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
package org.springframework.salesforce.security;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.salesforce.connect.Pkce;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames;

/**
 * Makes the authorization request of selected registrations ask for a DPoP-bound token. Set it on
 * {@code DefaultOAuth2AuthorizationRequestResolver.setAuthorizationRequestCustomizer}.
 *
 * <p>For each login it creates a new key (a stolen key then binds one login, not every user), adds
 * its thumbprint as {@code dpop_jkt} and, because Salesforce requires PKCE with it, a S256 PKCE
 * challenge if the resolver did not add one. The key is kept in the authorization request's
 * attributes, which Spring Security stores server-side with the {@code state}; it never appears in
 * the URL. {@link DPoPAuthorizationCodeTokenResponseClient} reads it back when the code is
 * exchanged.
 *
 * @author Jared Ottley
 */
public class DPoPAuthorizationRequestCustomizer
    implements Consumer<OAuth2AuthorizationRequest.Builder> {

  /** The attribute holding the PKCS#8 private key. */
  static final String PRIVATE_KEY_ATTRIBUTE =
      DPoPAuthorizationRequestCustomizer.class.getName() + ".private";

  /** The attribute holding the X.509 public key. */
  static final String PUBLIC_KEY_ATTRIBUTE =
      DPoPAuthorizationRequestCustomizer.class.getName() + ".public";

  /** The registrations that use DPoP. */
  private final Set<String> registrationIds;

  /**
   * Creates the customizer.
   *
   * @param registrationIds the ids of the registrations that must use DPoP
   * @throws IllegalArgumentException if no registration id is given
   */
  public DPoPAuthorizationRequestCustomizer(Set<String> registrationIds) {
    if (registrationIds == null || registrationIds.isEmpty()) {
      throw new IllegalArgumentException("At least one registration id is required");
    }
    this.registrationIds = Set.copyOf(registrationIds);
  }

  @Override
  public void accept(OAuth2AuthorizationRequest.Builder builder) {
    Map<String, Object> seen = new HashMap<>();
    builder.attributes(seen::putAll);
    Object registrationId = seen.get(OAuth2ParameterNames.REGISTRATION_ID);
    if (registrationId == null || !registrationIds.contains(registrationId.toString())) {
      return;
    }
    DPoPBinding binding = DPoPBinding.generate();
    boolean needsPkce = !seen.containsKey(PkceParameterNames.CODE_VERIFIER);
    String verifier = needsPkce ? Pkce.generateCodeVerifier() : null;
    builder.attributes(
        attributes -> {
          attributes.put(PRIVATE_KEY_ATTRIBUTE, binding.privateKeyPkcs8());
          attributes.put(PUBLIC_KEY_ATTRIBUTE, binding.publicKeyX509());
          if (needsPkce) {
            attributes.put(PkceParameterNames.CODE_VERIFIER, verifier);
          }
        });
    builder.additionalParameters(
        parameters -> {
          parameters.put("dpop_jkt", binding.thumbprint());
          if (needsPkce) {
            parameters.put(PkceParameterNames.CODE_CHALLENGE, Pkce.codeChallenge(verifier));
            parameters.put(PkceParameterNames.CODE_CHALLENGE_METHOD, "S256");
          }
        });
  }

  /**
   * Reads the key of a login back from the authorization request.
   *
   * @param request the authorization request that started the login
   * @return the key
   * @throws DPoPException if the request carries no key, which means it was not started with this
   *     customizer; no unsigned request is sent
   */
  static DPoPBinding bindingOf(OAuth2AuthorizationRequest request) {
    Object privateKey = request.getAttribute(PRIVATE_KEY_ATTRIBUTE);
    Object publicKey = request.getAttribute(PUBLIC_KEY_ATTRIBUTE);
    if (!(privateKey instanceof byte[] p) || !(publicKey instanceof byte[] q)) {
      throw new DPoPException(
          "The authorization request carries no DPoP key; start the login with"
              + " DPoPAuthorizationRequestCustomizer.");
    }
    return DPoPBinding.of(p, q);
  }
}
