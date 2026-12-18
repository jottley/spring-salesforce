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
 * Support for DPoP (RFC 9449) sender-constrained OAuth tokens with Salesforce.
 *
 * <p>A DPoP-bound token can only be used together with a fresh proof signed by the key it was
 * issued to. {@link org.springframework.salesforce.dpop.DPoPBinding} is that key pair and {@link
 * org.springframework.salesforce.dpop.DPoPProofFactory} builds the proofs. This library does not
 * store keys, tokens or nonces: you decide where they live and pass them in.
 *
 * <p>The pieces:
 *
 * <ul>
 *   <li>Nonces: {@link org.springframework.salesforce.dpop.DPoPNonceStore} keeps them by origin and
 *       key; {@link org.springframework.salesforce.dpop.DPoPTokenRequestInterceptor} answers a
 *       token endpoint challenge with one retry; {@link
 *       org.springframework.salesforce.dpop.DPoPClientHttpRequestInterceptor} signs REST calls and
 *       retries once after a refresh from a {@link
 *       org.springframework.salesforce.dpop.DPoPNonceProvider}.
 *   <li>Observation: {@link org.springframework.salesforce.dpop.DPoPObserver} reports nonce
 *       challenges, refreshes, missing keys and failures, never a token, key, proof or nonce.
 *   <li>Failures: {@link org.springframework.salesforce.dpop.DPoPException} for a request that
 *       would otherwise fall back to Bearer or send something unsigned.
 * </ul>
 *
 * <p>Salesforce requires a My Domain URL for DPoP. See the DPoP guide in the project README.
 */
package org.springframework.salesforce.dpop;
