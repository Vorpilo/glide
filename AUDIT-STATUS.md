# Dependency checks in progress

## Dependency update checks

The merge check could wait for itself until it timed out. `.github/workflows/dependabot-auto-merge.yml` now excludes only its own run ID. It tests that a second unfinished run, a missing build or an unsuccessful check still blocks merging. Every triggered job now checks the decision, even when it has no permission to merge. Only verified Dependabot patch and minor updates with successful checks can request merging. A major upgrade stays open for review.

`.github/workflows/tool-updates.yml` now checks the result of the version comparison and explains whether an update proposal is needed. Only the default branch can publish one.

TypeScript 7 could not recognize CSS imports. Added Vite's browser declarations to `tsconfig.json`. The separate `.github/workflows/frontend-upgrade.yml` test resolves the proposed versions on a GitHub runner, installs from the generated lock, audits dependencies and builds. It only saves the candidate manifests if the test passes. The normal build still tests the committed lockfile.

Verification is pending on GitHub. This change cannot restart old runs or prove that a live automated merge will be allowed.

Next, verify the new checks before merging. Review major changes separately.