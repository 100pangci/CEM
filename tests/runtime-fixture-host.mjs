// Independent test Host. vm contexts model distinct globals; node:vm is NOT
// a security boundary. Run only CEM-owned fixtures. No Chrome, network or ADB.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { Script, createContext } from 'node:vm';

const [bindingPath, htmlPath] = process.argv.slice(2);
const binding = new Script(readFileSync(bindingPath, 'utf8'), { filename: 'content-api.js' });
const pageScript = new Script(readFileSync(htmlPath, 'utf8').match(/<script>([\s\S]*?)<\/script>/)[1], { filename: 'first.html' });
const inbox = createInterface({ input: process.stdin, terminal: false });
const pending = new Map();
let requestId = 0;
let activeWorlds = new Map();
const send = message => process.stdout.write(`${JSON.stringify(message)}\n`);
const request = (endpoint, raw) => new Promise(resolve => {
  const id = ++requestId;
  pending.set(id, resolve);
  send({ kind: 'rpc', endpoint, id, raw });
});

async function run({ start, idle }) {
  assert.equal(pending.size, 0);
  activeWorlds = new Map();
  const attrs = new Map();
  const listeners = [];
  const document = {
    documentElement: {
      setAttribute: (key, value) => attrs.set(key, String(value)),
      getAttribute: key => attrs.get(key) ?? null,
    },
    addEventListener: (type, fn, options) => listeners.push({ type, fn, once: options?.once }),
    dispatchEvent(event) {
      for (const listener of [...listeners]) {
        if (listener.type !== event.type) continue;
        if (listener.once) listeners.splice(listeners.indexOf(listener), 1);
        listener.fn(event);
      }
    },
  };
  const main = createContext({ document, Event, crypto: { randomUUID } });
  main.window = main;
  const execute = batches => {
    for (const batch of batches) {
      let world = activeWorlds.get(batch.endpoint);
      if (!world) {
        const context = createContext({ document });
        send({ kind: 'world', endpoint: batch.endpoint });
        const receive = binding.runInContext(context)(batch.metadata, raw => request(batch.endpoint, raw));
        world = { context, receive };
        activeWorlds.set(batch.endpoint, world);
      }
      for (const file of batch.files) new Script(file.text, { filename: file.path }).runInContext(world.context, { timeout: 1000 });
    }
  };
  execute(start);
  pageScript.runInContext(main, { timeout: 1000 });
  execute(idle);
  await Promise.all([...activeWorlds.values()].map(world => world.context.cemReady));
  send({ kind: 'result', first: main.__cemFirst, mainApi: new Script('typeof globalThis.chrome').runInContext(main), attrs: Object.fromEntries(attrs) });
}

const watchdog = setTimeout(() => { console.error('Fixture Host timed out'); process.exit(2); }, 20000);
watchdog.unref();
let running = false;
inbox.on('line', line => {
  const message = JSON.parse(line);
  if (message.kind === 'run') {
    assert.ok(!running);
    running = true;
    run(message).catch(error => {
      console.error(error);
      process.exit(1);
    }).finally(() => { running = false; });
  } else if (message.kind === 'reply') {
    const resolve = pending.get(message.id);
    assert.ok(resolve);
    pending.delete(message.id);
    for (const event of message.events) activeWorlds.get(event.destination)?.receive(event.name, JSON.stringify(event.arguments));
    resolve(JSON.stringify(message.wire));
  } else {
    throw new Error('Unexpected fixture Host frame');
  }
});
