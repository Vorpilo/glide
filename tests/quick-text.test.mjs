import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { runInNewContext } from 'node:vm';

const html = readFileSync(new URL('../src-tauri/src/mobile_ui.html', import.meta.url), 'utf8');
const refreshSource = html.slice(
  html.indexOf('  var statusRefreshRunning = false;'),
  html.indexOf('  async function fetchStatus() {'),
);

test('text refreshes during uploads and an overlapping update queues one refresh', async () => {
  const requests = [];
  const context = {
    KEY: true,
    closed: false,
    busy: true,
    fetchStatus() {
      return new Promise((resolve) => requests.push(resolve));
    },
  };
  runInNewContext(refreshSource, context);
  const first = context.refreshStatus();
  assert.equal(requests.length, 1);
  await context.refreshStatus();
  await context.refreshStatus();
  assert.equal(requests.length, 1);
  requests[0]();
  await Promise.resolve();
  assert.equal(requests.length, 2);
  requests[1]();
  await first;
});
