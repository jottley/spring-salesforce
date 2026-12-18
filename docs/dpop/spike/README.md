# DPoP Phase 0 spike

JDK-only experiments against a real org. Output goes to `docs/dpop/spike/out/` (gitignored; `state.properties` holds tokens and a private key, so never commit or share it). Logs redact token values and never print proofs.

## Setup

External Client App needs: DPoP enabled, client credentials flow enabled with a run-as user, authorization code flow with callback `http://localhost:8080/login/oauth2/code/salesforce`, scopes `api refresh_token`.

Load credentials from your untracked env file (do not paste them into the terminal history or chat):

```bash
set -a; source ./harness.testing.env; set +a   # SF_LOGIN_URL, SF_CLIENT_ID, SF_CLIENT_SECRET
```

Optional: `SF_API_VERSION` (default v68.0), `SF_SCOPE`, `SF_APEX_PATH`, `SF_REDIRECT_URI`.
Use your My Domain URL for `SF_LOGIN_URL` (client credentials requires it).

## Run order

```bash
java docs/dpop/spike/Spike.java cc          # client credentials: nonce challenge, retry, token_type
java docs/dpop/spike/Spike.java rest        # nonce behaviour on REST, single-use, parallel, endpoint coverage
java docs/dpop/spike/Spike.java neg         # things that should fail, and how
java docs/dpop/spike/Spike.java userinfo
java docs/dpop/spike/Spike.java nonce       # fresh nonce from the token endpoint vs the saved one, on REST
java docs/dpop/spike/Spike.java lifetime    # nonce age, about 20 minutes
java docs/dpop/spike/Spike.java auth        # authorization code (browser step); repeat with: auth jkt | auth noproof | auth nopkce
java docs/dpop/spike/Spike.java refresh     # wrong key, no proof, bad nonce, rotation, replay of old token
java docs/dpop/spike/Spike.java revoke      # destroys the token; run last
```

Each command appends to `docs/dpop/spike/out/<command>.log`. `auth` replaces the stored token and key, so rerun `rest`/`neg` after it to cover user tokens too.
