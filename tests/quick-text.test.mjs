import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { runInNewContext } from 'node:vm';

const html = readFileSync(new URL('../src-tauri/src/mobile_ui.html', import.meta.url), 'utf8');
const refreshSource = html.slice(
  html.indexOf('  var statusRefreshRunning = false;'),
  html.indexOf('  async function fetchStatus() {'),
);

test('text refreshes during uploads and an overlapping update queues one refresh', { timeout: 2_000 }, async () => {
  const requests = [];
  let secondRequestStarted;
  const secondRequest = new Promise((resolve) => { secondRequestStarted = resolve; });
  const context = {
    KEY: true,
    closed: false,
    busy: true,
    fetchStatus() {
      return new Promise((resolve) => {
        requests.push(resolve);
        if (requests.length === 2) secondRequestStarted();
      });
    },
  };
  runInNewContext(refreshSource, context);
  const first = context.refreshStatus();
  assert.equal(requests.length, 1);
  await context.refreshStatus();
  await context.refreshStatus();
  assert.equal(requests.length, 1);
  requests[0]();
  await secondRequest;
  assert.equal(requests.length, 2);
  requests[1]();
  await first;
});

test('phone text alerts only once and clearing does not hide future messages', () => {
  const source = html.slice(
    html.indexOf('  var knownTextIds = new Set();'),
    html.indexOf('  function renderTexts(clips) {'),
  );
  let clear;
  let visible;
  const alerts = [];
  const context = {
    $: () => ({ addEventListener: (_, callback) => { clear = callback; } }),
    renderTexts: (clips) => { visible = Array.from(clips, (clip) => clip.id); },
    toast: (message) => alerts.push(message),
    playNotice: () => {},
  };
  runInNewContext(source, context);
  const old = { id: 'old', sender: 'PC' };
  const incoming = { id: 'new', sender: 'PC' };
  context.updateTexts([old], 'Phone');
  context.updateTexts([incoming, old], 'Phone');
  context.updateTexts([incoming, old], 'Phone');
  assert.equal(alerts.length, 1);
  clear();
  context.updateTexts([incoming, old], 'Phone');
  assert.deepEqual(visible, []);
  context.updateTexts([{ id: 'next', sender: 'PC' }, incoming, old], 'Phone');
  assert.deepEqual(visible, ['next']);
  assert.equal(alerts.length, 2);
});
