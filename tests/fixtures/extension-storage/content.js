globalThis.cemReady = (async () => {
  const { runtime, storage } = chrome;
  const manifest = runtime.getManifest();
  manifest.name = 'changed only in this result';
  if (runtime.getManifest().name !== 'CEM Storage Fixture') throw new Error('getManifest not copied');

  const { visits } = await storage.local.get({ visits: 0 });
  const changed = new Promise(resolve => storage.onChanged.addListener((changes, area) => {
    if (area === 'local' && changes.visits?.newValue === visits + 1) resolve(changes.visits);
  }));
  await storage.local.set({ visits: visits + 1 });
  await changed;
  const { visits: persisted } = await new Promise(resolve => storage.local.get('visits', resolve));
  const noReceiver = await new Promise(resolve => runtime.sendMessage({ kind: 'ping' }, () => {
    resolve(runtime.lastError?.message);
  }));
  if (!noReceiver?.includes('Receiving end does not exist') || runtime.lastError !== undefined) {
    throw new Error('lastError not scoped to the callback');
  }
  document.documentElement.setAttribute('data-cem-visits', String(persisted));
  document.documentElement.setAttribute('data-cem-storage-id', runtime.id);
})();
