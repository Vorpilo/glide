# Dependency upgrades

Glide needs Vite 8 and React plugin 6 together. Updating either on its own broke installation. The frontend now uses Vite 8.4.4, plugin 6.3.1 and TypeScript 7.0.2 in package.json and package-lock.json. GitHub run 50495163351 passed the combined install, audit and build. The lockfile came from that run.

Check the final revision before merging. Keep optional changes separate.

## Rust compatibility updates

The separate rand and axum-server upgrades failed to compile because the APIs changed. Updated src-tauri/Cargo.toml and combined the Dependabot lockfile changes for rand 0.10.5, axum-server 0.9.2 and rcgen 0.14.12. The rcgen update passed in isolation. The combined build is pending.

In src-tauri/src/security.rs and e2e.rs, use the operating system random source through the updated API. Generation stops if the OS cannot supply randomness. In server.rs, check the listener result before serving and stop if the configured TLS setup fails. Added tests for pairing formats and a pre-bound HTTPS listener. The existing transfer tests still run. No optional package upgrades were included.


## HTTPS listener test

The new loopback test in src-tauri/src/server.rs selected a deprecated Rustls provider directly. That stopped both Windows builds at the zero-warning check in runs 50497432873 and 50497428770. The first correction also failed in run 50498006857 because Rustls 0.23.49 deprecated the implicit builder. The test now calls the same provider setup as the application and passes the registered provider to builder_with_provider. It still checks the HTTPS listener on a loopback socket. The existing ring backend and its scoped compatibility annotation remain in place. The build still treats warnings as errors. The revised test needs GitHub verification.


## Additional dependency updates

Added lucide-react 1.93.0 and walkdir 3.1.1 from Dependabot PRs #13 and #7 to the combined update. Both updates passed individually. GitHub Actions will verify the combined npm and Cargo lockfiles. The dirs upgrade remains deferred.

