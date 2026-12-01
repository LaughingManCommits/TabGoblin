// An agent of the command line, as the scripts in this folder drive it: every tool call is one
// command, a process of its own that prints one JSON object and ends with an exit code. And the
// one server, started by the script itself so that the script holds its log.

import { spawn } from 'node:child_process';
import { connect } from 'node:net';

/**
 * A step may start a command and look at the popup before it waits for the answer. A command that
 * fails meanwhile then fails that step where it awaits the command, and not the whole run as a
 * rejection nobody was waiting for.
 */
function handled(promise) {
  promise.catch(() => {});
  return promise;
}

/** Whether something listens on that port of the loopback address. */
export function listens(port) {
  return new Promise((done) => {
    const socket = connect(port, '127.0.0.1');
    socket.once('connect', () => { socket.destroy(); done(true); });
    socket.once('error', () => done(false));
  });
}

/**
 * One agent: a name, which selects its key, and the server options that every one of its commands
 * carries. The agent is the same at every command by its name.
 */
export class CliAgent {
  /**
   * @param name    the agent's name, given as --agent to every command
   * @param program how the program is started: the java command and the jar, as ['java', '-jar', jar]
   * @param server  the options that every command carries after its own: --port, --token-file, --no-panel
   * @param env     variables for the commands' processes, on top of this process's own
   */
  constructor(name, { program, server = [], env = {}, timeoutMs = 180000 }) {
    this.name = name;
    this.program = program;
    this.server = server;
    this.env = env;
    this.timeoutMs = timeoutMs;
    /** What every command of this agent wrote on its error output: diagnostics, never its answer. */
    this.log = '';
  }

  /** The whole command line of one command. */
  argv(command, args = []) {
    return [...this.program.slice(1), command, ...args.map(String), '--agent', this.name, ...this.server];
  }

  /**
   * Starts one command. `done` settles with what it said: its exit code, the one JSON object it
   * printed (`out`, null when `ended` and it printed nothing), `text`, and its error output.
   * `end(signal)` ends the process, as a user's Ctrl+C or an agent's time limit does.
   * With `plain` the output is the text itself and is not read as JSON.
   */
  start(command, args = [], { stdin = '', plain = false } = {}) {
    const argv = this.argv(command, args);
    const proc = spawn(this.program[0], argv, { stdio: ['pipe', 'pipe', 'pipe'], env: { ...process.env, ...this.env } });
    let stdout = '';
    let stderr = '';
    let ended = false;
    proc.stdout.on('data', (chunk) => { stdout += chunk; });
    proc.stderr.on('data', (chunk) => { stderr += chunk; });
    proc.stdin.on('error', () => {}); // a command that does not read its input may end before it is written
    const done = handled(new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        proc.kill();
        reject(new Error(`the command ${command} of ${this.name} gave no answer within ${this.timeoutMs} ms`));
      }, this.timeoutMs);
      proc.once('error', (error) => {
        clearTimeout(timer);
        reject(error);
      });
      // Only at 'close' is everything the process wrote read.
      proc.once('close', (exit, signal) => {
        clearTimeout(timer);
        this.log += stderr;
        const said = { command, exit, signal, ended, stdout, stderr };
        if (plain) {
          resolve({ ...said, out: null, text: stdout });
          return;
        }
        if (ended && stdout.trim() === '') {
          resolve({ ...said, out: null, text: '' });
          return;
        }
        let out;
        try {
          out = JSON.parse(stdout);
        } catch {
          reject(new Error(`the command ${command} of ${this.name} printed what is not one JSON object (exit code ${exit}): `
            + `${stdout.slice(0, 400)}\n${stderr.slice(0, 400)}`));
          return;
        }
        if (out === null || typeof out !== 'object' || Array.isArray(out)) {
          reject(new Error(`the command ${command} of ${this.name} printed ${stdout.slice(0, 200)}, which is not a JSON object`));
          return;
        }
        // The exit code says what the object says: 0 for an answer, another for an error.
        if (!ended && (out.ok === true) !== (exit === 0)) {
          reject(new Error(`the command ${command} of ${this.name} exited with ${exit}, and printed ok=${out.ok}: ${stdout.slice(0, 400)}`));
          return;
        }
        resolve({ ...said, out, text: out.text ?? '' });
      });
    }));
    proc.stdin.end(stdin);
    return {
      done,
      process: proc,
      end: (how = 'SIGTERM') => {
        ended = true;
        proc.kill(how);
      },
    };
  }

  /** One command, and what it said. */
  run(command, args = [], options = {}) {
    return this.start(command, args, options).done;
  }

  /**
   * Starts one tool call, its arguments as one JSON object on the command's input ("--args -").
   * The input is read as UTF-8 everywhere; a command line is decoded by the system's own encoding,
   * which loses what is not ASCII where that encoding is not UTF-8. `done` settles as {@link tool} does.
   */
  startTool(name, args = {}) {
    const given = Object.keys(args).length > 0;
    const started = this.start(name, given ? ['--args', '-'] : [], { stdin: given ? JSON.stringify(args) : '' });
    return { ...started, done: handled(started.done.then(flatten)) };
  }

  /**
   * Calls a tool and flattens what the command said to { text, image, isError }: the text an
   * agent reads (an error's as "Error [CODE]: message"), the image ({ mimeType, base64 }) or
   * null, and whether it is an error. Beside them: the error's code, the exit code, and whether
   * the outcome is unknown.
   */
  tool(name, args = {}) {
    return this.startTool(name, args).done;
  }
}

function flatten(ran) {
  const out = ran.out ?? {};
  return {
    text: ran.text,
    image: out.image ?? null,
    isError: out.ok !== true,
    code: out.error?.code ?? null,
    outcome: out.outcome ?? null,
    exit: ran.exit,
    ended: ran.ended,
    out: ran.out,
  };
}

/**
 * The one server, as a command starts it when none runs, but started here so that its log is
 * this script's: the server that a command starts writes its log nowhere, and a command's own
 * error output has only its agent's lines, and only while it runs. It is started as one the user
 * started (--standing): it does not end by itself when no agent is there, as before the first
 * command, but when the script stops it.
 */
export class Server {
  /**
   * @param program how the program is started, as ['java', '-jar', jar]
   * @param options the server's options: --port, --token-file, --settings, --no-panel
   * @param env     variables for the server's process, on top of this process's own
   */
  constructor(program, options, env = {}) {
    this.port = Number(options[options.indexOf('--port') + 1]);
    this.log = '';
    this.proc = spawn(program[0], [...program.slice(1), '--hub', '--standing', ...options], {
      stdio: ['ignore', 'ignore', 'pipe'], env: { ...process.env, ...env },
    });
    this.proc.stderr.on('data', (chunk) => { this.log += chunk; });
    this.exited = new Promise((resolve) => {
      this.proc.once('close', (code, signal) => resolve(signal ?? code));
      this.proc.once('error', () => resolve(null));
    });
  }

  /** Resolves once the server listens; rejects if it ended first or did not listen in time. */
  async ready(timeoutMs = 20000) {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      if (this.proc.exitCode !== null || this.proc.signalCode !== null) {
        throw new Error(`the server ended before it listened:\n${this.log.slice(-1000)}`);
      }
      if (await listens(this.port)) return this;
      if (Date.now() > deadline) throw new Error(`the server did not listen on ${this.port} within ${timeoutMs} ms`);
      await new Promise((r) => setTimeout(r, 100));
    }
  }

  /** Ends the server as Ctrl+C or a signal does, in order; resolves with its exit code, or the signal that ended it. */
  async stop(timeoutMs = 10000) {
    if (this.proc.exitCode !== null || this.proc.signalCode !== null) return this.exited;
    this.proc.kill('SIGTERM');
    let timer;
    const late = new Promise((resolve) => { timer = setTimeout(() => resolve('still running'), timeoutMs); });
    const ended = await Promise.race([this.exited, late]);
    clearTimeout(timer);
    if (ended === 'still running') {
      this.proc.kill('SIGKILL');
      await this.exited;
    }
    return ended;
  }
}
