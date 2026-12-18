# DPoP working notes

How DPoP support was designed, built and checked against a real org. The user-facing guide is the "DPoP" section of the main [README](../../README.md); these are the background.

| File | What it is |
|---|---|
| [DPOP_HANDOFF.md](DPOP_HANDOFF.md) | The original brief: what DPoP is, what Salesforce requires, the milestones M0 to M5 |
| [DPOP_M1_PLAN.md](DPOP_M1_PLAN.md) | M1: proofs, binding, nonce handling, client credentials on the native path |
| [DPOP_M2_PLAN.md](DPOP_M2_PLAN.md) | M2: the Spring Security adapter for client credentials |
| [DPOP_M3_PLAN.md](DPOP_M3_PLAN.md) | M3: authorization code, refresh (with rotation) and revoke on the native client |
| [DPOP_M4_PLAN.md](DPOP_M4_PLAN.md) | M4: login and refresh through Spring Security |
| [DPOP_M5_PLAN.md](DPOP_M5_PLAN.md) | M5: observer, hardening, migration, docs, release |
| [spike/FINDINGS.md](spike/FINDINGS.md) | What Salesforce actually does, checked live (the source for the README's troubleshooting table) |
| [spike/](spike/) | The JDK-only probe program that produced those findings. See [spike/README.md](spike/README.md); it writes to `spike/out/`, which is gitignored and holds tokens and a private key |

The plans record decisions and their reasons; where a plan and the code disagree, the code and the README win.
