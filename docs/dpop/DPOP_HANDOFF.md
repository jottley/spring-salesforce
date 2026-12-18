# DPoP support for spring-salesforce: design handoff

This file captures a planning discussion from claude.ai so work can continue in Claude Code. Treat it as the starting context. Items marked **UNVERIFIED** were not confirmed against Salesforce or the code and must be checked.

## First task for Claude Code

Before writing any code:

1. Read `SalesforceOAuth2Client.java` and the Spring Security integration in this repo.
2. Report back on the "Questions to answer from the code" section below.
3. Propose concrete class and interface names for the core and both adapters, based on what the code actually looks like.
4. Do not start implementing until the Phase 0 spike plan is agreed.

## Goal and scope

Add RFC 9449 DPoP (sender-constrained tokens) support to this library, so that external applications can use DPoP-bound OAuth tokens against Salesforce.

- Salesforce is the only verifier. There is no Spring resource server in the path. We only produce proofs; we never validate them.
- REST channels only. SOAP (`DpopProofHeader`) and Pub/Sub gRPC are out of scope.
- The library supports the **authorization code flow** and the **client credentials flow**.
- For the authorization flow the library supports two client stacks: **Spring Security's OAuth2 client** and its **own client** (`SalesforceOAuth2Client.java`). Both must get DPoP.
- Spring Security version: **7.0.8**.
- DPoP must be opt-in. Existing Bearer behavior stays the default and keeps working.

## Salesforce behavior (from Salesforce docs; verify in a sandbox org)

- The External Client App / connected app must allow DPoP. A DPoP-bound token response has `token_type: DPoP`; refresh tokens are bound too.
- Token requests carry a `DPoP` header containing a proof.
- First token request without a nonce gets HTTP 400 with `error: use_dpop_nonce` and a `DPoP-Nonce` response header. The client retries with that nonce in the proof's `nonce` claim.
- Refresh requests need a unique proof with a valid nonce; an expired nonce returns `use_dpop_nonce` with a new one.
- Resource requests send `Authorization: DPoP <token>` and a `DPoP` header. The proof must include `ath` (base64url, unpadded SHA-256 of the ASCII access token) and a valid nonce. Salesforce documents a nonce as required on every request.
- Username-password flow does not support DPoP (per the open source Salesforce CLI project's docs).
- Salesforce says DPoP-bound tokens work for "supported endpoints". The CLI project lists REST, Tooling, Composite, Bulk API 2.0, Apex REST, Connect, SCIM and Streaming as working. Verify the endpoints we actually use.
- For DPoP sessions the server also returns a separate unbound `ui_sid` for browser/WebView cookie use. Probably irrelevant to this library; confirm.
- Sources: Salesforce Help "OAuth 2.0 DPoP" guide (help.salesforce.com, article `xcloud.remoteaccess_dpop_guide`), Apex `Auth.JWTUtil.generateDPoPProofForToken` reference, `DpopProofHeader` SOAP reference.

### UNVERIFIED (resolve in the Phase 0 spike)

- What status code, body and headers a **stale or wrong nonce** produces on a **resource** endpoint (documented for token and refresh requests only).
- Nonce lifetime, and whether a nonce is **single-use** (some other providers make nonces single-use; Salesforce docs don't say). This matters for concurrent requests.
- Whether a nonce obtained at the token endpoint is accepted by REST endpoints.
- Accepted signing algorithms. Plan: ES256 on P-256 (what the CLI project uses).
- Whether the authorization request supports or requires `dpop_jkt` (binding the code to the key), and whether the code exchange requires a proof.
- Whether PKCE is required or compatible with DPoP on this flow.
- Whether refresh tokens rotate, and what a refresh with the wrong key does.
- Whether the first refresh behaves differently (e.g. `ui_sid` issuance).

## Spring Security findings (7.0.8)

- Spring Security's DPoP support is on the **resource server** and **authorization server** sides. I found **no client-side DPoP** support in the docs. An open Spring Security issue asks for a way to mark a `ClientRegistration` as requiring DPoP. Do not plan on an upgrade rescuing this; it is custom code.
- The resource-server DPoP reference page is only useful here as a reference for proof format and example claims (it uses `NimbusJwtEncoder`, `JwsHeader`, `JwtClaimsSet`). Its examples use RS256 and omit `nonce`, which Salesforce requires. Its `sha256(accessToken)` is a placeholder; `ath` must be base64url unpadded SHA-256 of the ASCII token.
- Spring Security 6.4+ has `RestClient`-based `OAuth2AccessTokenResponseClient` implementations (authorization code, refresh, client credentials). These are the likely hook points for DPoP-aware token requests.
- Spring's client token model is Bearer-centric. Check how `token_type=DPoP` is handled; a custom converter may be needed.

## Architecture decision

DPoP logic must **not** live inside either client, or the two will drift. Use three layers:

1. **Framework-agnostic DPoP core** (plain Java, no Spring types):
   - `DPoPProofFactory`: builds proofs (`typ=dpop+jwt`, `jwk` public key in header; claims `jti`, `htm`, `htu` without query/fragment, `iat`, optional `nonce`, optional `ath`).
   - `DPoPNonceStore`: keyed by host; updated from **every** response carrying `DPoP-Nonce`, including successes.
   - `DPoPBinding` (key + algorithm + metadata) and a `DPoPBindingRepository` interface.
   - A helper that applies DPoP to a request (produces `Authorization` and `DPoP` header values) and recognizes nonce-challenge responses.
2. **Native adapter** inside `SalesforceOAuth2Client`.
3. **Spring adapter**: DPoP-aware token response clients, an `OAuth2AuthorizedClientService` decorator that persists bindings with authorized clients, and a resource `ClientHttpRequestInterceptor`.

Both adapters share the same `DPoPBindingRepository` abstraction so keys persist consistently.

### Key design decisions to confirm

- **Key scope:** one key per authorized client (per user per registration) is the working proposal; it limits blast radius at the cost of more keys to store. Client credentials can use an in-memory key per registration.
- **Key lifecycle:** the key must exist before the code exchange and persist for the life of the refresh token. Refresh must be signed with the same key that obtained the token. During login, carry the key on the saved authorization request (attributes) and move it to the persistent store when the authorized client is saved.
- **Refresh serialization:** serialize refreshes per (registration, principal) to avoid races, especially with refresh-token rotation.
- **Fail closed:** no silent fallback to Bearer when DPoP is enabled.
- **Public API impact:** with Bearer a caller can take a raw access token and call Salesforce. With DPoP a token alone is useless; each request needs its own proof. If callers currently receive raw tokens, the API must expose a request signer (e.g. `headersFor(method, uri)`) or an interceptor, and document that raw-token use is incompatible with DPoP-bound tokens. Determine who makes the REST calls today in both clients.

## Flow summary (client credentials)

1. App sends token request with a proof that has no nonce.
2. Salesforce responds 400 `use_dpop_nonce` plus `DPoP-Nonce` header.
3. App retries with a new proof (new `jti`) that includes the nonce.
4. Salesforce responds 200 with `token_type: DPoP`. App caches token, key and nonce.
5. Each resource call: `Authorization: DPoP <token>` plus a fresh proof (`htm`, `htu`, `ath`, current nonce). Update the nonce store from the response.
6. If the nonce is stale: read the new `DPoP-Nonce`, rebuild the proof, retry **once**.
7. When the token expires, repeat from step 1 (client credentials has no refresh token).

## Reference sketches (starting points, not final)

Proof factory using Spring's own JWT encoder:

```java
class DPoPProofFactory {
    private final NimbusJwtEncoder encoder;
    private final JwsHeader header;

    DPoPProofFactory(ECKey key) { // P-256
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
        this.header = JwsHeader.with(SignatureAlgorithm.ES256)
            .type("dpop+jwt")
            .jwk(key.toPublicJWK().toJSONObject())
            .build();
    }

    String proof(HttpMethod method, URI uri, @Nullable String nonce, @Nullable String accessToken) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
            .id(UUID.randomUUID().toString())
            .issuedAt(Instant.now())
            .claim("htm", method.name())
            .claim("htu", UriComponentsBuilder.fromUri(uri)
                .replaceQuery(null).fragment(null).build().toUriString());
        if (nonce != null) claims.claim("nonce", nonce);
        if (accessToken != null) claims.claim("ath", ath(accessToken));
        return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }

    private static String ath(String token) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(h);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
```

Resource interceptor shape (must run after any Spring interceptor that sets `Bearer`; needs a repeatable body for the retry):

```java
class DPoPInterceptor implements ClientHttpRequestInterceptor {
    public ClientHttpResponse intercept(HttpRequest req, byte[] body,
            ClientHttpRequestExecution exec) throws IOException {
        String token = tokenProvider.currentAccessToken();
        ClientHttpResponse res = send(req, body, exec, token);
        if (isNonceChallenge(res)) {      // shape UNVERIFIED for resource endpoints
            nonceStore.update(res);
            res.close();
            res = send(req, body, exec, token); // one retry, fresh proof
        }
        nonceStore.update(res);
        return res;
    }

    private ClientHttpResponse send(HttpRequest req, byte[] body,
            ClientHttpRequestExecution exec, String token) throws IOException {
        req.getHeaders().set(HttpHeaders.AUTHORIZATION, "DPoP " + token);
        req.getHeaders().set("DPoP", proofs.proof(req.getMethod(), req.getURI(),
            nonceStore.current(req.getURI().getHost()), token));
        return exec.execute(req, body);
    }
}
```

## Milestones

- **M0, sandbox spike:** resolve every UNVERIFIED item above with scripts against a sandbox org. Include authorization code and refresh, a deliberately wrong/stale nonce on resource calls, and concurrency. Output a short findings doc.
- **M1:** DPoP core plus client credentials in the native client (the code we fully control).
- **M2:** Spring adapter for client credentials using the same core. Validates that the core is framework-agnostic.
- **M3:** Authorization code and refresh in the native client, including binding persistence.
- **M4:** Authorization code and refresh in the Spring adapter, including the authorized-client-service decorator and refresh serialization.
- **M5:** Hardening, docs, observability, and migration of existing stored Bearer tokens (a stored Bearer refresh token cannot be used as DPoP-bound).

## Testing plan

- Unit: claim contents, `ath` computation, `htu` normalization, unique `jti`.
- Simulated Salesforce (MockWebServer or WireMock): scripted nonce challenge, expiry, stale nonce, refresh.
- Authorization-code integration test through redirect, callback and code exchange with a binding.
- Restart test: persist authorized client plus binding, restart context, refresh successfully.
- Wrong-key test: lost binding fails cleanly into re-authorization.
- Concurrency test: parallel requests hitting an expired token and a stale nonce.
- Opt-in contract tests against the sandbox org, excluded from default CI.
- Negative: Bearer scheme sent with a bound token; clock skew.

## Security and operations

- Encrypt private keys at rest; document rotation (a new key means a new token, and losing a key forces re-authorization).
- Redact tokens, proofs and private keys in logs; log `DPoP-Nonce` and error bodies at debug during development.
- Metrics: nonce retries, token refreshes, binding misses, DPoP failures.
- Keep proofs fresh: new `jti` and `iat` per request, including retries; keep clock skew small.

## Risks

1. Authorization-flow behavior differing from client credentials (nonce, refresh, rotation).
2. Undocumented stale-nonce behavior on resource endpoints; possible nonce races if single-use.
3. Spring's Bearer-centric token model makes token-type and persistence the most invasive pieces.
4. Behavior drift between the two client stacks if logic is duplicated.
5. Key lifecycle across restarts and multiple instances; persistence differences between the two stacks.
6. Public API break for any caller that uses raw access tokens.
7. Migration of existing authorized clients to bound tokens.

## Questions to answer from the code

- Which HTTP client does `SalesforceOAuth2Client` use for token requests?
- How does it build the authorization request and handle the callback and code exchange (PKCE, state, where state is stored)?
- Where are access and refresh tokens stored, and is there an existing persistence abstraction a binding can attach to?
- How is refresh triggered (proactive, on 401, both) and is it thread-safe?
- Does it expose raw tokens publicly, and who calls those methods? Who makes the Salesforce REST calls: the library or the caller?
- In the Spring path, how is the authorization-code flow wired (login filter, `OAuth2AuthorizedClientManager`, authorized-client service, custom token response clients)?
- Does the library support multiple Salesforce orgs or registrations per application?

## Scope update: Refresh Token Rotation (RTR) and PKCE (agreed)

Driver: Salesforce security change (knowledge article 005466577). From 30 Mar 2027 new installs of apps without RTR, PKCE and one proof-of-possession control (DPoP or IP allowlist), all locked, are blocked. See `spike/FINDINGS.md`.

- RTR is in scope with DPoP. Every refresh returns a new refresh token that must be persisted atomically with the binding, or the next refresh fails.
- The native client must make the rotated token hard to lose: `refreshAccess` already returns it in `AccessGrant`; the binding/token repository must store it. Fix the quickstart's native flow, which keeps the old refresh token.
- Refresh serialization per (registration, principal) becomes a correctness requirement, not an optimization: two concurrent refreshes with a rotating token can invalidate the session.
- Test PKCE + `dpop_jkt` + RTR together; DPoP alone is not the target configuration.
- Spring Security stores a rotated refresh token itself, but the decorator must still carry the binding across the rotation.
- Milestones: M3 (native authorization code and refresh) and M4 (Spring adapter) include RTR. Add an RTR replay test (old refresh token after rotation must fail cleanly into re-authorization).

## Design principle: the library does not own persistence (agreed)

Implementers decide how and where tokens, refresh tokens and DPoP keys are stored. The library only provides the mechanism to hand them over and take them back:

- Small SPI interfaces (for example `DPoPBindingRepository`, and a way to receive a rotated refresh token), with simple in-memory defaults for tests and demos only.
- Every operation that produces something worth persisting (new token, rotated refresh token, new nonce, new binding) must surface it to the caller, through a return value or a callback. Nothing may be silently kept inside the library.
- Every operation that needs persisted state (binding, refresh token) takes it from the caller or from the SPI, never from a hidden field.
- No encryption, session or database choices are made by the library. The quickstart shows one working example; the docs say clearly that it is an example.
- Consequence for RTR: the library must make it impossible to refresh and then lose the new refresh token unnoticed (for example the refresh result always carries it, and a listener is called before the old one is discarded).
