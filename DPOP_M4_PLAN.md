# DPoP M4 plan: Spring Security adapter for authorization code and refresh

Status: approved (key per login, lookup by digest of the refresh token, 7.2.0 checked); done. Verified live on 2026-12-17: login, signed REST calls, signed userinfo-based `/me`, two refreshes with a rotated token, and the header name and photo. Still open: a concurrent same-token refresh against Salesforce, the signed-revoke logout traced in a log, and the `LiveSalesforceCheck` refresh section. Builds on M1 to M3 (done) and `spike/FINDINGS.md`.

## Scope

In: authorization code login (`oauth2Login` and `oauth2Client`) and refresh for Salesforce registrations, with DPoP-bound tokens, in the `security` package. The only code that imports `org.springframework.security`.

Out: replacing the quickstart's native login (it stays as the native example; its Spring Security example gets a DPoP variant), existing-token migration and metrics (M5), device and JWT bearer flows.

## What Spring Security 7.0.0 gives us (checked in the jar)

- No client-side DPoP support: no class with "dpop" in `spring-security-oauth2-client` 7.0.0. Everything below is ours.
- `OAuth2AuthorizationCodeGrantRequest` carries the `OAuth2AuthorizationExchange`, so the saved `OAuth2AuthorizationRequest` (and its `attributes`) is visible when the code is exchanged.
- `OAuth2RefreshTokenGrantRequest` carries the registration, access token and refresh token, but **no principal**. A refresh cannot look its key up by user; it must look it up by token.

## Design

Four pieces, all optional to adopt and all sharing the M2 `DPoPBindings`-style seam.

1. **`DPoPAuthorizationRequestResolver`** wraps `DefaultOAuth2AuthorizationRequestResolver`. For a DPoP registration it creates a new `DPoPBinding` per login, adds `dpop_jkt` to the authorization request's additional parameters, forces PKCE (S256), and stores the key bytes in the request's `attributes`. Attributes live in the server-side session next to the `state` and the verifier, never in the URL or a cookie (same rule as M3).
2. **`DPoPAuthorizationCodeTokenResponseClient`** wraps `RestClientAuthorizationCodeTokenResponseClient` with the M2 `DPoPTokenRequestInterceptor`, per request, using the key from the authorization request attributes. Fails closed on a non-`DPOP` token, like the client credentials one.
3. **`DPoPRefreshTokenTokenResponseClient`** does the same for refresh. It finds the key through a new SPI `DPoPTokenBindings` (below).
4. **`DPoPOAuth2AuthorizedClientService`** decorates any `OAuth2AuthorizedClientService`. On `saveAuthorizedClient` it records the key against the refresh token (new and rotated); on remove it forgets it. This is the "persistence" seam: the library persists nothing, the application supplies the SPI.

New SPI `DPoPTokenBindings`: `save(String refreshToken, DPoPBinding)`, `@Nullable DPoPBinding find(String refreshToken)`, `remove(String refreshToken)`. Keyed by the **digest** of the refresh token, not the token. `InMemoryDPoPTokenBindings` for tests and demos only.

`SalesforceDPoP.api(authorizedClient)` already builds the `Salesforce`; it needs a variant that resolves the key through `DPoPTokenBindings` (by the authorized client's refresh token) instead of the per-registration `DPoPBindings`.

## Hard parts and what we do about them

- **Rotation window.** Spring saves the authorized client after the provider returns, so a crash between the Salesforce response and the save loses the rotated token (M3's coordinator closes this by saving first). Spring cannot do that. The decorator narrows it by recording the key for the rotated token the moment the token response client sees it (before returning to Spring), so at least the key is never lost; the refresh token itself is saved by Spring's normal path. Document that this window remains and that the M3 coordinator is the stricter option for the native client.
- **Concurrent refreshes.** `DefaultOAuth2AuthorizedClientManager` does not serialize them. Two refreshes with one token reuse the old token inside the grace window, then revoke the family. The refresh token response client takes a per-refresh-token lock (in process only, documented, same as M3).
- **`invalid_grant`.** Mapped to `ClientAuthorizationException` by Spring; we leave that, add the digest removal from `DPoPTokenBindings`, and document that the app should send the user back through login. No new exception type.
- **Instance URL.** Same as M2: the token URI's origin.
- **Key per login vs per registration.** Client credentials keeps one key per registration (M2). User flows use one key per login, since one key for all users would mean one key stolen binds everyone. Different SPI on purpose.

## Tests

1. Authorize URL carries `dpop_jkt` and a PKCE challenge; the key is in the saved request attributes and not in the URL.
2. Code exchange signs with that key, answers the nonce challenge once, returns a DPoP token; a Bearer response throws `DPoPException`.
3. Authorized client saved: key recorded against the refresh token; a rotated token moves the key.
4. Refresh signs with the key found by token; unknown token fails closed (`DPoPException`), no unsigned request is sent.
5. Two concurrent refreshes for one token do not overlap.
6. `invalid_grant` removes the key and surfaces `ClientAuthorizationException`.
7. `SalesforceDPoP.api` for a user authorized client signs with the right key; Bearer token type throws.
8. No raw token or key in `toString()` of the new classes or in log output.
9. Run under `-Dspring-security.version=7.2.0` as well (the quickstart uses 7.2.0; later versions may add their own DPoP client support, which we must check before M4 ships so we do not duplicate it).

## Order of work (one commit each, each green)

1. (done) `DPoPTokenBindings`, `InMemoryDPoPTokenBindings`, `DPoPAuthorizationRequestCustomizer`, tests 1 and 8.
2. (done) `DPoPAuthorizationCodeTokenResponseClient`, test 2.
3. (done) `DPoPRefreshTokenTokenResponseClient` with lock, `DPoPOAuth2AuthorizedClientService` (removal only: keys are recorded by the two token clients), tests 3 to 6.
4. (done) `SalesforceDPoP.userApi`, test 7.
5. (done) README, CLAUDE.md (local), live check (`SF_DPOP=true`, Spring authorization code needs a browser, so only the quickstart exercises it).
6. (done) Quickstart: the DPoP registration beside the plain one, with `oauth2Client` instead of `oauth2Login` (login would call userinfo with a Bearer header, which a bound token refuses); run live with a real login. Finding: Spring Security redirects to the callback with `error` parameters when the exchange fails, so the callback must report them.

## Decisions (settled)

1. Key per login. 2. Lookup by digest of the refresh token. 3. Spike done: `spring-security-oauth2-client` and `-core` 7.2.0 contain no DPoP client support (no class or resource with "dpop"), so the adapter is ours. Spring 7.x's default resolver already adds PKCE for every authorization code request, so the customizer only adds it if missing. The resolver's `setAuthorizationRequestCustomizer` hook exists, so no resolver wrapper is needed: the piece is a customizer.

## Open decisions (original wording)

1. **Key per login (recommended) or per registration for user flows.** Per login is safer; per registration is simpler but one leaked key binds every user's tokens.
2. **Lookup key for refresh: digest of the refresh token (recommended).** Alternative: digest of the access token, which changes on every refresh and so needs rebinding each time.
3. **Check 7.2.0 and later for built-in client DPoP first.** I recommend a short spike before step 1, so we adapt instead of duplicate if Spring Security has shipped it.

## Risks

- The grace window and concurrent same-token refresh behaviour are still from single runs; repeat before relying on them (carried from M3).
- Spring Security internals we wrap (`RestClientAuthorizationCodeTokenResponseClient`, resolver attributes) may differ across 7.0.0 and 7.2.0; the dual-version test run is the guard.
