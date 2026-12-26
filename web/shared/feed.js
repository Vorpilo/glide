import { icon } from './icons.js';

const clock = new Intl.DateTimeFormat(undefined, { hour: 'numeric', minute: '2-digit' });
const webLink = /https?:\/\/[^\s<>"']+[^\s<>"'.,;:!?)\]}]/g;

const fileTypes = {
  photo: ['jpg', 'jpeg', 'png', 'gif', 'webp', 'heic', 'heif', 'avif', 'bmp', 'svg', 'dng'],
  video: ['mp4', 'mkv', 'mov', 'webm', '3gp', 'avi', 'm4v'],
  music: ['mp3', 'm4a', 'wav', 'flac', 'ogg', 'opus', 'aac', 'amr'],
  paper: ['pdf', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'txt', 'md', 'csv', 'odt', 'ods', 'epub'],
};

// Says whether a file is still unfinished and can go on or be cancelled.
export function isActive({ status }) {
  return status === 'moving' || status === 'paused' || status === 'held';
}

// Says whether an item can be cleared off the list.
export function isFinished({ status }) {
  return status === 'done' || status === 'failed' || status === 'stopped';
}

export function fileSize(bytes) {
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let unit = 0;
  while (bytes >= 1000 && unit < units.length - 1) {
    bytes /= 1024;
    unit++;
  }
  return `${unit && bytes < 10 ? bytes.toFixed(1) : Math.round(bytes)} ${units[unit]}`;
}

function timeLeft(seconds) {
  if (seconds < 60) return `${Math.max(1, Math.round(seconds))} s left`;
  if (seconds < 3600) return `${Math.round(seconds / 60)} min left`;
  return `${Math.floor(seconds / 3600)} h ${Math.floor((seconds % 3600) / 60)} min left`;
}

// Speed looks at the last few seconds, so the number stays calm.
class Speed {
  #samples = [];

  note(done) {
    const now = performance.now();
    const last = this.#samples.at(-1);
    if (last && done < last.done) this.#samples = [];
    this.#samples.push({ now, done });
    while (this.#samples.length > 2 && now - this.#samples[0].now > 4000) this.#samples.shift();
  }

  perSecond() {
    const [first, last] = [this.#samples.at(0), this.#samples.at(-1)];
    const seconds = (last.now - first.now) / 1000;
    return seconds < 0.5 ? 0 : (last.done - first.done) / seconds;
  }
}

function make(tag, className, text) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}

function linked(text) {
  const parts = [];
  let end = 0;
  for (const match of text.matchAll(webLink)) {
    const link = make('a', '', match[0]);
    link.href = match[0];
    link.target = '_blank';
    link.rel = 'noreferrer';
    parts.push(text.slice(end, match.index), link);
    end = match.index + match[0].length;
  }
  return [...parts, text.slice(end)];
}

function typeOf(name) {
  const dot = name.lastIndexOf('.');
  const ending = dot > 0 ? name.slice(dot + 1).toLowerCase() : '';
  const type = Object.keys(fileTypes).find((key) => fileTypes[key].includes(ending)) ?? 'other';
  return { type, label: ending && ending.length <= 4 ? ending.toUpperCase() : 'FILE' };
}

// Feed draws the shared list of texts and files. It keeps one element per
// item and only changes what is new, so long lists stay smooth.
//
// side is 'pc' or 'phone'. note(item) returns the words under a file name and
// actions(item) its buttons as { label, icon, run, main }.
export class Feed {
  #list;
  #side;
  #note;
  #actions;
  #rows = new Map();

  constructor(list, { side, note, actions }) {
    this.#list = list;
    this.#side = side;
    this.#note = note;
    this.#actions = actions;
  }

  get size() {
    return this.#rows.size;
  }

  get items() {
    return [...this.#rows.values()].map((row) => row.item);
  }

  item(id) {
    return this.#rows.get(id)?.item;
  }

  put(item) {
    const known = this.#rows.get(item.id);
    if (known) {
      this.#refresh(known, item);
      return;
    }
    const atEnd = this.#list.scrollHeight - this.#list.scrollTop - this.#list.clientHeight < 120;
    const row = item.kind === 'text' ? this.#textRow(item) : this.#fileRow(item);
    this.#rows.set(item.id, row);
    this.#refresh(row, item);
    this.#list.append(row.element);
    if (atEnd || item.from === this.#side) this.#list.scrollTop = this.#list.scrollHeight;
  }

  show(id, visible) {
    this.#rows.get(id).element.hidden = !visible;
  }

  remove(id) {
    this.#rows.get(id)?.element.remove();
    this.#rows.delete(id);
  }

  #row(item) {
    const element = make('li', `item ${item.kind} ${item.from === this.#side ? 'mine' : 'theirs'}`);
    element.dataset.id = item.id;
    const time = make('time', '', clock.format(new Date(item.time)));
    return { element, time, buttons: make('div', 'buttons'), speed: new Speed(), look: '' };
  }

  #textRow(item) {
    const row = this.#row(item);
    const words = make('p');
    words.dir = 'auto';
    words.append(...linked(item.text));
    row.element.append(words, row.buttons, row.time);
    return row;
  }

  #fileRow(item) {
    const row = this.#row(item);
    const { type, label } = typeOf(item.name);
    const tile = make('div', 'tile', label);
    tile.dataset.type = type;
    tile.setAttribute('aria-hidden', 'true');
    const name = make('b', 'name', item.name);
    name.dir = 'auto';
    row.note = make('span', 'note');
    row.bar = make('progress');
    row.bar.setAttribute('aria-label', `Progress of ${item.name}`);
    const about = make('div', 'about');
    about.append(name, row.note, row.bar);
    row.element.append(tile, about, row.buttons, row.time);
    return row;
  }

  #refresh(row, item) {
    row.item = item;
    row.element.dataset.status = item.status;
    if (item.kind === 'file') {
      if (item.status !== 'moving') row.speed = new Speed();
      row.speed.note(item.done);
      row.bar.max = item.size || 1;
      row.bar.value = item.done;
      row.bar.hidden = !isActive(item);
      row.note.textContent = item.status === 'moving' ? this.#progress(row, item) : this.#note(item);
    }
    const actions = this.#actions(item);
    const look = actions.map((action) => action.label).join('|');
    if (look !== row.look) {
      row.look = look;
      row.buttons.replaceChildren(...actions.map((action) => this.#button(row, action)));
    }
  }

  #button(row, action) {
    const button = make('button', action.main ? 'small main' : 'small');
    button.type = 'button';
    button.append(icon(action.icon), make('span', '', action.label));
    button.addEventListener('click', () => action.run(row.item, button));
    return button;
  }

  #progress(row, item) {
    const parts = [`${fileSize(item.done)} of ${fileSize(item.size)}`];
    const speed = row.speed.perSecond();
    if (speed > 0) parts.push(`${fileSize(speed)}/s`, timeLeft((item.size - item.done) / speed));
    return parts.join(' · ');
  }
}

// Message box: Enter sends on a keyboard, and starts a new line on a phone.
export function composer(form, { enterSends, send }) {
  const box = form.querySelector('textarea');
  const button = form.querySelector('[type=submit]');
  const refresh = () => {
    button.disabled = box.value.trim() === '';
  };
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    const text = box.value;
    if (text.trim() === '') return;
    if (await send(text)) {
      box.value = '';
      refresh();
    }
    box.focus();
  });
  // Keeps the keyboard up when Send is tapped.
  button.addEventListener('mousedown', (event) => event.preventDefault());
  box.addEventListener('input', refresh);
  box.addEventListener('keydown', (event) => {
    if (enterSends && event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      form.requestSubmit();
    }
  });
  refresh();
}

let toastTimer;

export function toast(message) {
  const element = document.querySelector('#toast');
  element.textContent = message;
  element.classList.add('shown');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => element.classList.remove('shown'), 3000 + message.length * 40);
}

// Shows "Copied" on the button for a moment.
export function flash(button, words) {
  const label = button.querySelector('span');
  label.dataset.words ??= label.textContent;
  label.textContent = words;
  setTimeout(() => {
    label.textContent = label.dataset.words;
  }, 1500);
}
