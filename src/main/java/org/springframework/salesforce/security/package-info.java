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
 * Spring Security integration for DPoP (RFC 9449) with Salesforce.
 *
 * <p>This package is the only one that uses Spring Security types, and Spring Security is an
 * optional dependency of this library. Applications that do not use it never load these classes.
 *
 * <p>Spring Security has no client-side DPoP, so these classes add it:
 *
 * <ul>
 *   <li>Client credentials: {@link
 *       org.springframework.salesforce.security.DPoPClientCredentialsTokenResponseClient} with
 *       {@link org.springframework.salesforce.security.DPoPBindings}.
 *   <li>User login: {@link
 *       org.springframework.salesforce.security.DPoPAuthorizationRequestCustomizer} (a key per
 *       login), {@link
 *       org.springframework.salesforce.security.DPoPAuthorizationCodeTokenResponseClient} and
 *       {@link org.springframework.salesforce.security.DPoPRefreshTokenTokenResponseClient}, with
 *       the key found by refresh token through {@link
 *       org.springframework.salesforce.security.DPoPTokenBindings}.
 *   <li>Calls: {@link org.springframework.salesforce.security.SalesforceDPoP} builds a signed
 *       {@code Salesforce} from an authorized client.
 * </ul>
 *
 * <p>The in-memory binding stores are for tests and demos; persist keys yourself and never log
 * them.
 */
package org.springframework.salesforce.security;
