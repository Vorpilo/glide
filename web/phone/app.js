import { Feed, composer, fileSize, toast } from '/shared/feed.js';
import { drawIcons } from '/shared/icons.js';
import { Channel, concat } from './channel.js';
import { Downloads, Uploads, newID } from './transfers.js';

const $ = (id) => document.getElementById(id);

const frameJSON = 1;
const frameData = 2;
const pingEvery = 10_000;
const silenceLimit = 25_000;
const answerLimit = 5_000;
const maxTextBytes = 200_000;

const encoder = new TextEncoder();
const decoder = new TextDecoder();

// What to show when the PC does not let this page in.
const gates = {
  connecting: ['Connecting to your PC', 'This takes a moment.'],
  unreachable: [
    'Looking for your PC',
    'Check that Glide is open on the PC and that this phone uses the same Wi-Fi. It connects by itself.',
  ],
  pin: ['Type the PIN', 'Your PC shows six digits next to the QR code.'],
  wait: ['Now look at your PC', 'Choose Allow there to let this phone in.'],
  denied: ['Not allowed', 'The PC turned this phone away. To try again, make a new code on the PC and scan it.'],
  busy: ['Another phone is connected', 'Disconnect it on the PC first, then try again.', true],
  ended: ['Disconnected', 'Scan the code on the PC to connect again.'],
  moved: ['Glide is open somewhere else', 'It moved to another tab on this phone.', true],
  outdated: ['Reload needed', 'This page is older than Glide on the PC. Scan the code again.'],
  noCode: ['Scan the code', 'Open Glide on the PC and scan the QR code there with your camera.'],
};

// memory survives closing the tab. Nothing in it works after a new code.
const memory = {
  get: (name) => localStorage.getItem(`glide.${name}`) ?? '',
  set: (name, value) => localStorage.setItem(`glide.${name}`, value),
};

function readKey() {
  const fromCode = location.hash.slice(1);
  if (fromCode) {
    memory.set('key', fromCode);
    history.replaceState(null, '', location.pathname);
  }
  const words = memory.get('key').replaceAll('-', '+').replaceAll('_', '/');
  if (!/^[A-Za-z0-9+/]{43}$/.test(words)) return null;
  return Uint8Array.from(atob(words), (letter) => letter.charCodeAt(0));
}

function deviceName() {
  const model = /Android [\d.]+; ([^;)]+?)(?: Build|[;)])/.exec(navigator.userAgent)?.[1];
  if (model && model !== 'K') return model;
  return navigator.userAgent.includes('Mobile') ? 'Android phone' : 'Android tablet';
}

let channel;
let online = false;
let key = readKey();
let lastHeard = 0;
let retryTimer; // set while waiting to try again
let failures = 0;
let refusals = 0;

const known = new Map(); // items as the PC last described them
const unsent = new Map(); // texts the PC has not confirmed
const saved = new Map(); // finished downloads, to save once more
const lost = new Map(); // uploads that did not make it, to send once more
let synced = new Set();

const link = {
  say: (message) => online && send(message),
  send: (bytes) => channel.send(bytes),
};

function send(message) {
  channel.send(concat(Uint8Array.of(frameJSON), encoder.encode(JSON.stringify(message))));
}

const feed = new Feed($('feed'), {
  side: 'phone',
  note(item) {
    const size = fileSize(item.size);
    switch (item.status) {
      case 'queued':
        return `${size} · Waiting for its turn`;
      case 'ready':
        return size;
      case 'paused':
        return `${size} · Goes on when the PC is back`;
      case 'done':
        return `${size} · ${item.from === 'phone' ? 'On the PC' : 'Saved'}`;
      case 'stopped':
        return `${size} · Stopped`;
      default:
        return item.error;
    }
  },
  actions(item) {
    if (item.kind === 'text') return [];
    const stop = { label: 'Stop', icon: 'x', run: ({ id }) => stopFile(id) };
    if (['queued', 'moving', 'paused'].includes(item.status)) return [stop];
    if (item.from === 'phone') {
      const again = { label: 'Send again', icon: 'retry', main: true, run: ({ id }) => sendAgain(id) };
      return item.status !== 'done' && lost.has(item.id) ? [again] : [];
    }
    if (item.status === 'done') return [{ label: 'Save again', icon: 'download', run: ({ id }) => saveAgain(id) }];
    if (item.status === 'stopped') return [];
    return [{ label: 'Save', icon: 'download', main: true, run: ({ id }) => downloads.start(known.get(id)) }];
  },
});

const uploads = new Uploads(link, (upload) => {
  if (upload.status === 'failed') lost.set(upload.id, upload);
  draw(upload.id, {
    id: upload.id,
    kind: 'file',
    from: 'phone',
    status: upload.status,
    time: upload.time,
    name: upload.file.name,
    size: upload.file.size,
    done: upload.done,
    error: upload.error,
  });
});

const downloads = new Downloads(
  link,
  ({ id, status, done }) => draw(id, { ...known.get(id), status, done }),
  (file, blob) => {
    saved.set(file.id, { name: file.name, blob });
    save(file.id);
    draw(file.id, { ...known.get(file.id), status: 'done' });
  },
);

function draw(id, item) {
  feed.put(item);
  showRoom();
}

function showRoom() {
  $('empty').hidden = feed.size > 0;
  $('feed').hidden = feed.size === 0;
  $('keepOpen').hidden = !uploads.busy && !downloads.busy;
}

function drop(id) {
  known.delete(id);
  lost.delete(id);
  saved.delete(id);
  uploads.end(id);
  downloads.end(id);
  feed.remove(id);
  showRoom();
}

// A page that was reloaded no longer holds the file and asks the PC for it.
function saveAgain(id) {
  if (saved.has(id)) save(id);
  else downloads.start(known.get(id));
}

function save(id) {
  const { name, blob } = saved.get(id);
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = name;
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 60_000);
}

function sendAgain(id) {
  const { file } = lost.get(id);
  link.say({ type: 'remove', id });
  drop(id);
  uploads.add(file);
}

function stopFile(id) {
  if (known.has(id)) {
    link.say({ type: 'stop', id });
    if (known.get(id).from === 'pc') {
      downloads.end(id);
      draw(id, { ...known.get(id), status: 'ready' });
    }
    return;
  }
  drop(id);
}

function sendText(text) {
  if (encoder.encode(text).length > maxTextBytes) {
    toast('This text is too long. Send it as a file instead.');
    return false;
  }
  const item = { id: newID(), kind: 'text', from: 'phone', status: 'waiting', time: Date.now(), text };
  unsent.set(item.id, item);
  link.say({ type: 'text', id: item.id, text });
  draw(item.id, item);
  return true;
}

function sendFiles(input) {
  for (const file of input.files) uploads.add(file);
  input.value = '';
}

function hear(message) {
  switch (message.type) {
    case 'state':
      showState(message);
      break;
    case 'item':
      hearItem(message.item);
      break;
    case 'synced':
      for (const { id } of feed.items) {
        if (!synced.has(id) && !unsent.has(id) && !uploads.get(id)) drop(id);
      }
      break;
    case 'next':
      uploads.start(message.id, message.offset);
      break;
    case 'ack':
      uploads.acknowledge(message.id, message.offset);
      break;
    case 'remove':
      drop(message.id);
      break;
    default:
  }
}

function hearItem(item) {
  known.set(item.id, item);
  synced.add(item.id);
  unsent.delete(item.id);
  const moving = item.status === 'moving' || item.status === 'paused';
  const upload = uploads.get(item.id);
  if (moving && upload) return; // this page knows its own progress best
  if (moving && item.from === 'phone') {
    link.say({ type: 'stop', id: item.id }); // its file went away with an old page
  }
  if (moving && item.from === 'pc') {
    if (!downloads.get(item.id)) draw(item.id, { ...item, status: 'ready' });
    return;
  }
  if (upload) {
    if (item.status !== 'done') lost.set(item.id, upload);
    uploads.end(item.id);
  }
  if (item.from === 'pc') downloads.end(item.id);
  const reason = lost.get(item.id)?.error;
  draw(item.id, reason ? { ...item, status: 'failed', error: reason } : item);
}

function showState({ state, pc, token, left }) {
  if (pc) $('pc').textContent = pc;
  if (state === 'ready') {
    enter(token);
    return;
  }
  showGate(state);
  $('pinForm').hidden = state !== 'pin';
  if (state === 'pin') {
    $('pinForm').classList.toggle('wrong', Boolean(left));
    if (left) $('gateText').textContent = `That was not the PIN. You can try ${left} more ${left === 1 ? 'time' : 'times'}.`;
    $('pin').value = '';
    $('pin').disabled = false;
    $('pin').focus();
    return;
  }
  if (state !== 'wait') leave();
}

function enter(token) {
  memory.set('token', token);
  online = true;
  failures = 0;
  synced = new Set();
  $('gate').hidden = true;
  $('room').hidden = false;
  showStatus('Connected');
  for (const { id, text } of unsent.values()) link.say({ type: 'text', id, text });
  uploads.resume();
  downloads.resume();
  showRoom();
}

function showStatus(words) {
  $('status').textContent = words;
  $('status').classList.toggle('online', online);
}

function showGate(name) {
  const [title, words, again = false] = gates[name];
  $('gateTitle').textContent = title;
  $('gateText').textContent = words;
  $('again').hidden = !again;
  $('pinForm').hidden = true;
  $('gate').hidden = false;
  $('room').hidden = true;
  showStatus(name === 'connecting' || name === 'unreachable' ? 'Connecting' : 'Not connected');
}

// Ends the connection for good, until the user does something.
function leave() {
  clearTimeout(retryTimer);
  retryTimer = undefined;
  const old = channel;
  channel = undefined;
  online = false;
  uploads.pause();
  downloads.pause();
  showStatus('Not connected');
  old?.close();
}

function connect() {
  clearTimeout(retryTimer);
  retryTimer = undefined;
  if (!key) {
    showGate('noCode');
    return;
  }
  const mine = new Channel(`ws://${location.host}/connect`, key, {
    opened() {
      lastHeard = Date.now();
      send({ type: 'hello', version: 1, device: memory.get('device'), name: deviceName(), token: memory.get('token') });
    },
    received(message) {
      if (mine !== channel) return;
      lastHeard = Date.now();
      refusals = 0;
      if (message[0] === frameData) downloads.receive(message);
      else hear(JSON.parse(decoder.decode(message.subarray(1))));
    },
    closed(heard) {
      if (mine === channel) lostConnection(heard);
    },
  });
  channel = mine;
}

function lostConnection(heard) {
  const wasOnline = online;
  // Greeted but never answered: the PC does not know this key any more.
  refusals = !heard && lastHeard > 0 ? refusals + 1 : 0;
  lastHeard = 0;
  channel = undefined;
  online = false;
  uploads.pause();
  downloads.pause();
  if (refusals >= 2) {
    showGate('ended');
    return;
  }
  failures++;
  if (wasOnline || !$('room').hidden) showStatus('Looking for the PC');
  else if (failures > 1) showGate('unreachable');
  retryTimer = setTimeout(connect, Math.min(failures, 4) * 1000);
}

function checkConnection() {
  if (!channel?.isOpen) return;
  const asked = Date.now();
  const asking = channel;
  send({ type: 'ping' });
  setTimeout(() => {
    if (asking === channel && lastHeard < asked) asking.close();
  }, answerLimit);
}

setInterval(() => {
  if (!channel?.isOpen) return;
  if (Date.now() - lastHeard > silenceLimit) channel.close();
  else send({ type: 'ping' });
}, pingEvery);

document.addEventListener('visibilitychange', () => {
  if (document.hidden) return;
  if (retryTimer) connect();
  else checkConnection();
});

window.addEventListener('hashchange', () => {
  key = readKey();
  leave();
  showGate('connecting');
  connect();
});

window.addEventListener('beforeunload', (event) => {
  if (uploads.busy || downloads.busy) event.preventDefault();
});

if (!memory.get('device')) memory.set('device', newID());
drawIcons();
composer($('composer'), { enterSends: false, send: sendText });

for (const choice of document.querySelectorAll('[data-accept]')) {
  choice.addEventListener('click', () => {
    $('choose').hidePopover();
    $('pick').accept = choice.dataset.accept;
    $('pick').click();
  });
}
$('pick').addEventListener('change', ({ target }) => sendFiles(target));
$('openAbout').addEventListener('click', () => $('about').showModal());
$('again').addEventListener('click', () => {
  showGate('connecting');
  connect();
});
$('pin').addEventListener('input', () => {
  $('pin').value = $('pin').value.replaceAll(/\D/g, '');
  if ($('pin').value.length === 6) $('pinForm').requestSubmit();
});
$('pinForm').addEventListener('submit', (event) => {
  event.preventDefault();
  if ($('pin').disabled) return;
  $('pin').disabled = true;
  send({ type: 'pin', pin: $('pin').value });
});

connect();
