# M3 plan: authorization code and refresh in the native client

Status: approved (store and coordinator shape, re-authorization exception, quickstart as the live test); done. Builds on M1 and M2 (done) and the findings in `spike/FINDINGS.md` (authorization code, refresh, rotation and revoke were all checked live on 2026-12-01).

## Scope

In: DPoP for `SalesforceOAuth2Client` authorization code (with PKCE), refresh (with refresh token rotation, RTR) and revoke; a small persistence SPI plus a refresh coordinator that makes it hard to lose a rotated refresh token; the quickstart's native login flow with DPoP, which is also the real end-to-end test (it needs a browser login).
Out: the Spring Security adapter for these flows and the authorized-client-service decorator (M4), existing-token migration, metrics, device and JWT bearer flows (M5).

## What the spike fixed (design inputs)

- The authorization request must carry `dpop_jkt` (the key's RFC 7638 thumbprint) or Salesforce rejects it at the authorize step, so **the key exists before the redirect**.
- Code exchange needs a proof, and answers `400 use_dpop_nonce` first; the retry gets `200`, `token_type: DPoP`, a refresh token.
- A refresh signed with another key fails cleanly (`invalid_dpop_proof`) without revoking anything. No proof gives `400 invalid_request` "app requires proof of possession".
- RTR: every refresh returns a new refresh token. The old one still works for roughly 10 to 30 s; replaying it after that revokes the whole family (the user must re-authorize). Expired and revoked both say `invalid_grant`, so a client cannot tell them apart.
- Revoke needs a proof. Today's `revokeToken(token)` sends none, fails with a misleading `invalid_token`, and leaves the session alive. A successful revoke also kills the access token.
- Nonces are per key and come from the token endpoint; the M1/M2 core already handles that (`DPoPTokenRequestInterceptor`, `CachingDPoPNonceProvider`).

## Core and client changes

All additive: existing Bearer methods are unchanged.

| Change | Notes |
|---|---|
| `buildAuthorizeUrl(redirectUri, scope, state, codeChallenge, DPoPBinding)` | Adds `dpop_jkt`. PKCE is expected with it, so a null or blank challenge with a binding throws `IllegalArgumentException` (fail early: the target configuration is PKCE + `dpop_jkt` + RTR). |
| `exchangeForAccess(code, redirectUri, codeVerifier, DPoPBinding)` | Uses the existing `postForToken(parameters, binding)`: proof, one nonce retry, `DPoPException` if the token is not `DPoP`. |
| `refreshAccess(refreshToken, DPoPBinding)` | Same path. The returned `AccessGrant` always carries the rotated refresh token. |
| `revokeToken(token, DPoPBinding)` | Posts the token with a proof (and the nonce, retried once on `use_dpop_nonce`). Today's overload stays and its Javadoc warns that it does not revoke a DPoP-bound token. |
| `DPoPReauthorizationRequiredException` | Extends `DPoPException`. Thrown by the coordinator (below) when refresh fails with `invalid_grant`; the message says expiry, revocation and reuse detection cannot be told apart. The low-level `refreshAccess` still throws the plain `HttpClientErrorException`, as today. |
| Wrong key | `invalid_dpop_proof` stays an `HttpClientErrorException`; the Javadoc and README say what it means. Not a re-authorization case. |

Public clients (no secret) already skip `client_secret`; the spike says Salesforce allows it for code exchange and refresh but it is untested, so it gets a live check, not an assumption.

## Persistence SPI and refresh coordinator

The agreed principle: the library owns no persistence and keeps nothing silently. Everything worth persisting is handed to the caller, and the rotated refresh token is the dangerous one.

| Type | Role |
|---|---|
| `DPoPRefreshStore` (SPI) | `Credential load(String key)` and `void save(String key, Credential credential)`, plus `void invalidate(String key)`. `Credential` is a record of the refresh token, the `DPoPBinding` and the last instance URL. The key is whatever the application uses for a user or session. In-memory default `InMemoryDPoPRefreshStore` for tests and demos only. |
| `DPoPRefreshCoordinator` | `AccessGrant refresh(String key)`: takes a lock **per key**, loads the credential, calls `refreshAccess(refreshToken, binding)`, **saves the rotated refresh token before returning** the access token, and on `invalid_grant` calls `invalidate(key)` and throws `DPoPReauthorizationRequiredException`. |
| `RotatedTokenNotPersistedException` | If `save` throws after Salesforce has already rotated, the exception carries the new `AccessGrant` so the caller can still persist the token by other means. This is the "never lose it unnoticed" rule from the handoff. |

Limits to document, not to hide: the lock is in-process. A deployment with several instances must serialize in its store (for example a row lock or compare-and-set in `save`); the SPI Javadoc says so. The 10 to 30 s grace window makes an occasional overlap survivable, but a replay after it revokes the family.

The key for a login is created before the redirect, held with the PKCE verifier and `state` for the callback, and then stored with the first credential: the quickstart shows this.

## Tests (JUnit 4, `MockRestServiceServer`, written before the code)

1. Authorize URL: `dpop_jkt` equals the binding's thumbprint; PKCE required with a binding; the Bearer URL is unchanged.
2. Code exchange: challenge, retry with nonce and new `jti`, `DPoP` token with refresh token; a Bearer response with a binding throws `DPoPException`; no proof header on the Bearer overload.
3. (done) Refresh: signed, rotated token returned; wrong key gives `invalid_dpop_proof` untouched; no proof case; stale nonce retried once.
4. Revoke: proof and nonce sent, `200` empty; the old overload still sends none.
5. Coordinator: refresh saves the rotated token before returning (order checked); two concurrent refreshes for one key run one after the other and the second uses the new token; different keys do not block each other; `save` failure surfaces the grant; `invalid_grant` invalidates and throws the re-authorization exception.
6. **RTR replay:** after a rotation, the old token (mock returns `invalid_grant`) goes cleanly into re-authorization, and the coordinator does not retry it.
7. Restart: build a new store and coordinator from the persisted credential (key via `privateKeyPkcs8()`/`publicKeyX509()`) and refresh successfully.
8. Existing client suite (`SalesforceOAuth2ClientDPoPTest` and the rest) passes unchanged.
9. Live check, opt-in: needs a browser login, so it cannot be fully automated. The quickstart native flow is the live test (below); `LiveSalesforceCheck` gains an optional refresh section that runs when `SF_DPOP_REFRESH_TOKEN` and a base64 `SF_DPOP_KEY` (PKCS#8 and X.509, as the quickstart can print) are set, and rotates, refreshes twice, signs a call and revokes. Never printed, never committed.

## Quickstart (separate repo, `spring-salesforce-quickstart`)

- Native login with DPoP: the key is created at `login` and held in the session beside `state` and the PKCE verifier; `callback` exchanges the code with it; the session stores the credential through a `DPoPRefreshStore` (session-backed, labelled as an example).
- Fix the known RTR bug in `SpringSalesforceController.call`, which keeps the old refresh token after a refresh.
- Logout revokes with `revokeToken(token, binding)`.
- Needs a connected app with PKCE, RTR and DPoP and a My Domain URL for the authorize step (gateway URLs are expected to fail; untested).

## Build gates (from CLAUDE.md)

Apache header on every file; `mvn spotless:apply`; Javadoc with `doclint=all` on all members; JaCoCo 85%; `mvn test` green and also run with `-Dspring-security.version=7.2.0`. README section; CLAUDE.md notes (local).

## Order of work (one commit each, each green)

1. Client: `dpop_jkt` authorize URL, DPoP code exchange, DPoP refresh, DPoP revoke, `DPoPReauthorizationRequiredException`, and tests 1 to 4, 8.
2. (done) SPI and coordinator: `DPoPRefreshStore`, `InMemoryDPoPRefreshStore`, `DPoPRefreshCoordinator`, `RotatedTokenNotPersistedException`, and tests 5 to 7.
3. (done) Live check refresh section, README and CLAUDE.md.
4. (done) Quickstart: native DPoP login, RTR fix, DPoP logout; run it live with a real login.

## Risks and open items

- Rotation behavior is from one run of each measurement (grace of 10 to 30 s). Repeat it, and test two truly concurrent refreshes with the same token, before relying on the numbers.
- The coordinator's lock is per process. Multi-instance safety is the implementer's, through the store.
- Whether a nonce probe can use a bogus `code` or `refresh_token` is untested, so the probe stays a `client_credentials` request. That needs the app to allow client credentials; if it does not, the first signed token request after a restart gets its nonce from the `use_dpop_nonce` answer anyway, so only the REST-call probe is affected.
- Authorization code on a `login.salesforce.com` or `test.salesforce.com` gateway is expected to fail for DPoP; document My Domain as the requirement.
- The state held between `login` and `callback` now includes a private key. It must live where the verifier already lives (the server-side session), never in a cookie or a URL.
- A stored Bearer refresh token cannot be used as DPoP-bound (migration is M5).
