// What the end-to-end suite and the scripts beside it share: waiting, a free port, the pairing
// token, a Chrome with the built extension in it, and the extension's worker and popup. Each
// script keeps its own steps; only the way to them is here. Nothing here is retried that a user
// would not do again: a wait looks again, a click is made once.

import { execFileSync } from 'node:child_process';
import { createServer } from 'node:net';
import { join } from 'node:path';

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** Asks `fn` until it gives something, every 100 ms, and returns that; after `timeoutMs` throws, naming `what`. */
export async function until(fn, what, timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const value = await fn();
    if (value) return value;
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
    await sleep(100);
  }
}

/** A port on the loopback address that nothing listens on now, for a server of the script's own. */
export function freePort() {
  return new Promise((done) => {
    const s = createServer();
    s.listen(0, '127.0.0.1', () => {
      const { port } = s.address();
      s.close(() => done(port));
    });
  });
}

/** The pairing token that `--show-token` prints for a server started with these arguments, or undefined. */
export function pairingToken(serverArgs) {
  return /Pairing token:\s*(\S+)/.exec(execFileSync('java', [...serverArgs, '--show-token'], { encoding: 'utf8' }))?.[1];
}

/** Which Chrome to start: the one `TABGOBLIN_CHROME` names, or else the installed Chrome. */
export function chromeBinary() {
  return process.env.TABGOBLIN_CHROME ? { executablePath: process.env.TABGOBLIN_CHROME } : { channel: 'chrome' };
}

/**
 * The options for a Chrome that takes an extension, with a fresh profile in `work`. It has no
 * window unless `HEADED` is set.
 */
export function chromeWithExtensions(work, { windowSize = '1280,900' } = {}) {
  return {
    ...chromeBinary(),
    headless: !process.env.HEADED,
    pipe: true,
    enableExtensions: true,
    userDataDir: join(work, 'profile'),
    defaultViewport: null,
    args: ['--no-first-run', '--no-default-browser-check', `--window-size=${windowSize}`],
  };
}

/** Installs the built extension in `folder` and returns its id and the extension. */
export async function installExtension(browser, folder) {
  const extensionId = await browser.installExtension(folder);
  return { extensionId, extension: (await browser.extensions()).get(extensionId) };
}

/** The extension's service worker, once it runs. */
export function serviceWorker(extension) {
  return until(async () => (await extension.workers())[0], 'the extension service worker');
}

/**
 * Tells the extension which port the script's server is on. The popup has no port: a user's
 * extension looks at the ports a server may be on, and a script's server is on a port of its own,
 * so the port goes into the extension's storage, which the worker takes up at once.
 */
export async function lookAt(extension, port) {
  await (await serviceWorker(extension)).evaluate((value) => chrome.storage.local.set({ port: value }), Number(port));
}

/** The extension's popup, if one is open. A popup belongs to the tab it was opened on and goes away with it: only a live one counts. */
export async function findPopup(extension) {
  for (const candidate of await extension.pages()) {
    if (candidate.url().includes('popup.html') && await candidate.evaluate(() => true).catch(() => false)) return candidate;
  }
  return undefined;
}

/**
 * Clicks the extension's toolbar button on `target`, as the user would, and returns the popup once
 * it shows its connection. A real popup closes as soon as the user clicks elsewhere, and Chrome
 * grants the extension a tab only on a new click of its button: `fresh` closes an open popup first.
 */
export async function openPopup(extension, target, { fresh = false } = {}) {
  let popup = await findPopup(extension);
  if (popup && fresh) {
    await popup.close().catch(() => undefined);
    await until(async () => !(await findPopup(extension)), 'the popup to close');
    popup = undefined;
  }
  if (!popup) {
    await target.bringToFront();
    await extension.triggerAction(target);
    popup = await until(() => findPopup(extension), 'the extension popup');
  }
  await popup.waitForSelector('#connection');
  return popup;
}
