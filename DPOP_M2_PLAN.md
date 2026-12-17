# M2 plan: Spring Security adapter for client credentials

Status: done. Steps 1 to 6 complete (step 6, the quickstart example, is in `spring-salesforce-quickstart`); live check and quickstart run passed. Builds on M1 (`DPOP_M1_PLAN.md`, done) and the findings in `spike/FINDINGS.md`.

## Scope

In: DPoP for the Spring Security `client_credentials` grant (token requests), and a way to make DPoP-signed REST calls with the resulting `OAuth2AuthorizedClient`, reusing the M1 core. Pulling the nonce handling out of `SalesforceOAuth2Client` into the core so both stacks share one implementation (the point of M2: prove the core is framework-light).
Out: authorization code, refresh and revoke (M3, M4), `OAuth2AuthorizedClientService` decorator and binding persistence (M4), Spring Boot auto-configuration, Canvas.

## What Spring Security 7 gives us (checked against the 7.0.2 jars)

- No client-side DPoP at all: only the resource-server DPoP proof decoder. The proof, nonce and retry logic is ours.
- `OAuth2AccessToken.TokenType.DPOP` exists and `DefaultMapOAuth2AccessTokenResponseConverter` maps `token_type=DPoP` to it, so a DPoP token response is not mangled into Bearer.
- `RestClientClientCredentialsTokenResponseClient` accepts a custom `RestClient`, so a `ClientHttpRequestInterceptor` can sign the token request and see the raw response (needed for the `DPoP-Nonce` header, which the client's exceptions drop).
- It does not keep the token response's `instance_url` in the `OAuth2AuthorizedClient` (known from the quickstart).

## Packaging (decided)

`spring-security-oauth2-client` becomes an **optional** dependency of this jar (the `spring-security.version` property already exists, 7.0.0). The adapter lives in a new package `org.springframework.salesforce.security`, which nothing else references, so users without Spring Security never load it. The core stays in `dpop` with only spring-web.

## Core changes (`dpop`, no Spring Security types)

| Type | Role |
|---|---|
| `DPoPNonceProbe` | Functional interface: send one token endpoint request whose proof has no nonce (the supplied proof header) and return the `DPoP-Nonce` from the `400 use_dpop_nonce` answer. The caller supplies the HTTP client and client authentication. |
| `CachingDPoPNonceProvider` | Implements `DPoPNonceProvider` from a token URI, a `DPoPNonceStore`, a `DPoPProofFactory` and a `DPoPNonceProbe`: `current` (with the token-origin fallback), and `refresh` with the per-key single-flight. This is the logic now private inside `SalesforceOAuth2Client.TokenEndpointNonceProvider`. |
| `DPoPTokenRequestInterceptor` | `ClientHttpRequestInterceptor` for the token endpoint: adds a proof (no `ath`) with the stored nonce, records every `DPoP-Nonce`, and on `400 use_dpop_nonce` retries **once** with the new nonce and a new proof. Any other answer, and a second challenge, pass through. |

`SalesforceOAuth2Client` is moved onto these at the end (step 4); its existing tests must pass unchanged. Until then the logic exists twice, which is why that step is in the plan and not optional.

## Spring adapter (`org.springframework.salesforce.security`)

| Type | Role |
|---|---|
| `DPoPBindings` | `DPoPBinding forRegistration(String registrationId)`. Default `InMemoryDPoPBindings`: one key per registration, created on first use, never persisted (the handoff's decision for client credentials). The interface is the seam M4 persists through. |
| `DPoPClientCredentialsTokenResponseClient` | `OAuth2AccessTokenResponseClient<OAuth2ClientCredentialsGrantRequest>`. Wraps `RestClientClientCredentialsTokenResponseClient`, with a `RestClient` carrying the `DPoPTokenRequestInterceptor` for the registration's binding. Fail closed: a response whose token type is not `DPOP` throws `DPoPException`. |
| `SalesforceDPoP` | Builds a `Salesforce` from an `OAuth2AuthorizedClient`: `api(OAuth2AuthorizedClient client, String instanceUrl)` and `api(OAuth2AuthorizedClient client)`, which uses the origin of the registration's token URI as the instance URL (spike: same host; see risks). Wires `SalesforceTemplate(token, instanceUrl, binding, nonces)` with a `CachingDPoPNonceProvider` whose probe sends a `client_credentials` form with `client_secret_post` through the same `RestClient`. |

Usage: set the response client on `ClientCredentialsOAuth2AuthorizedClientProvider`, build the `OAuth2AuthorizedClientManager` as usual, call `SalesforceDPoP.api(authorizedClient)`.

## Tests (JUnit 5 is not used here; JUnit 4, `MockRestServiceServer`, written before the code)

1. `DPoPTokenRequestInterceptorTest`: first `400 use_dpop_nonce`, retry carries the nonce and a different `jti`; second challenge not retried; other `400` not retried; a nonce on a `200` is remembered; the proof has no `ath`.
2. `CachingDPoPNonceProviderTest`: token-origin fallback; many parallel `refresh` calls cause one probe; a failed probe propagates to all waiters and does not stick.
3. `DPoPClientCredentialsTokenResponseClientTest`: challenge, retry, then a `DPoP` token response whose `OAuth2AccessToken` has token type `DPOP`; `Bearer` back with a binding throws `DPoPException`; two registrations get two keys, one registration keeps its key; no `DPoP` header on a client built without the adapter (existing Bearer client untouched).
4. `SalesforceDPoPTest`: REST call from an `OAuth2AuthorizedClient` carries `Authorization: DPoP`, `ath`, `htm`, `htu`, nonce; stale nonce `401 INVALID_AUTH_HEADER` gives one probe and one retry.
5. End to end through `OAuth2AuthorizedClientManager` with `ClientCredentialsOAuth2AuthorizedClientProvider`: authorize, get a DPoP token, REST call, and a second `authorize` call reuses the unexpired token.
6. The native client suite (`SalesforceOAuth2ClientDPoPTest`, 396 tests overall) passes unchanged after step 4.
7. Opt-in live check: in `SF_DPOP=true` mode also run the Spring path (token and a signed call) against the org.
8. The adapter package is not loaded without Spring Security: a test that the core jar classes load with the Spring Security classes hidden is impractical, so check by inspection: only `security` imports `org.springframework.security`.

## Build gates (from CLAUDE.md)

Apache header on every file; `mvn spotless:apply`; Javadoc with `doclint=all` on all members; JaCoCo 85% (the new package must be covered by tests, not excluded); `mvn test` green. README section for Spring Security users; local CLAUDE.md notes (untracked).

## Order of work (one commit each, each green)

1. Core: `DPoPNonceProbe`, `CachingDPoPNonceProvider`, `DPoPTokenRequestInterceptor` and tests (1, 2).
2. Optional Spring Security dependency; `DPoPBindings`, `InMemoryDPoPBindings`, `DPoPClientCredentialsTokenResponseClient` and tests (3).
3. `SalesforceDPoP` and tests (4, 5).
4. Move `SalesforceOAuth2Client` onto the core pieces; no behavior change (6).
5. Live-check path, README, CLAUDE.md (7).
6. Quickstart (separate repo): a Spring Security client credentials example with DPoP, using the same prefix and safety switch as the native one.

## Risks and open items

- The nonce probe for the Spring path is a client credentials form with `client_secret_post`; whether Salesforce answers the nonce challenge before checking the secret (a wrong secret) is untested. Basic auth is not used with Salesforce here anyway.
- The instance URL defaults to the token URI's origin. Spike used one host for both; a different instance host is still untested. Callers can pass the instance URL explicitly.
- Spring Security 7.0.0 is the declared version; the quickstart runs 7.2.0. The adapter must compile against 7.0.0 and be run against 7.2.0 (the quickstart example covers that).
- An optional dependency in a published jar: make sure nothing in `api`, `connect`, `client`, `canvas` or `dpop` imports Spring Security, or users without it get `NoClassDefFoundError`.
- The in-memory binding is per registration for the life of the process: a restart makes a new key and a new token. Fine for client credentials; it is not a pattern to reuse for authorization code.
