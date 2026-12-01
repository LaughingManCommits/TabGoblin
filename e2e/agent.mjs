// Does a real model act on the cues in the commands' answers? This gives the tabgoblin commands to
// an actual agent (the `claude` CLI in print mode, with its terminal tool allowed to run nothing but
// those commands, and the skill for Claude Code as what it is told) and gives it questions that
// cannot be answered from the first look at the page: the answer is collapsed, below the viewport,
// or only loaded on scroll. The prompts do not say how to get there.
//
//   node agent.mjs                 all tasks, model alias "sonnet"
//   AGENT_MODEL=haiku node agent.mjs
//
// Uses your Claude account and costs a few cents per run.

import { spawn } from 'node:child_process';
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';
import { startDemo } from '../demo-site/server.mjs';
import { Server } from './cli-agent.mjs';
import { chromeWithExtensions, freePort, installExtension, lookAt, openPopup, pairingToken, sleep } from './support.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const JAR = resolve(HERE, '../java-server/target/tabgoblin.jar');
const EXTENSION = resolve(HERE, '../chrome-extension/dist');
const MODEL = process.env.AGENT_MODEL || 'sonnet';
// What the agent may run: commands of the tabgoblin program, by name, in its terminal; and look at a file, for a screenshot.
const command = (name) => `Bash(tabgoblin ${name}:*)`;
const ANY_COMMAND = 'Bash(tabgoblin:*)';

const TASKS = [
  {
    name: 'answers hidden in collapsed sections',
    site: 'A',
    access: 'write',
    prompt: 'In the browser, look at the web page the user has authorized and answer three questions: '
      + '(1) What does version 2.4 fix, according to the release notes? '
      + '(2) How many issues were closed this week? '
      + '(3) What is the last heading on the page? Reply with the three answers only.',
    expect: [/export/i, /\b12\b/, /footer/i],
  },
  {
    name: 'screenshots only, answer is below the fold',
    site: 'A',
    access: 'read',
    allowed: [command('status'), command('screenshot'), command('scroll'), 'Read'],
    prompt: 'You can only look at the authorized web page through screenshots. '
      + 'What is the text of the link at the very bottom of the page? Reply with the link text only.',
    expect: [/about this tracker/i],
  },
  {
    name: 'list that loads more on scroll',
    site: 'B',
    access: 'read',
    prompt: 'In the browser, list every note in the notes app the user has authorized. '
      + 'Make sure the list is complete. Reply with the note titles only.',
    expect: [/buy milk/i, /call the plumber/i, /renew passport/i],
  },
];


/** Runs the agent once and returns its tool calls, the cues it was shown, and its answer. */
function runAgent(prompt, allowed, env, cwd) {
  const proc = spawn('claude', [
    // Its terminal and its file reader, and of the terminal only what is allowed. No server of the
    // user's own settings takes part (--strict-mcp-config without a configuration names none).
    '-p', '--model', MODEL, '--strict-mcp-config', '--tools', 'Bash,Read', '--allowedTools', ...allowed,
    '--append-system-prompt', SKILL,
    '--output-format', 'stream-json', '--verbose', '--max-turns', '30',
  ], { env, cwd, stdio: ['pipe', 'pipe', 'pipe'] });
  proc.stdin.end(prompt);

  const calls = [];
  const cues = new Set();
  let answer = '';
  let meta = {};
  let stderr = '';
  let buffer = '';
  proc.stderr.on('data', (c) => { stderr += c; });
  proc.stdout.on('data', (chunk) => {
    buffer += chunk;
    let nl;
    while ((nl = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, nl).trim();
      buffer = buffer.slice(nl + 1);
      if (!line) continue;
      let event;
      try {
        event = JSON.parse(line);
      } catch {
        continue;
      }
      for (const block of event.message?.content ?? []) {
        if (event.type === 'assistant' && block.type === 'tool_use') {
          // A command line as the agent wrote it, without the agent's name that every command carries.
          calls.push(block.name === 'Bash' ? String(block.input?.command ?? '').replace(/\s*--agent\s+\S+/g, '')
            : `${block.name} ${JSON.stringify(block.input ?? {})}`);
        }
        if (event.type === 'user' && block.type === 'tool_result') {
          const text = JSON.stringify(block.content ?? '');
          const completeness = /Completeness: (PARTIAL|TRUNCATED|BLOCKED|UNKNOWN)/.exec(text);
          if (completeness) cues.add(`Completeness: ${completeness[1]}`);
          if (text.includes('shows only the visible viewport')) cues.add('screenshot coverage note');
          if (text.includes('loadedMore')) cues.add('loadedMore on scroll');
          if (text.includes('More below:')) cues.add('"More below" scroll line');
          if (text.includes('continue with offset')) cues.add('"continue with offset"');
        }
      }
      if (event.type === 'result') {
        answer = String(event.result ?? '');
        meta = { turns: event.num_turns, cost: event.total_cost_usd, isError: event.is_error };
      }
    }
  });
  return new Promise((done) => {
    const timer = setTimeout(() => proc.kill(), 300000);
    proc.once('exit', (code) => {
      clearTimeout(timer);
      done({ calls, cues: [...cues], answer, meta, code, stderr });
    });
  });
}

const work = mkdtempSync(join(tmpdir(), 'tabgoblin-agent-'));
const wsPort = await freePort();
const PROGRAM = ['java', '-jar', JAR];
const options = ['--port', String(wsPort), '--token-file', join(work, 'pairing-token'), '--no-panel'];
const token = pairingToken([...PROGRAM.slice(1), ...options]);
// The skill for Claude Code, as it would be installed: what the agent knows of the commands.
const SKILL = readFileSync(resolve(HERE, '../skills/claude-code/tabgoblin/SKILL.md'), 'utf8').replace(/^---\n[\s\S]*?\n---\n/, '');
// The command `tabgoblin` on the agent's path, as a download has it, for this server's port and token.
const bin = join(work, 'bin');
mkdirSync(bin);
writeFileSync(join(bin, 'tabgoblin'), `#!/bin/sh\nexec java -jar "${JAR}" "$@"\n`);
chmodSync(join(bin, 'tabgoblin'), 0o755);
const agentEnv = { ...process.env, PATH: `${bin}${process.platform === 'win32' ? ';' : ':'}${process.env.PATH}`,
  TABGOBLIN_PORT: String(wsPort), TABGOBLIN_TOKEN_FILE: join(work, 'pairing-token') };
delete agentEnv.CLAUDECODE; // allow starting the CLI from inside another Claude Code session
// The one server, started here so that it ends with this script; the agent's commands go to it.
const server = new Server(PROGRAM, options, { TABGOBLIN_COMMAND_IDLE_SECONDS: '3600' });
const demo = await startDemo(0, 0, 0);
let browser;
let failed = 0;

try {
  await server.ready();
  browser = await puppeteer.launch(chromeWithExtensions(work));
  const { extension } = await installExtension(browser, EXTENSION);
  const page = (await browser.pages())[0] ?? await browser.newPage();

  /** Clicks the toolbar button on the page like a user. */
  async function freshPopup() {
    return openPopup(extension, page, { fresh: true });
  }

  let paired = false;
  console.log(`Model: ${MODEL}`);
  for (const task of TASKS) {
    console.log(`\n=== ${task.name}`);
    await page.goto((task.site === 'A' ? demo.originA : demo.originB) + '/');
    const popup = await freshPopup();
    if (!paired) {
      await popup.waitForFunction(() => !document.getElementById('pairing').hidden);
      await popup.type('#token', token);
      // The popup has no port: the server here is on a port of its own, which goes into the extension's storage.
      await lookAt(extension, wsPort);
      await popup.click('#pair');
      paired = true;
    }
    // On the site of the previous task the tab's session is still there and only the access level
    // changes. On another site that session is suspended, and the tab is authorized afresh.
    await sleep(1000); // one refresh of the popup's state
    const authorizable = await popup.$eval('#authorizeBox', (el) => !el.hidden);
    if (authorizable) {
      await popup.waitForFunction(() => !document.getElementById('authorize').disabled);
      await popup.select('#newAccess', task.access);
      await popup.click('#authorize');
      await popup.waitForFunction(() => document.getElementById('authorizeBox').hidden);
    } else {
      const existing = await popup.evaluate(() => [...document.querySelectorAll('.session')]
        .find((row) => [...row.querySelectorAll('.chip')].some((c) => c.textContent === 'this tab')).dataset.session);
      await popup.$eval(`.session[data-session="${existing}"] .mode`, (el, value) => {
        el.value = value;
        el.dispatchEvent(new Event('change'));
      }, task.access);
    }
    await sleep(300);
    await page.bringToFront();

    const allowed = task.allowed ?? [ANY_COMMAND, 'Read'];
    const run = await runAgent(task.prompt, allowed, agentEnv, work);
    const missing = task.expect.filter((re) => !re.test(run.answer));
    const ok = missing.length === 0 && !run.meta.isError;
    if (!ok) failed++;

    console.log(`prompt: ${task.prompt}`);
    console.log(`tool calls (${run.calls.length}):`);
    for (const call of run.calls) console.log(`  - ${call.slice(0, 120)}`);
    console.log(`cues the agent was shown: ${run.cues.join(', ') || 'none'}`);
    console.log(`answer: ${run.answer.replace(/\s+/g, ' ').slice(0, 400)}`);
    console.log(`${ok ? 'PASS' : 'FAIL'}${missing.length ? ` (missing ${missing.map(String).join(', ')})` : ''}`
      + ` | turns ${run.meta.turns ?? '?'} | cost $${run.meta.cost?.toFixed?.(3) ?? '?'}`);
    if (!run.answer) console.log(`  agent exit ${run.code}; stderr: ${run.stderr.slice(0, 600)}`);
  }
} finally {
  await browser?.close().catch(() => undefined);
  await server.stop().catch(() => undefined);
  await demo.close();
  try {
    rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  } catch {
    // profile directory still being released
  }
}
console.log(`\n${TASKS.length - failed} of ${TASKS.length} tasks answered correctly`);
process.exit(failed ? 1 : 0);
