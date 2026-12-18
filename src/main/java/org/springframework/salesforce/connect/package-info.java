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
/**
 * OAuth2 connection support for Salesforce: the service provider, the OAuth2 client, access grants
 * and the PKCE helpers.
 *
 * <p>The DPoP (RFC 9449) parts live here too: {@link
 * org.springframework.salesforce.connect.SalesforceOAuth2Client} has DPoP overloads for the
 * authorization URL, the code exchange, refresh and revoke, and {@link
 * org.springframework.salesforce.connect.DPoPRefreshCoordinator} refreshes a stored credential
 * through a {@link org.springframework.salesforce.connect.DPoPRefreshStore} while saving the
 * rotated refresh token before it returns. A grant that no longer works, including one that
 * predates DPoP, raises {@link
 * org.springframework.salesforce.connect.DPoPReauthorizationRequiredException}. Existing Bearer
 * methods are unchanged.
 */
package org.springframework.salesforce.connect;
