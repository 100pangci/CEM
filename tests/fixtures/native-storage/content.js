(() => {
  if (location.pathname !== '/fixture' || !/^\?round=[123]$/.test(location.search)) return;
  const root = document.documentElement;
  const status = document.getElementById('native-storage-status');
  if (!status) return;

  function mark(phase) {
    root.setAttribute('data-cem-storage-phase', phase);
    status.textContent = phase;
  }

  void (async () => {
    let phase = 'opening-storage';
    mark(phase);
    try {
      const { runtime, storage } = chrome;
      const { visits } = await storage.local.get({ visits: 0 });
      phase = 'writing-storage';
      mark(phase);
      await storage.local.set({ visits: visits + 1 });
      phase = 'reading-storage-callback';
      mark(phase);
      const persisted = await new Promise((resolve, reject) => {
        storage.local.get('visits', value => {
          const error = runtime.lastError;
          if (error) reject(new Error(error.message));
          else resolve(value.visits);
        });
      });
      if (persisted !== visits + 1 || !/^[a-p]{32}$/.test(runtime.id)) {
        throw new Error('Unexpected storage value or missing extension identity');
      }
      root.setAttribute('data-cem-visits', String(persisted));
      root.setAttribute('data-cem-storage-id', runtime.id);
      mark('done');
      status.textContent = `Native chrome.storage visits: ${persisted}`;
    } catch (_error) {
      mark(`failed:${phase}`);
    }
  })();
})();
