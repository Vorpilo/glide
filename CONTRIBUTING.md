# Contributing to Glide

Thank you for your interest in contributing to **Glide**!

## Prerequisites
- **Windows 10 / 11** (x64)
- **Node.js 22+** & `npm`
- **Rust (stable)** via [rustup](https://rustup.rs/)
- **Microsoft C++ Build Tools** (Desktop development with C++ workload)

## Local Development

```powershell
git clone https://github.com/Vorpilo/glide.git
cd glide
npm install
npm run tauri dev
```

## Running Tests

```powershell
# Run Rust cryptographic & E2E protocol tests
cd src-tauri
cargo test

# Verify frontend TypeScript & Vite build
cd ..
npm run build
```

## Submitting Pull Requests
1. Fork the repository and create a feature branch (`git checkout -b feat/your-feature`).
2. Keep changes focused, clean, and free of compiler warnings (`cargo check` & `npm run build`).
3. Ensure `cargo test` passes before opening a Pull Request.
4. Never commit private signing keys, `node_modules/`, or `src-tauri/target/`.
