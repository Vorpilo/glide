// Line icons on a 24 by 24 grid.
const shapes = {
  attach: 'M12 5v14M5 12h14',
  check: 'm5 12.5 4.5 4.5L19 7.5',
  copy: 'M9 9h10v11H9zM5 15V4h10',
  download: 'M12 4v11m-5-4.5 5 5 5-5M5 20h14',
  folder: 'M3.5 18.5v-13h6l2 2.5h9v10.5z',
  gear: 'M4 7h9m5 0h2M4 17h2m5 0h9M15.5 4.5v5M8.5 14.5v5',
  info: 'M12 11v6m0-9.5v.01M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z',
  music: 'M9.5 18V5l11-2v13M9.5 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0zM20.5 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0z',
  open: 'M14 4h6v6m0-6-9 9M10 5H4v15h15v-6',
  photo: 'M4 5h16v14H4zM4 16l5-5 4 4 2-2 5 5M15.5 9v.01',
  paper: 'M5.5 3h8l5 5v13h-13zM13.5 3v5h5M8.5 13h7M8.5 17h5',
  pause: 'M9 5v14M15 5v14',
  play: 'M8 5v14l10-7z',
  phone: 'M7 3h10v18H7zM11 18h2',
  power: 'M12 3v9M7 6.5a8 8 0 1 0 10 0',
  pin: 'm20 11.5-8.2 8.2a5 5 0 0 1-7.1-7.1l8.5-8.5a3.3 3.3 0 0 1 4.7 4.7l-8.5 8.5a1.7 1.7 0 0 1-2.4-2.4l7.8-7.8',
  retry: 'M20 4v5h-5M19.5 9A8 8 0 1 0 20 13',
  send: 'M4 11.5 20 4l-6 16-3-6.5zm7 2L20 4',
  undo: 'M9 5 4 10l5 5M4 10h10a5 5 0 0 1 0 10h-3',
  sweep: 'M5 7h14M10 4h4M7 7l1 13h8l1-13',
  video: 'M3 6h12v12H3zM15 10.5l6-3.5v10l-6-3.5',
  x: 'm6 6 12 12M18 6 6 18',
};

const svg = 'http://www.w3.org/2000/svg';

export function icon(name) {
  const root = document.createElementNS(svg, 'svg');
  root.setAttribute('viewBox', '0 0 24 24');
  root.setAttribute('aria-hidden', 'true');
  root.classList.add('icon');
  const path = document.createElementNS(svg, 'path');
  path.setAttribute('d', shapes[name]);
  root.append(path);
  return root;
}

// Puts the icon named by data-icon in front of the element's text.
export function drawIcons(root = document) {
  for (const element of root.querySelectorAll('[data-icon]')) {
    element.prepend(icon(element.dataset.icon));
  }
}
