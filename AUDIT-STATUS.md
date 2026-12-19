# glide audit in progress

README.md now explains which device decrypts incoming files and how long the phone can retain a key. Earlier wording could make users treat a pairing link as harmless. The transfer timer tests, Git rules, npm audit and frontend build passed in run 50473652698.

Short scans of current files can miss older credentials. The full history scan in `.github/workflows/history.yml` passed on 5d32ddf. It checks the scanner checksum and suppresses matching values. Dependabot reported zero open alerts. GitHub code and secret alert lists were unavailable.

Floating action tags could change builds unexpectedly. Pinned actions by commit in `.github/workflows/build.yml`, `.github/workflows/ci-check.yml`, `.github/workflows/dependabot-auto-merge.yml`. The weekly workflow in `.github/workflows/tool-updates.yml` checks Gitleaks against official releases and proposes updates to `.github/tools/`. The comparison runs on this PR. Publishing an update PR requires repository support and is restricted to the default branch outside pull requests.

## Dependabot merge checks

An update could request merging before the builds finished. `.github/workflows/dependabot-auto-merge.yml` checks the PR author and update type, waits for the required workflows on the exact commit, and leaves larger updates open. It never runs code from the proposed change. A push test checks the decision with successful, missing, unfinished, skipped and failed results. The actual merge path needs a real eligible bot PR and remains unverified. No repository settings were changed.

## Next

Verify all checks on the current PR commit. Review outstanding language-specific checks, runtime coverage, branch rules for automatic updates, accessibility and release evidence before merging.

Verify Rust tests, real browser pairing, manual code comparison, rotation and release signing. The hosted web client and the bundled client need a joint device test. A clean scan cannot rule out past disclosure. The weekly proposal step and release-only steps have not been run.
