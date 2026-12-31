# Security audit report – Lenswright Android (2026-12-31)

Scope: `origin/main` @ a3382ce, branch `chore/maintenance-2026-12-31`. Static
review only (no device, no active testing). No secret values are printed here.

## Tools

| Tool | Result |
|---|---|
| gitleaks (full history) | 2 hits, false positives (SHA-256 hashes in `shared/.shared-manifest.json`) |
| semgrep (p/security-audit, p/kotlin, p/java on `android/`) | 0 results |
| osv-scanner | `rust/Cargo.lock`: ttf-parser 0.25.1 unmaintained (RUSTSEC-2026-0192), no fix available. Gradle dependencies are not covered (no lockfile). |

## Findings

| ID | Severity | Location | Issue | Status |
|---|---|---|---|---|
| A1 | Low | `AndroidManifest.xml` | `usesCleartextTraffic="true"` app-wide. Needed for the local HTTP API (8101) and the LAN PC server; documented in `docs/ARCHITECTURE.md`. A network security config limited to private ranges is not possible by IP range, so it stays. | Accepted |
| A2 | Info | `rust/Cargo.lock` | ttf-parser unmaintained. | Open, watch upstream |
| A3 | Info | build | Gradle dependencies have no lockfile, so osv-scanner cannot check them. Consider `dependencyLocking`. | Open (decision) |

## Manual review

- API auth: `AuthCheck` uses `MessageDigest.isEqual` (constant time); without a
  token the server stays on loopback.
- Manifest: `allowBackup="false"`, only the launcher activity is exported.
- CI: `contents: read`, actions pinned to SHAs, `persist-credentials: false`.

No Critical/High/Medium issues found.
