# Glide Security & Launch-Readiness Audit Changelog

This document explains, in plain language, the security, reliability, and privacy improvements made during the pre-launch hardening audit of **Glide**.

---

## 1. Prevented One Connected Device from Cancelling Another Device's Upload

- **Problem in simple words:** When a phone was uploading a file to the PC, the server did not always check whether a "cancel upload" request or a corrupted file chunk came from the same phone that started the upload. Also, if a background error happened inside the failed-login tracker, the server could crash instead of recovering.
- **Why this could be harmful:** If multiple devices were connected at the same time, one device could accidentally or maliciously cancel another device's active file transfer. A crash in the failed-login tracker could stop the local server until the app was restarted.
- **What changed & which file:** Updated [`src-tauri/src/server.rs`](src-tauri/src/server.rs) so both upload cancellation (`upload_abort`) and incoming file chunks (`upload_chunk`) verify that the requesting device owns the upload before making changes or aborting on a decryption error. Replaced rigid `.unwrap()` lock calls on the rate limiter with safe lock recovery (`.unwrap_or_else(|e| e.into_inner())`).
- **How it was confirmed:** Verified by automated Rust compiler checks (`cargo check`), linter checks (`cargo clippy`), and the end-to-end encrypted transfer test suite (`cargo test`) in GitHub Actions.

---

## 2. Hardened Link Threat Detection & Added Automated Security Tests

- **Problem in simple words:** Glide's built-in link scanner checks shared text messages for dangerous links (like direct `.exe` installers or raw public IP addresses). Previously, adding a `#` anchor to the end of a link (for example, `https://example.com/setup.exe#readme`) could hide the `.exe` ending from the scanner. Also, valid private network addresses in the `172.16.0.0–172.31.255.255` range were mistakenly flagged as dangerous public IPs.
- **Why this could be harmful:** A malicious link could bypass the dangerous-file warning by appending `#something`, while harmless corporate or home router links on `172.16.x.x` networks showed false warnings.
- **What changed & which file:** Updated [`src-tauri/src/security.rs`](src-tauri/src/security.rs) so `analyze_text_links` strips both `?` query strings and `#` fragments before checking file extensions, and uses the built-in RFC 1918 private network check (`is_private_lan_ip`, covering `172.16.0.0/12`). Added automated Rust unit tests for both `sanitize_filename` and `analyze_text_links`.
- **How it was confirmed:** Confirmed via `cargo test` in GitHub Actions, which runs the new unit tests for path traversal, Windows reserved filenames, `#` fragment bypasses, and private vs. public IP handling.

---

## 3. Fixed Temporary Zip Disk Leaks, Clean Tunnel Shutdown, and UI Responsiveness

- **Problem in simple words:**
  1. When you shared a folder with your phone, Glide created a temporary `.zip` file behind the scenes. Removing that folder from the share list removed it from the screen, but left the temporary `.zip` file sitting on your hard drive.
  2. Quitting Glide from the system tray exited immediately without cleanly stopping an active Universal Mode tunnel.
  3. Updating the Windows right-click "Send with Glide" menu ran directly on the app's background worker thread, which could briefly stall other background tasks.
- **Why this could be harmful:** Sharing large folders repeatedly could silently waste gigabytes of disk space; leaving a tunnel process orphaned on quit could leave background network processes running; blocking worker threads can cause UI hiccups.
- **What changed & which file:** Updated [`src-tauri/src/lib.rs`](src-tauri/src/lib.rs) so `remove_shared_file` safely deletes temporary `.zip` files inside Glide's temp folder (never touching your original files), the tray "Quit Glide" action cleanly stops `state.tunnel` before exiting, and `apply_os_context_menu` runs inside `tokio::task::spawn_blocking`.
- **How it was confirmed:** Confirmed via zero-warning Rust compilation (`cargo check`), Clippy linting (`cargo clippy`), and automated tests (`cargo test`) in GitHub Actions.

---

## 4. Removed Personal Username from Demo Preview Paths

- **Problem in simple words:** The browser design-preview mode contained example file paths referencing a personal Windows username (`Vorpilo`).
- **Why this could be harmful:** Exposing personal usernames in source code leaks unnecessary personal details and looks unpolished for public distribution.
- **What changed & which file:** Updated [`src/hooks/useGlide.ts`](src/hooks/useGlide.ts) to replace `Vorpilo` with a generic `Demo` username in the mock preview paths.
- **How it was confirmed:** Confirmed via frontend TypeScript type-checking and production build (`npm run build`) in GitHub Actions.

---

## 5. Strengthened Automated Security & Quality Checks (CI)

- **Problem in simple words:** The automated pull-request check workflow did not restrict its GitHub token permissions, did not audit JavaScript packages for known high-severity vulnerabilities, did not run a full frontend production build or Rust Clippy linter, and did not scan for accidentally committed secrets.
- **Why this could be harmful:** Vulnerable packages, lint issues, broken production bundles, or accidental API keys could slip into the main branch unnoticed.
- **What changed & which file:** Updated [`.github/workflows/ci-check.yml`](.github/workflows/ci-check.yml) to enforce least-privilege `permissions: contents: read`, run `npm ci`, `npm audit --audit-level=high`, `npm run build`, `cargo check --all-targets` with `-D warnings`, `cargo clippy --all-targets -- -D warnings`, `cargo test`, and a lightweight secret-pattern scan. *(Note: GitHub CodeQL was intentionally not added because this repository is private on GitHub Free, where CodeQL requires GitHub Advanced Security.)*
- **How it was confirmed:** Confirmed by running the updated workflow live on this pull request in GitHub Actions until every step passed green.

## Keep local files out of commits

Glide had no root ignore rules. Local configuration could be shared accidentally and generated files could make reviews difficult. Added `.gitignore` for local environment files and build output. The example configuration and dependency lock files remain visible to Git.

Added `tests/ignore.test.mjs` to check both ignored and allowed paths with Git. Run with `node --test tests/ignore.test.mjs`. See the verification section below.

## Keep restarted transfers visible

An old cleanup timer could hide a new progress update with the same transfer ID. In `src/hooks/useGlide.ts` and `src/hooks/progressTimers.ts`, new updates cancel stale timers, and closing the view clears outstanding timers. This changes the display only.

Added `tests/progress.test.mjs` to `.github/workflows/ci-check.yml` for restarts, independent transfers, repeated results and closing the view. See the verification section below.

### Not fixed

The wider audit and review of existing reports are still pending.

### Remaining risks

Ignore rules do not remove tracked files or change commit history.

## Audit checkpoint on the maintenance branch

README.md now explains which device decrypts incoming files and how long the phone can retain a key. Earlier wording could make users treat a pairing link as harmless. The transfer timer tests, Git rules, npm audit and frontend build passed in run 50473652698.

Short scans of current files can miss older credentials. The full history scan in `.github/workflows/history.yml` passed on 5d32ddf. It checks the scanner checksum and suppresses matching values. Dependabot reported zero open alerts. GitHub code and secret alert lists were unavailable.

Floating action tags could change builds unexpectedly. Pinned actions by commit in `.github/workflows/build.yml`, `.github/workflows/ci-check.yml`, `.github/workflows/dependabot-auto-merge.yml`. The weekly workflow in `.github/workflows/tool-updates.yml` checks Gitleaks against official releases and proposes updates to `.github/tools/`. The comparison runs on this PR. Publishing an update PR requires repository support and is restricted to the default branch outside pull requests.

## Dependabot merge checks

An update could request merging before the builds finished. `.github/workflows/dependabot-auto-merge.yml` checks the PR author and update type, waits for the required workflows on the exact commit, and leaves larger updates open. It never runs code from the proposed change. A push test checks the decision with successful, missing, unfinished, skipped and failed results. The actual merge path needs a real eligible bot PR and remains unverified. No repository settings were changed.

## Verification for PR #4

Six runs passed, including Rust tests, Clippy, the frontend build and transfer timer tests. [GitHub checks on 563e68a](https://github.com/Vorpilo/glide/commit/563e68aa5a255ac3e92b1507e54325998929001f/checks) also covered Git history and the weekly version comparison. These results apply to the build before the final documentation update. No release was published. The temporary progress notes are now included here.

### Frontend update checks

The separate Vite and React plugin upgrades conflicted during installation. The TypeScript upgrade also rejected the stylesheet import in `src/main.tsx`. Grouped Vite and its React plugin in `.github/dependabot.yml` and included Vite's browser declarations in `tsconfig.json` so TypeScript recognizes CSS. No dependency versions changed here.

Verification pending on GitHub Actions. Install the paired upgrades and run `npm run build` with the new compiler. Confirm the existing stylesheet import compiles and Vite bundles the application.

## Dependency update checks

The merge check could wait for itself until it timed out. `.github/workflows/dependabot-auto-merge.yml` now excludes only its own run ID. It tests that a second unfinished run, a missing build or an unsuccessful check still blocks merging. Every triggered job now checks the decision, even when it has no permission to merge. Only verified Dependabot patch and minor updates with successful checks can request merging. A major upgrade stays open for review.

`.github/workflows/tool-updates.yml` now checks the result of the version comparison and explains whether an update proposal is needed. Only the default branch can publish one.

TypeScript 7 could not recognize CSS imports. Added Vite's browser declarations to `tsconfig.json`. The separate `.github/workflows/frontend-upgrade.yml` test resolves the proposed versions on a GitHub runner, installs from the generated lock, audits dependencies and builds. It only saves the candidate manifests if the test passes. The normal build still tests the committed lockfile.

Verification is pending on GitHub. This change cannot restart old runs or prove that a live automated merge will be allowed.

## Tested dependency upgrades

Glide needs Vite 8 and React plugin 6 together. Updating either on its own broke installation. The frontend now uses Vite 8.4.4, plugin 6.3.1 and TypeScript 7.0.2 in package.json and package-lock.json. GitHub run 50495163351 passed the combined install, audit and build. The lockfile came from that run.

## Rust compatibility updates

The separate rand and axum-server upgrades failed to compile because the APIs changed. Updated src-tauri/Cargo.toml and combined the Dependabot lockfile changes for rand 0.10.5, axum-server 0.9.2 and rcgen 0.14.12. The rcgen update passed in isolation. The combined build is pending.

In src-tauri/src/security.rs and e2e.rs, use the operating system random source through the updated API. Generation stops if the OS cannot supply randomness. In server.rs, check the listener result before serving and stop if the configured TLS setup fails. Added tests for pairing formats and a pre-bound HTTPS listener. The existing transfer tests still run. No optional package upgrades were included.

## HTTPS listener test

The new loopback test in src-tauri/src/server.rs selected a deprecated Rustls provider directly. That stopped both Windows builds at the zero-warning check in runs 50497432873 and 50497428770. The first correction also failed in run 50498006857 because Rustls 0.23.49 deprecated the implicit builder. The test now calls the same provider setup as the application and passes the registered provider to builder_with_provider. It still checks the HTTPS listener on a loopback socket. The existing ring backend and its scoped compatibility annotation remain in place. The build still treats warnings as errors. The revised test needs GitHub verification.

## Additional dependency updates

Added lucide-react 1.93.0 and walkdir 3.1.1 from Dependabot PRs #13 and #7 to the combined update. Both updates passed individually. GitHub Actions will verify the combined npm and Cargo lockfiles. The dirs upgrade remains deferred.

### Not fixed

Review outstanding language-specific checks, runtime coverage, branch rules for automatic updates, accessibility and release evidence before merging.

### Remaining risks

Verify Rust tests, real browser pairing, manual code comparison, rotation and release signing. The hosted web client and the bundled client need a joint device test. A clean scan cannot rule out past disclosure. The weekly proposal step and release-only steps have not been run.

## Stable dependency refresh

Updated lucide-react to 1.94.0, TypeScript to 7.1.2, and zip to 9.10.0. The candidate install, builds, and tests passed in Windows run 50502106183. The final branch keeps dirs 7.0.0 from main. GitHub will verify these lockfiles together again.

The first combined run failed before compiling because the imported Cargo changes referenced a dependency version removed on main. Rebuilt the lockfile change from main, retained its transitive dependencies, and checked every dependency reference. GitHub will verify the result with Cargo's locked build.

## Quick Text delivery

Direct P2P sends now use the approved phone connection. Incoming P2P text immediately updates the Windows view and shows the phone as the sender. The Wi-Fi phone view continues refreshing text during file transfers and avoids overlapping status requests. Failed sends keep the draft. Added a regression test for Wi-Fi refresh during uploads. Device verification is pending.

## Quick Text during file transfers

Incoming Direct P2P text bypasses the queue for file writes. Windows sends file downloads outside that queue and keeps the channel buffer smaller. The Wi-Fi phone receives encrypted text updates over its existing WebSocket, with the status refresh as a fallback. New messages show an unread count or notice. On Windows and the Wi-Fi phone, Clear Text clears the local view. Transfer notices no longer block the text input.

Removed the manual Room Locked switch. The auto-lock switch remains. Glide limits approved connections to one phone per connection mode. The published P2P phone page still needs its own changes for Clear Text and notifications. Windows and phone testing is pending.
