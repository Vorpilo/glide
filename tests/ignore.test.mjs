import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import test from 'node:test';

for (const [path, ignored] of [
  ['.env', true],
  ['src-tauri/.env.local', true],
  ['node_modules/demo/index.js', true],
  ['dist/index.html', true],
  ['tsconfig.tsbuildinfo', true],
  ['src-tauri/target/debug/glide.exe', true],
  ['.env.example', false],
  ['package-lock.json', false],
  ['src-tauri/Cargo.lock', false],
  ['src-tauri/src/main.rs', false],
]) {
  test(path, () => {
    const result = spawnSync('git', ['check-ignore', '--no-index', '-q', '--', path]);
    assert.equal(result.status, ignored ? 0 : 1, result.stderr?.toString());
  });
}
