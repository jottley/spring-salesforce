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

import org.jspecify.annotations.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;

/**
 * Decorates an {@link OAuth2AuthorizedClientService} so that removing an authorized client (log
 * out, revoke) also forgets the DPoP key recorded for its refresh token. The keys themselves are
 * recorded when tokens are issued, by {@link DPoPAuthorizationCodeTokenResponseClient} and {@link
 * DPoPRefreshTokenTokenResponseClient}. Everything else is passed through unchanged.
 *
 * @author Jared Ottley
 */
public class DPoPOAuth2AuthorizedClientService implements OAuth2AuthorizedClientService {

  /** The service that stores the authorized clients. */
  private final OAuth2AuthorizedClientService delegate;

  /** Where the keys of refresh tokens are recorded. */
  private final DPoPTokenBindings tokenBindings;

  /**
   * Creates the decorator.
   *
   * @param delegate the service that stores the authorized clients
   * @param tokenBindings where the key of each refresh token is recorded
   * @throws IllegalArgumentException if an argument is missing
   */
  public DPoPOAuth2AuthorizedClientService(
      OAuth2AuthorizedClientService delegate, DPoPTokenBindings tokenBindings) {
    if (delegate == null || tokenBindings == null) {
      throw new IllegalArgumentException("A delegate and token bindings are required");
    }
    this.delegate = delegate;
    this.tokenBindings = tokenBindings;
  }

  @Override
  public <T extends OAuth2AuthorizedClient> @Nullable T loadAuthorizedClient(
      String clientRegistrationId, String principalName) {
    return delegate.loadAuthorizedClient(clientRegistrationId, principalName);
  }

  @Override
  public void saveAuthorizedClient(
      OAuth2AuthorizedClient authorizedClient, Authentication principal) {
    delegate.saveAuthorizedClient(authorizedClient, principal);
  }

  @Override
  public void removeAuthorizedClient(String clientRegistrationId, String principalName) {
    OAuth2AuthorizedClient client =
        delegate.loadAuthorizedClient(clientRegistrationId, principalName);
    if (client != null && client.getRefreshToken() != null) {
      tokenBindings.remove(client.getRefreshToken().getTokenValue());
    }
    delegate.removeAuthorizedClient(clientRegistrationId, principalName);
  }
}
