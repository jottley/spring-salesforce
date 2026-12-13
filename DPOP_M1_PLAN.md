# M1 plan: DPoP core + client credentials in the native client

Status: in progress on the `dpop` branch. Steps 1 to 5 of "Order of work" are committed; step 6 is done on the quickstart `dpop` branch. The live DPoP check has been run against an org and passes (4 checks). Based on `DPOP_HANDOFF.md` and `spike/FINDINGS.md` (finding numbers below, "F1" to "F11", refer to the design-consequences list there).

## Scope

In: a framework-light `dpop` package, DPoP for `SalesforceOAuth2Client.clientCredentialsAccess`, and DPoP on REST calls made through `SalesforceTemplate`.
Out (later milestones): authorization code, refresh and revoke (M3), the Spring Security module (M2 and M4), binding persistence SPI beyond encode/decode helpers (M3), Canvas (stays Bearer).
No new dependencies: JDK crypto (ES256 on P-256), Jackson (already a dependency) for the JSON, spring-web (already a dependency) for the interceptor.
Existing behavior unchanged: every current constructor and method stays Bearer-only and keeps passing its tests.

## Package and types

New package `org.springframework.salesforce.dpop`:

| Type | Role |
|---|---|
| `DPoPBinding` | Holds the P-256 key pair. `generate()`, `of(privateKeyPkcs8, publicKeyX509)` and encode accessors so implementers can persist it however they like. `thumbprint()` (RFC 7638, for `dpop_jkt` in M3), `publicJwk()`. `toString()` never shows key material. |
| `DPoPProofFactory` | `String create(DPoPBinding, String method, URI uri, String nonce, String accessToken)`. Header `typ=dpop+jwt`, `alg=ES256`, `jwk`; claims `jti` (fresh 128-bit random each call), `htm`, `htu` (no query or fragment), `iat` (from an injectable `Clock`), `nonce` when given, `ath` when a token is given. Raw R\|\|S signature. |
| `DPoPNonceStore` | Interface: `get(origin, thumbprint)`, `put(origin, thumbprint, nonce)`. `InMemoryDPoPNonceStore` is the default (F2: keyed by origin and key, never by host alone). |
| `DPoPNonceProvider` | Interface the REST interceptor uses: `current(origin, binding)` and `refresh(origin, binding)`. The native client supplies the implementation (below). |
| `DPoPClientHttpRequestInterceptor` | Spring `ClientHttpRequestInterceptor` for REST (F3, F4). |
| `DPoPException` | Fail-closed errors (extends `ApiException`). |

## Native client changes (`SalesforceOAuth2Client`)

The client is shared across users, so the binding is passed per call, never stored on the client (F1):

- `AccessGrant clientCredentialsAccess(String scope, DPoPBinding binding)`.
- Constructor overload taking a `DPoPNonceStore` (default: in-memory).
- `postForToken(parameters, binding)`: send a proof; on `400` with `error=use_dpop_nonce` and a `DPoP-Nonce` header, store the nonce and retry **once** with a new proof; any other error, or a second challenge, is thrown as today. Record `DPoP-Nonce` from any response that carries one.
- Fail closed (F4): if a binding was supplied and the response `token_type` is not `DPoP`, throw `DPoPException`. (Open question: what Salesforce returns when the app does *not* require DPoP and a proof is sent. Not tested; M1 treats it as an error.)
- `DPoPNonceProvider dpopNonceProvider()`: `refresh` sends a no-nonce proof for a `client_credentials` request and reads `DPoP-Nonce` from the `400` (the probe from the spike; works for client credentials, code and refresh probes are untested). Concurrent refreshes for one key are collapsed into one probe.

## Template and provider changes

- `SalesforceTemplate(String accessToken, String instanceUrl, DPoPBinding binding, DPoPNonceProvider nonces)`: installs the DPoP interceptor **instead of** the Bearer one; `ApiRequestInterceptor` stays after it. The token stays a final field, as today.
- `SalesforceServiceProvider.getApi(String accessToken, String instanceUrl, DPoPBinding binding)`: wires in the OAuth client's nonce provider.
- Interceptor behavior, per request: `Authorization: DPoP <token>`, `DPoP: <new proof>` (F3, F5). If the response is `401` with `INVALID_AUTH_HEADER`: close it, call `refresh`, retry **once** with a new proof (new `jti`, `iat = now`), then give up and let `SalesforceErrorHandler` map the second `401` as today. The request body is a byte array, so it is repeatable. Never send Bearer when a binding is configured.
- When no nonce is cached for the REST origin, seed it from the token origin's nonce for the same key (spike did this; instance and token hosts were the same).

## Tests (JUnit 4, `MockRestServiceServer`, written before the code)

1. `DPoPProofFactoryTest`: header and claims; `htu` drops query and fragment; `ath` against the RFC 9449 example vector; signature verifies with the proof's own JWK (raw to DER conversion in the test); `jti` unique over many calls; `iat` from a fixed clock; thumbprint matches an independent RFC 7638 computation; `toString` leaks no key bytes.
2. `InMemoryDPoPNonceStoreTest`: two keys on one origin do not share a nonce; two origins do not share.
3. `SalesforceOAuth2ClientDPoPTest`: first `400 use_dpop_nonce`, second request carries a `DPoP` header whose proof has the nonce and a different `jti`, then `200` with `token_type: DPoP`; a second `use_dpop_nonce` is not retried a second time; other `400`s are not retried; `token_type: Bearer` with a binding throws; existing Bearer methods send no `DPoP` header.
4. `DPoPInterceptorTest` (through `SalesforceTemplate`): headers on a normal call (`ath`, nonce, `htm`, `htu`); `401 INVALID_AUTH_HEADER` triggers one probe and one retry with a new `jti`; a second `401` ends with `InvalidAuthorizationException` and no third request; POST bodies are resent intact; a Bearer header is never sent.
5. Concurrency: many parallel calls on one binding cause a single probe and no data races.
6. Regression: the full existing suite (337 tests) still passes unchanged.
7. Opt-in live check: extend `LiveSalesforceCheck` with a DPoP client-credentials path behind `SF_DPOP=true` (credentials from the untracked env file, nothing printed).

## Build gates (from CLAUDE.md)

Apache header on every new file; `mvn spotless:apply`; Javadoc with `doclint=all` on all members including private ones (`mvn javadoc:jar`); JaCoCo 85% bundle minimum; `mvn test` green. Update `CLAUDE.md` (package list, DPoP notes) and README (DPoP section: My Domain required, key per authorized client, you own persistence).

## Order of work (one commit each, each green)

1. `DPoPBinding`, `DPoPProofFactory` and tests. (done)
2. `DPoPNonceStore`, `InMemoryDPoPNonceStore`, `DPoPNonceProvider` and tests. (done)
3. `SalesforceOAuth2Client` DPoP token path and tests. (done)
4. `DPoPClientHttpRequestInterceptor`, `SalesforceTemplate` and `SalesforceServiceProvider` wiring and tests. (done)
5. Live-check path, README, CLAUDE.md. (done; run live: token is DPoP-bound, signed REST calls work, a bogus nonce is recovered from, Bearer with a bound token is refused)
6. Quickstart (separate repo, after a snapshot is available): the quickstart has no client credentials example today, so add a plain client credentials example first, then a DPoP variant of it. (done on the quickstart `dpop` branch, built against a locally installed 3.1.1-SNAPSHOT; run live against an org with the DPoP app. The pom must be repointed to a published version before it can merge.)

## Risks and open items

- Salesforce behavior when DPoP is optional on the app (see fail-closed above). Partly answered live: when the app *requires* DPoP, a token request with no proof gets `400 invalid_request`, "app requires proof of possession". The optional case is still untested.
- Instance host different from token host: is a nonce for the token host accepted on the instance host? Untested; the seeding rule above assumes yes.
- Probe from a non-client-credentials request (needed in M3) is untested.
- `SalesforceTemplate` mutates `instanceUrl` when accessors are called; DPoP origin handling must read it at request time.
- Public API surface grows; keep the new types small and documented, and mark persistence-related methods as SPI.
