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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Set;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.salesforce.dpop.DPoPBinding;
import org.springframework.salesforce.dpop.DPoPException;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

/**
 * Tests for {@link DPoPAuthorizationRequestCustomizer} and {@link DPoPTokenBindings}.
 *
 * @author Jared Ottley
 */
public class DPoPAuthorizationRequestCustomizerTest {

  private static ClientRegistration registration(String id, boolean secret) {
    ClientRegistration.Builder b =
        ClientRegistration.withRegistrationId(id)
            .clientId("key")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("http://localhost/login/oauth2/code/" + id)
            .scope("api", "refresh_token")
            .authorizationUri("https://example.my.salesforce.com/services/oauth2/authorize")
            .tokenUri("https://example.my.salesforce.com/services/oauth2/token");
    if (secret) {
      b.clientSecret("secret");
    }
    return b.build();
  }

  private static OAuth2AuthorizationRequest resolve(String id, boolean secret, Set<String> ids) {
    DefaultOAuth2AuthorizationRequestResolver resolver =
        new DefaultOAuth2AuthorizationRequestResolver(
            new InMemoryClientRegistrationRepository(registration(id, secret)),
            "/oauth2/authorization");
    resolver.setAuthorizationRequestCustomizer(new DPoPAuthorizationRequestCustomizer(ids));
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/oauth2/authorization/" + id);
    request.setServletPath("/oauth2/authorization/" + id);
    return resolver.resolve(request);
  }

  @Test
  public void aConfidentialClientGetsTheThumbprintAndPkce() {
    OAuth2AuthorizationRequest request = resolve("sf", true, Set.of("sf"));
    DPoPBinding binding = DPoPAuthorizationRequestCustomizer.bindingOf(request);
    assertEquals(binding.thumbprint(), request.getAdditionalParameters().get("dpop_jkt"));
    assertEquals("S256", request.getAdditionalParameters().get("code_challenge_method"));
    assertNotNull(request.getAdditionalParameters().get("code_challenge"));
    assertNotNull(request.getAttribute("code_verifier"));
  }

  @Test
  public void aPublicClientKeepsTheChallengeTheResolverMade() {
    OAuth2AuthorizationRequest request = resolve("sf", false, Set.of("sf"));
    assertNotNull(request.getAdditionalParameters().get("dpop_jkt"));
    assertEquals("S256", request.getAdditionalParameters().get("code_challenge_method"));
  }

  @Test
  public void theKeyIsNeverInTheUrl() {
    OAuth2AuthorizationRequest request = resolve("sf", true, Set.of("sf"));
    DPoPBinding binding = DPoPAuthorizationRequestCustomizer.bindingOf(request);
    String url = request.getAuthorizationRequestUri();
    assertTrue(url.contains("dpop_jkt=" + binding.thumbprint()));
    assertFalse(
        url.contains(java.util.Base64.getUrlEncoder().encodeToString(binding.privateKeyPkcs8())));
    assertFalse(request.getAdditionalParameters().toString().contains("private"));
  }

  @Test
  public void everyLoginGetsANewKey() {
    String a =
        resolve("sf", true, Set.of("sf")).getAdditionalParameters().get("dpop_jkt").toString();
    String b =
        resolve("sf", true, Set.of("sf")).getAdditionalParameters().get("dpop_jkt").toString();
    assertNotEquals(a, b);
  }

  @Test
  public void otherRegistrationsAreLeftAlone() {
    OAuth2AuthorizationRequest request = resolve("other", true, Set.of("sf"));
    assertNull(request.getAdditionalParameters().get("dpop_jkt"));
    assertThrows(DPoPException.class, () -> DPoPAuthorizationRequestCustomizer.bindingOf(request));
  }

  @Test
  public void registrationsAreRequired() {
    assertThrows(
        IllegalArgumentException.class, () -> new DPoPAuthorizationRequestCustomizer(Set.of()));
    assertThrows(
        IllegalArgumentException.class, () -> new DPoPAuthorizationRequestCustomizer(null));
  }

  @Test
  public void tokenBindingsAreFoundByTokenAndForgotten() {
    InMemoryDPoPTokenBindings store = new InMemoryDPoPTokenBindings();
    DPoPBinding binding = DPoPBinding.generate();
    store.save("rt1", binding);
    assertEquals(binding.thumbprint(), store.find("rt1").thumbprint());
    assertNull(store.find("rt2"));
    store.remove("rt1");
    assertNull(store.find("rt1"));
    assertThrows(IllegalArgumentException.class, () -> store.save("rt", null));
    assertThrows(IllegalArgumentException.class, () -> store.find(" "));
    assertNotEquals(DPoPTokenBindings.digest("a"), DPoPTokenBindings.digest("b"));
    assertFalse(DPoPTokenBindings.digest("rt1").contains("rt1"));
  }
}
