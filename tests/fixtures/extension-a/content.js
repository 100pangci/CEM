(() => {
  const peerVisible = typeof globalThis.cemOnlyB !== 'undefined';
  globalThis.cemOnlyA = true;
  document.addEventListener('cem:first-script', () => {
    document.documentElement.setAttribute('data-cem-a', peerVisible ? 'leaked' : 'ready');
  }, { once: true });
})();
