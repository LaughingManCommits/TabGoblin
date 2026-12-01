import assert from 'node:assert/strict';
import test from 'node:test';
import { CliAgent, Server, listens } from './cli-agent.mjs';
import { freePort } from './support.mjs';

/** An agent whose "program" is a Node script: it gets the command line a real command would get. */
const agentRunning = (script, options = {}) => new CliAgent('agent-test', {
  program: [process.execPath, '-e', script], server: ['--port', '1234', '--no-panel'], ...options,
});

test('a tool call is one command: the tool, its arguments as one JSON object on its input, the agent, then the server options', async () => {
  const agent = agentRunning(`
    const argv = process.argv.slice(1);
    let input = '';
    process.stdin.setEncoding('utf8');
    process.stdin.on('data', (c) => { input += c; });
    process.stdin.on('end', () => {
      console.error('[tabgoblin] a line of the log');
      console.log(JSON.stringify({ ok: true, tool: argv[0], text: JSON.stringify({ argv, input }), result: { done: true } }));
    });
  `);
  const result = await agent.tool('browser_click', { ref: 12, fields: [{ ref: 3, text: 'Zoë 日本語 👍' }] });
  assert.deepEqual(JSON.parse(result.text), {
    argv: ['browser_click', '--args', '-', '--agent', 'agent-test', '--port', '1234', '--no-panel'],
    input: '{"ref":12,"fields":[{"ref":3,"text":"Zoë 日本語 👍"}]}',
  });
  assert.equal(result.isError, false);
  assert.equal(result.exit, 0);
  assert.equal(result.image, null);
  assert.deepEqual(result.out.result, { done: true });
  assert.match(agent.log, /a line of the log/);
  // Without arguments there is no --args.
  assert.deepEqual(JSON.parse((await agent.tool('browser_status')).text),
    { argv: ['browser_status', '--agent', 'agent-test', '--port', '1234', '--no-panel'], input: '' });
});

test('an error is flattened to the text an agent reads, with its code, its exit code and an unknown outcome', async () => {
  const agent = agentRunning(`
    console.log(JSON.stringify({ ok: false, tool: 'browser_click', error: { code: 'TIMEOUT', message: 'late' }, outcome: 'unknown',
      text: 'Error [TIMEOUT]: late' }));
    process.exitCode = 4;
  `);
  const result = await agent.tool('browser_click', { ref: 1 });
  assert.equal(result.isError, true);
  assert.equal(result.text, 'Error [TIMEOUT]: late');
  assert.equal(result.code, 'TIMEOUT');
  assert.equal(result.outcome, 'unknown');
  assert.equal(result.exit, 4);
});

test('an image comes as it is printed', async () => {
  const agent = agentRunning("console.log(JSON.stringify({ ok: true, text: 'shot', image: { mimeType: 'image/jpeg', base64: '/9j/' } }))");
  assert.deepEqual((await agent.tool('browser_screenshot')).image, { mimeType: 'image/jpeg', base64: '/9j/' });
});

test('anything but one JSON object on the output fails the call', async () => {
  for (const script of ["console.log('Picked up something'); console.log('{}')", "console.log('[1, 2]')", '']) {
    await assert.rejects(agentRunning(script).tool('browser_status'), /not one JSON object|not a JSON object/);
  }
});

test('an exit code that does not say what the object says fails the call', async () => {
  await assert.rejects(agentRunning("console.log(JSON.stringify({ ok: true, text: '' })); process.exitCode = 1").tool('browser_status'),
    /exited with 1, and printed ok=true/);
  await assert.rejects(agentRunning("console.log(JSON.stringify({ ok: false, text: '' }))").tool('browser_status'),
    /exited with 0, and printed ok=false/);
});

test('--plain output is the text itself', async () => {
  const ran = await agentRunning("console.log('Error [PAUSED]: paused'); process.exitCode = 1").run('snapshot', ['--plain'], { plain: true });
  assert.equal(ran.text, 'Error [PAUSED]: paused\n');
  assert.equal(ran.exit, 1);
});

test('the input is given to the command', async () => {
  const agent = agentRunning(`
    let input = '';
    process.stdin.on('data', (c) => { input += c; });
    process.stdin.on('end', () => console.log(JSON.stringify({ ok: true, text: input })));
  `);
  assert.equal((await agent.run('submit', ['--args', '-'], { stdin: '{"ref":1}' })).text, '{"ref":1}');
});

test('a command the script ends says what it printed on its way out, or nothing', { skip: process.platform === 'win32' && 'a signal ends a process on Windows without its handlers' }, async () => {
  const printing = agentRunning(`
    process.on('SIGTERM', () => {
      console.log(JSON.stringify({ ok: false, error: { code: 'CANCELLED', message: 'x' }, outcome: 'unknown', text: 'Error [CANCELLED]: x' }));
      process.exit(143);
    });
    console.error('running');
    setTimeout(() => {}, 20000);
  `);
  const call = printing.startTool('browser_wait_for', { text: 'never' });
  await new Promise((r) => call.process.stderr.once('data', r));
  call.end();
  const said = await call.done;
  assert.equal(said.ended, true);
  assert.equal(said.code, 'CANCELLED');
  assert.equal(said.outcome, 'unknown');
  assert.equal(said.exit, 143);

  const silent = agentRunning("console.error('running'); setTimeout(() => {}, 20000)");
  const quiet = silent.startTool('browser_wait_for');
  await new Promise((r) => quiet.process.stderr.once('data', r));
  quiet.end();
  const nothing = await quiet.done;
  assert.equal(nothing.out, null);
  assert.equal(nothing.isError, true);
});

test('a program that cannot be started fails the call', async () => {
  const agent = new CliAgent('agent-test', { program: ['tabgoblin-test-no-such-executable'] });
  await assert.rejects(agent.tool('browser_status'), { code: 'ENOENT' });
});

test('a command that hangs is ended at its time limit, and the call fails', async () => {
  const agent = agentRunning('setTimeout(() => {}, 20000)', { timeoutMs: 300 });
  await assert.rejects(agent.tool('browser_status'), /gave no answer within 300 ms/);
});

test('a call nobody waits for yet fails where it is awaited, not as an unhandled rejection', async () => {
  const unhandled = [];
  const note = (reason) => unhandled.push(reason);
  process.on('unhandledRejection', note);
  try {
    const call = agentRunning("console.log('not JSON')").tool('browser_status');
    await new Promise((resolve) => setTimeout(resolve, 1500)); // the step is busy elsewhere
    await assert.rejects(call, /not one JSON object/);
    assert.deepEqual(unhandled, []);
  } finally {
    process.off('unhandledRejection', note);
  }
});

test('the server is started with --hub --standing before its options, its log is kept, and a stop ends it in order', { skip: process.platform === 'win32' && 'a signal ends a process on Windows without its handlers' }, async () => {
  const port = await freePort();
  const script = `
    const options = process.argv.slice(1);
    if (options[0] !== '--hub' || options[1] !== '--standing') process.exit(9);
    const server = require('node:net').createServer().listen(Number(options[options.indexOf('--port') + 1]), '127.0.0.1');
    console.error('[tabgoblin] server listening');
    process.on('SIGTERM', () => { console.error('[tabgoblin] server ending'); server.close(); process.exit(143); });
  `;
  // After "--" Node passes the options on to the script instead of reading them itself.
  const server = new Server([process.execPath, '-e', script, '--'], ['--port', String(port), '--no-panel']);
  await server.ready(5000);
  assert.equal(await listens(port), true);
  assert.equal(await server.stop(), 143);
  assert.match(server.log, /server listening[\s\S]*server ending/);
  assert.equal(await listens(port), false);
});

test('a server that ends before it listens says so', async () => {
  const server = new Server([process.execPath, '-e', "console.error('no port'); process.exit(1)", '--'], ['--port', String(await freePort())]);
  await assert.rejects(server.ready(5000), /ended before it listened:\nno port/);
});
