// Optional smoke check against real websites, to see the generic tools on real-world DOMs.
// Nothing is submitted: it reads, scrolls, takes a screenshot, follows one same-origin link and
// types into the first text box without sending it.
//
//   node live.mjs https://en.wikipedia.org/wiki/Web_browser https://news.ycombinator.com/

import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';
import { CliAgent, Server } from './cli-agent.mjs';
import { chromeWithExtensions, freePort, installExtension, lookAt, openPopup, pairingToken } from './support.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const JAR = resolve(HERE, '../java-server/target/tabgoblin.jar');
const EXTENSION = resolve(HERE, '../chrome-extension/dist');
const urls = process.argv.slice(2);
if (!urls.length) {
  console.error('usage: node live.mjs <url> [<url> ...]');
  process.exit(2);
}


const work = mkdtempSync(join(tmpdir(), 'tabgoblin-live-'));
const wsPort = await freePort();
const PROGRAM = ['java', '-jar', JAR];
const options = ['--port', String(wsPort), '--token-file', join(work, 'pairing-token'), '--no-panel'];
const token = pairingToken([...PROGRAM.slice(1), ...options]);
// The one server, started here so that it ends with this script; the agent's commands go to it.
const server = new Server(PROGRAM, options, { TABGOBLIN_COMMAND_IDLE_SECONDS: '3600' });
const agent = new CliAgent('live-check', { program: PROGRAM, server: options });
let browser;
let problems = 0;

try {
  await server.ready();
  browser = await puppeteer.launch(chromeWithExtensions(work));
  const { extension } = await installExtension(browser, EXTENSION);
  const page = (await browser.pages())[0] ?? await browser.newPage();

  async function freshPopup() {
    return openPopup(extension, page, { fresh: true });
  }

  let paired = false;
  for (const url of urls) {
    console.log(`\n=== ${url}`);
    try {
      await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 45000 });
      const popup = await freshPopup();
      if (!paired) {
        await popup.waitForFunction(() => !document.getElementById('pairing').hidden);
        await popup.type('#token', token);
        // The popup has no port: the server here is on a port of its own, which goes into the extension's storage.
        await lookAt(extension, wsPort);
        await popup.click('#pair');
        // The agent is the server's from its first command on.
        await agent.tool('browser_status');
        await popup.waitForFunction(() => document.getElementById('connection').textContent.includes('agent connected'));
        paired = true;
      }
      await popup.waitForFunction(() => !document.getElementById('authorizeBox').hidden && !document.getElementById('authorize').disabled);
      await popup.select('#newAccess', 'write');
      await popup.click('#authorize');
      await popup.waitForFunction(() => document.getElementById('authorizeBox').hidden);

      const timed = async (name, args) => {
        const started = Date.now();
        const result = await agent.tool(name, args);
        return { ...result, ms: Date.now() - started };
      };
      const origin = new URL(page.url()).origin;
      console.log((await agent.tool('browser_status')).text.split('\n').filter((l) => /origin|Access/.test(l)).join(' | '));

      const snap = await timed('browser_snapshot', {});
      if (snap.isError) throw new Error(snap.text);
      const lines = snap.text.split('\n');
      const count = (re) => lines.filter((l) => re.test(l)).length;
      console.log(`snapshot: ${lines.length} lines in ${snap.ms}ms (headings ${count(/\] Heading/)}, links ${count(/\] Link/)}, buttons ${count(/\] Button/)}, fields ${count(/\] (Textbox|Combobox|Checkbox|Radio)/)}, clickable ${count(/\] Clickable/)}, text ${count(/^\s*(Text|Row):/)}, containers ${count(/\] (Navigation|Main|Section|List|Table|Article|Form|Banner|Footer)/)})`);
      console.log(lines.slice(2, 22).map((l) => `    ${l.slice(0, 110)}`).join('\n'));

      const extract = await timed('browser_extract', { max_chars: 3000 });
      console.log(`extract: ${extract.isError ? extract.text : extract.text.split('\n').filter((l) => /^(Text|Completeness):/.test(l)).join(' | ')} in ${extract.ms}ms`);
      const outline = await timed('browser_extract', { outline: true });
      console.log(`outline: ${outline.isError ? outline.text : outline.text.split('\n').find((l) => l.startsWith('Outline:'))} in ${outline.ms}ms`);

      const scroll = await agent.tool('browser_scroll', { direction: 'down' });
      console.log(`scroll: ${scroll.text.replace(/\s+/g, ' ')}`);
      const viewport = await agent.tool('browser_snapshot', { viewport_only: true });
      console.log(`viewport snapshot after scroll: ${viewport.text.split('\n').length} lines`);

      const shot = await agent.tool('browser_screenshot');
      console.log(`screenshot: ${shot.image ? `${shot.image.mimeType}, ${Math.round(shot.image.base64.length * 0.75 / 1024)} KB` : shot.text}`);

      const field = lines.find((l) => /^\s*\[\d+\] Textbox/.test(l) && !/read-only|disabled|value hidden/.test(l));
      if (field) {
        const fill = await agent.tool('browser_fill', { ref: Number(/^\s*\[(\d+)\]/.exec(field)[1]), text: 'hello from the agent' });
        console.log(`fill ${field.trim().slice(0, 60)}: ${fill.text.replace(/\s+/g, ' ')}`);
      } else {
        console.log('fill: no text box in the snapshot');
      }

      const link = lines.find((l) => /^\s*\[\d+\] Link: .+ -> \/[^#]/.test(l) && !l.includes('(external') && !l.includes('new tab'));
      if (link) {
        const click = await agent.tool('browser_click', { ref: Number(/^\s*\[(\d+)\]/.exec(link)[1]) });
        console.log(`click ${link.trim().slice(0, 70)}: ${click.text.replace(/\s+/g, ' ').slice(0, 200)}`);
        const back = await agent.tool('browser_navigate', { history: 'back' });
        console.log(`back: ${back.text.replace(/\s+/g, ' ').slice(0, 160)}`);
        const after = await agent.tool('browser_snapshot', { interactive_only: true });
        console.log(`after click: ${after.isError ? after.text : after.text.split('\n').slice(0, 2).join(' | ')}`);
      }
      const blocked = await agent.tool('browser_navigate', { url: 'https://example.org/' });
      console.log(`navigate off-origin: ${blocked.text.slice(0, 90)}`);
      if (!blocked.text.includes('NAVIGATION_BLOCKED') || !new URL(page.url()).origin.startsWith(origin)) problems++;
      if (!shot.image) problems++;
    } catch (e) {
      problems++;
      console.log(`  PROBLEM: ${e.message}`);
    }
  }
} finally {
  await browser?.close().catch(() => undefined);
  await server.stop().catch(() => undefined);
  try {
    rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  } catch {
    // profile directory still being released
  }
}
console.log(problems ? `\n${problems} problem(s)` : '\nLive check finished without problems');
process.exit(problems ? 1 : 0);
