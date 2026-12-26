// Seals and opens messages away from the page, so several can be done at once.
importScripts('nacl-fast.js');

addEventListener('message', ({ data: { open, bytes, nonce, key } }) => {
  const result = open ? nacl.secretbox.open(bytes, nonce, key) : nacl.secretbox(bytes, nonce, key);
  postMessage(result, result ? [result.buffer] : []);
});
