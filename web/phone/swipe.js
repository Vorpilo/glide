import { icon } from '/shared/icons.js';

const slack = 12; // how far a finger may wander before the card follows it
const enough = 96; // how far a card has to go to be taken off

// swipe lets a finger slide cards of a list sideways. allowed(id) says which
// ones may go, and gone(id) is called once a card has left.
export function swipe(list, { allowed, gone }) {
  let drag;

  list.addEventListener('pointerdown', (event) => {
    const card = event.target.closest('.item');
    if (drag || event.pointerType === 'mouse' || !card || !allowed(card.dataset.id)) return;
    drag = { card, pointer: event.pointerId, x: event.clientX, y: event.clientY, way: 0 };
  });

  list.addEventListener('pointermove', (event) => {
    if (event.pointerId !== drag?.pointer) return;
    const { card } = drag;
    const across = event.clientX - drag.x;
    if (!drag.way) {
      if (Math.abs(across) < slack) return;
      if (Math.abs(across) < Math.abs(event.clientY - drag.y)) {
        drag = undefined;
        return;
      }
      drag.x += Math.sign(across) * slack;
      drag.bin = document.createElement('span');
      drag.bin.className = 'bin';
      drag.bin.append(icon('sweep'));
      card.append(drag.bin);
      card.classList.add('sliding');
      card.setPointerCapture(event.pointerId);
    }
    drag.moved = event.clientX - drag.x;
    drag.way = Math.sign(drag.moved) || drag.way || 1;
    drag.bin.classList.toggle('left', drag.way > 0);
    drag.bin.classList.toggle('ready', Math.abs(drag.moved) >= enough);
    card.style.translate = `${drag.moved}px`;
  });

  const release = async (event) => {
    if (event.pointerId !== drag?.pointer) return;
    const { card, bin, way, moved } = drag;
    drag = undefined;
    if (!way) return;
    const { id } = card.dataset;
    const leaves = event.type === 'pointerup' && Math.abs(moved) >= enough && allowed(id);
    card.classList.remove('sliding');
    card.style.translate = leaves ? `${way * 110}vw` : '0px';
    await Promise.allSettled(card.getAnimations().map((animation) => animation.finished));
    bin.remove();
    if (leaves) gone(id);
    card.style.translate = '';
  };
  list.addEventListener('pointerup', release);
  list.addEventListener('pointercancel', release);
}
