(() => {
  const peerVisible = typeof globalThis.cemOnlyA !== 'undefined';
  globalThis.cemOnlyB = true;
  document.addEventListener('cem:first-script', () => {
    document.documentElement.setAttribute('data-cem-b', peerVisible ? 'leaked' : 'ready');
  }, { once: true });
})();
