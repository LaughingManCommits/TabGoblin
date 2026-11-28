import assert from 'node:assert/strict';
import { createServer } from 'node:net';
import test from 'node:test';
import { chromeBinary, chromeWithExtensions, freePort, until } from './support.mjs';

test('until returns what the condition gave, once it gives something', async () => {
  let asked = 0;
  assert.equal(await until(() => (++asked >= 3 ? 'there' : null), 'the third time'), 'there');
  assert.equal(asked, 3);
});

test('until names what it waited for when the time is up', async () => {
  await assert.rejects(until(() => false, 'nothing at all', 150), /timed out waiting for nothing at all/);
});

test('a free port can be listened on', async () => {
  const port = await freePort();
  assert.ok(Number.isInteger(port) && port > 0, String(port));
  const server = createServer();
  await new Promise((done, fail) => server.once('error', fail).listen(port, '127.0.0.1', done));
  await new Promise((done) => server.close(done));
});

test('Chrome is the installed one unless TABGOBLIN_CHROME names another', (t) => {
  const before = process.env.TABGOBLIN_CHROME;
  t.after(() => { if (before === undefined) delete process.env.TABGOBLIN_CHROME; else process.env.TABGOBLIN_CHROME = before; });
  delete process.env.TABGOBLIN_CHROME;
  assert.deepEqual(chromeBinary(), { channel: 'chrome' });
  process.env.TABGOBLIN_CHROME = '/somewhere/chrome';
  assert.deepEqual(chromeBinary(), { executablePath: '/somewhere/chrome' });
});

test('a Chrome for the extension has its profile in the work folder and no window unless HEADED is set', (t) => {
  const before = process.env.HEADED;
  t.after(() => { if (before === undefined) delete process.env.HEADED; else process.env.HEADED = before; });
  delete process.env.HEADED;
  const options = chromeWithExtensions('/work', { windowSize: '800,600' });
  assert.equal(options.headless, true);
  assert.equal(options.enableExtensions, true);
  assert.match(options.userDataDir, /work.profile$/);
  assert.ok(options.args.includes('--window-size=800,600'), options.args.join(' '));
  process.env.HEADED = '1';
  assert.equal(chromeWithExtensions('/work').headless, false);
});
