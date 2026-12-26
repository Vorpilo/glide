import { Call, Events } from '/wails/runtime.js';
import { Feed, composer, fileSize, flash, isActive, isFinished, toast } from '/shared/feed.js';
import { drawIcons } from '/shared/icons.js';

const $ = (id) => document.getElementById(id);

// Runs a method of the Go program and tells the user when it fails.
async function glide(method, ...args) {
  try {
    await Call.ByName(`main.Glide.${method}`, ...args);
    return true;
  } catch (error) {
    toast(error.message);
    return false;
  }
}

let state;

const feed = new Feed($('feed'), {
  side: 'pc',
  note(item) {
    const size = fileSize(item.size);
    switch (item.status) {
      case 'ready':
        if (!state.phone?.online) return `${size} · Waiting for a phone`;
        return `${size} · ${item.ask ? 'Tap Save on the phone' : 'Waiting for its turn'}`;
      case 'paused':
        return `${size} · Paused until the phone is back`;
      case 'held':
        return `${fileSize(item.done)} of ${size} · Paused`;
      case 'done':
        return `${size} · ${item.from === 'pc' ? 'On the phone' : 'Received'}`;
      case 'stopped':
        return `${size} · Cancelled`;
      default:
        return item.error;
    }
  },
  actions(item) {
    const remove = { label: 'Remove', icon: 'x', run: ({ id }) => glide('Remove', id) };
    if (item.kind === 'text') {
      const copy = async ({ text }, button) => (await glide('Copy', text)) && flash(button, 'Copied');
      return [{ label: 'Copy', icon: 'copy', run: copy }, remove];
    }
    if (isActive(item)) {
      const pause = { label: 'Pause', icon: 'pause', run: ({ id }) => glide('Hold', id) };
      const resume = { label: 'Resume', icon: 'play', main: true, run: ({ id }) => glide('Resume', id) };
      const cancel = { label: 'Cancel', icon: 'x', run: ({ id }) => glide('Stop', id) };
      return item.status === 'held' ? [resume, cancel] : [pause, cancel];
    }
    if (item.from === 'phone' && item.status === 'done') {
      return [
        { label: 'Open', icon: 'open', main: true, run: ({ id }) => glide('OpenFile', id) },
        { label: 'Show in folder', icon: 'folder', run: ({ id }) => glide('ShowFile', id) },
        remove,
      ];
    }
    return [remove];
  },
});

function showState(next) {
  state = next;
  const { phone, asking, settings, pin } = state;
  const connected = !asking && Boolean(phone?.online);
  $('ask').hidden = !asking;
  $('pair').hidden = Boolean(asking) || connected;
  $('phone').hidden = $('disconnect').hidden = !connected;
  $('nobody').hidden = connected;
  if (asking || connected) $('helpBox').close();
  if (asking) for (const id of ['settings', 'about']) $(id).close(); // the question would be stuck behind them
  $('guest').textContent = asking;
  $('phoneName').textContent = phone?.name ?? '';
  $('away').hidden = !phone;
  $('away').textContent = phone
    ? `${phone.name} left. Here is a new code for the next phone.`
    : '';

  $('pin').hidden = $('pinStep').hidden = !settings.askPin;
  $('pin').setAttribute('aria-label', `PIN ${[...pin].join(' ')}`);
  $('pin').replaceChildren(
    ...[...pin].map((digit) => {
      const tile = document.createElement('b');
      tile.textContent = digit;
      return tile;
    }),
  );
  $('askPin').checked = settings.askPin;
  $('askApproval').checked = settings.askApproval;
  $('saveFolder').textContent = settings.saveFolder;
  for (const item of feed.items) feed.put(item);
}

function showLink({ address, code, chosen, options }) {
  const online = code.size > 0;
  $('code').hidden = !online;
  $('offline').hidden = online;
  if (online) {
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
    path.setAttribute('d', code.path);
    $('code').setAttribute('viewBox', `0 0 ${code.size} ${code.size}`);
    $('code').replaceChildren(path);
  }
  $('test').hidden = !address;
  $('address').textContent = address;
  const networks = $('networks').querySelector('select');
  networks.replaceChildren(
    ...(options ?? []).map(({ ip, network }) => new Option(`${network} (${ip})`, ip, false, ip === chosen)),
  );
  $('networks').hidden = networks.length < 2;
}

function showChanges({ state: next, items, removed }) {
  if (next) showState(next);
  for (const id of removed ?? []) feed.remove(id);
  for (const item of items ?? []) feed.put(item);
  showFeed();
}

function showFeed() {
  if (!feed.items.some(isActive)) $('leaving').close(); // nothing left to wait for
  $('empty').hidden = feed.size > 0;
  $('feed').hidden = feed.size === 0;
  $('bar').hidden = feed.size === 0 && $('phone').hidden;
  $('clear').hidden = !feed.items.some(isFinished);
}

// Asks first while a file is on its way, because it does not go on after this.
function disconnect() {
  if (feed.items.some(isActive)) $('leaving').showModal();
  else glide('NewCode');
}

function onClick(id, run) {
  $(id).addEventListener('click', run);
}

drawIcons();
composer($('composer'), { enterSends: true, send: (text) => glide('SendText', text) });

onClick('attach', () => glide('PickFiles'));
onClick('clear', () => glide('Clear'));
onClick('allow', () => glide('Allow'));
onClick('deny', () => glide('Deny'));
onClick('disconnect', disconnect);
onClick('newCode', disconnect);
onClick('openFolder', () => glide('OpenSaveFolder'));
onClick('pickFolder', () => glide('PickSaveFolder'));
onClick('openSettings', () => $('settings').showModal());
onClick('openAbout', () => $('about').showModal());
onClick('help', () => $('helpBox').showModal());
onClick('source', () => glide('OpenSourceCode'));

$('networks').addEventListener('change', (event) => glide('ChooseAddress', event.target.value));
for (const id of ['askPin', 'askApproval']) {
  $(id).addEventListener('change', async () => {
    if (!(await glide('SetChecks', $('askPin').checked, $('askApproval').checked))) showState(state);
  });
}
$('leaving').addEventListener('close', () => {
  if ($('leaving').returnValue === 'disconnect') glide('NewCode');
  $('leaving').returnValue = '';
});
$('closing').addEventListener('close', () => {
  if ($('closing').returnValue === 'quit') glide('Quit');
  $('closing').returnValue = '';
});
$('feed').addEventListener('click', (event) => {
  const link = event.target.closest('a');
  if (!link) return;
  event.preventDefault();
  glide('OpenLink', link.href);
});
for (const button of document.querySelectorAll('[data-text]')) {
  button.addEventListener('click', async () => {
    const response = await fetch(button.dataset.text);
    $('legal').textContent = await response.text();
    $('legal').hidden = false;
    $('legal').scrollTop = 0;
  });
}

Events.On('problem', ({ data }) => toast(data));
Events.On('closing', () => $('closing').open || $('closing').showModal());

// Changes that arrive before the first full picture are part of it already.
let ready = false;
Events.On('changes', ({ data }) => ready && showChanges(data));
Events.On('link', ({ data }) => ready && showLink(data));
const start = await Call.ByName('main.Glide.Open');
ready = true;
showLink(start.link);
showChanges({ state: start.state, items: start.items });
