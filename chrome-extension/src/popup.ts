// Popup: connected agents, sessions (one per authorized tab) with their controls, the activity
// feed and submission confirmations. All decisions are made in the background worker; this page
// only shows state and sends requests.

import { agentsSummary, disconnectCost, sessionsSummary, settingsSummary } from './panels.ts';
import { blockedBy, hostOf, offeredHere, originOf, requestHeldHere, type Limits } from './policy.ts';

type Mode = 'read' | 'explore' | 'write';

interface ActivityEntry {
  id: number;
  session: string | null;
  label: string;
  status: 'running' | 'ok' | 'error' | 'info';
  note?: string;
}

type AskMode = 'always' | 'auto' | 'never';

/** The settings for asking, as a session's own control names them. */
const ASKS: [AskMode, string][] = [['always', 'Ask every time'], ['auto', 'Ask the first time'], ['never', 'Do not ask']];

/** What each setting means, under the general control. */
const ASK_HINTS: Record<AskMode, string> = {
  always: 'You are asked about every submission.',
  auto: 'You are asked the first time for each button or text box. What you allow then passes for 15 minutes. '
    + 'Deleting, paying and publishing always ask.',
  never: 'You are asked only about deleting, paying, publishing and the like.',
};

interface SessionView {
  id: string;
  tabId: number;
  origin: string;
  origins: string[];
  suspended: boolean;
  /** One of its sites is on the list of blocked sites: nothing an agent does in it goes through. */
  blocked: boolean;
  mode: Mode;
  /** What it has under the user's policy, and whether one of its sites is outside the allowed ones. */
  access?: Mode;
  outside?: boolean;
  /** The name of the task the user filed the tab under, if any. */
  workspace?: string | null;
  paused: boolean;
  expiresAt: number | null;
  clientId: string | null;
  clientName: string | null;
  ownerConnected: boolean;
  lastSubmission: string | null;
  /** Requests of this session that are not put to the user for now: those they declined, or all. */
  notAsked: { requests: { how: 'click' | 'form' | 'enter' | null; label: string }[]; all: boolean };
  /** When the user is asked in this session, and what passes without a question right now. */
  ask: AskMode;
  passes: { how: 'click' | 'form' | 'enter'; label: string; minutes: number }[];
}

interface ClientView {
  id: string;
  name: string;
  /** The tabs a Disconnect would take from this agent. */
  tabs: number;
  /** Whether it has a key of its own, and so is the same agent at every start. */
  lasting?: boolean;
}

interface State {
  connection: 'unpaired' | 'connected' | 'disconnected' | 'pairing_failed' | 'version_mismatch';
  hasToken: boolean;
  /** When the user is asked about a submission: the general setting. */
  ask: AskMode;
  indicator: boolean;
  /** The panels the user has folded to one line. */
  folded: string[];
  clients: ClientView[];
  blockedClients: string[];
  /** The sites no agent may work on, from the server's settings; `everything` when those cannot be read. */
  blocked: { sites: string[]; everything: boolean };
  /** What the user's security policy restricts, from the server's settings. */
  limits: Limits;
  /** What agents ask the user for. The reason is the agent's own words. */
  requests: {
    id: string; kind: 'raise' | 'site' | 'add'; level: Mode; origin: string; session: string | null; reason: string; clientId: string; clientName: string;
  }[];
  sessions: SessionView[];
  activity: ActivityEntry[];
  pendingConfirm: {
    id: string; session: string; label: string; highImpact: boolean; word: string | null; how: 'click' | 'form' | 'enter';
    origin: string | null; preview: { field: string; text: string }[]; lasts: number | null;
  } | null;
}

const $ = <T extends HTMLElement>(id: string): T => document.getElementById(id) as T;

const MARKS: Record<ActivityEntry['status'], string> = { running: '→', ok: '✓', error: '✗', info: '·' };
const MODES: [Mode, string][] = [['read', 'Read'], ['explore', 'Explore'], ['write', 'Read / Write']];

let state: State | null = null;
let currentTab: { id: number; origin: string | null } | null = null;
let showSettings = false;
/** What the dynamic lists were last built from, so open dropdowns are not rebuilt under the user. */
const rendered: Record<string, string> = {};

/** https://example.com -> example.com; the scheme is shown only when it is not https. */
function displayOrigin(origin: string): string {
  return origin.startsWith('https://') ? origin.slice('https://'.length) : origin;
}

function agentName(client: { name: string | null; id: string | null }): string {
  return client.name || (client.id ? `Agent ${client.id}` : 'Any agent');
}

/**
 * The name to show for an agent. Two agents of the same kind (two windows of one IDE) report the
 * same name, so the id is added whenever another connected agent would read the same; it is the
 * id browser_status reports to that agent as "This agent".
 */
function agentLabel(client: { name: string | null; id: string | null }, connected: readonly ClientView[]): string {
  const name = agentName(client);
  const shared = connected.some((other) => other.id !== client.id && agentName(other) === name);
  return shared && client.id && client.name ? `${name} (${client.id})` : name;
}

/**
 * A request as the user was asked about it: the kind, Enter in a text box or a click, and the name
 * of the control. The name comes from the page and is shown as a quotation; what has none is
 * described in our own words. Without a kind, only the control is named.
 */
function requestName(how: 'click' | 'form' | 'enter' | null, label: string): string {
  const enter = how === 'form' || how === 'enter';
  const name = label ? `“${label}”` : enter ? 'a text box without a name' : 'a control without a name';
  return how === null ? name : `${enter ? 'Enter in' : 'clicking'} ${name}`;
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text = ''): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text) node.textContent = text;
  return node;
}

async function findCurrentTab(): Promise<void> {
  try {
    const tab = (await chrome.tabs.query({ active: true, currentWindow: true }))[0];
    currentTab = tab?.id === undefined ? null : { id: tab.id, origin: originOf(tab.url) };
  } catch {
    currentTab = null;
  }
}

async function request(message: object): Promise<void> {
  const error = $('error');
  try {
    const reply = await chrome.runtime.sendMessage(message) as { ok: boolean; error?: string; state: State };
    state = reply.state;
    error.hidden = reply.ok;
    if (!reply.ok) error.textContent = reply.error ?? 'Something went wrong.';
  } catch {
    error.hidden = false;
    error.textContent = 'The extension is restarting. Close and reopen this popup.';
  }
  render();
}

/** Rebuilds a list only when its data changed. */
function rebuild(key: string, data: unknown, build: () => void): void {
  const fingerprint = JSON.stringify(data);
  if (rendered[key] === fingerprint) return;
  rendered[key] = fingerprint;
  build();
}

function connectionText(s: State): string {
  switch (s.connection) {
    case 'unpaired': return 'Not paired';
    case 'connected': return s.clients.length === 1 ? '1 agent connected' : `${s.clients.length} agents connected`;
    // A server is there and did not take the token this extension holds: it was mistyped, or the
    // server's was rotated. What to do is said, and not that something failed.
    case 'pairing_failed': return "Paste the server's current token to connect";
    case 'version_mismatch': return 'Server and extension versions differ: update both';
    default: return 'Disconnected: is the MCP server running?';
  }
}

/** The user's security policy in one line, or nothing when it restricts nothing. Its words are the extension's own. */
function policyLine(limits: Limits): string {
  const parts: string[] = [];
  if (limits.strict) parts.push('strict: every submission is confirmed by you, and a click that may change something counts as one');
  if (limits.allowed.length) parts.push(`agents work only on ${limits.allowed.length === 1 ? limits.allowed[0] : `${limits.allowed.length} sites`}`);
  if (!limits.screenshots) parts.push('no screenshots');
  if (limits.maxAccess !== 'write') parts.push(`access up to ${limits.maxAccess === 'explore' ? 'Explore' : 'Read'}`);
  if (limits.sessionMaxMinutes) parts.push(`an authorization lasts at most ${limits.sessionMaxMinutes} min`);
  if (limits.sessionIdleMinutes) parts.push(`ends after ${limits.sessionIdleMinutes} min without a command`);
  return parts.length ? `Security policy: ${parts.join('; ')}. It is set in the TabGoblin server's settings file.` : '';
}

function renderAgents(s: State): void {
  $('agentsSection').hidden = !s.clients.length && !s.blockedClients.length;
  rebuild('agents', [s.clients, s.blockedClients], () => {
    const list = $('agents');
    list.replaceChildren();
    for (const client of s.clients) {
      const li = el('li');
      li.dataset.client = client.id;
      const cost = disconnectCost(client.tabs);
      const button = el('button', 'disconnect', 'Disconnect');
      button.title = cost.hint;
      button.addEventListener('click', () => void request({ type: 'disconnectClient', clientId: client.id }));
      const name = el('span', 'name', agentLabel(client, s.clients));
      // Whether this agent is the same agent at every start, or known for this start only.
      name.title = `${name.textContent ?? ''} · ${client.id} · ${client.lasting
        ? 'has a key of its own: the same agent at every start'
        : 'no key of its own: known for this start only, and its tabs do not come back after a restart'}`;
      li.append(name, el('span', 'tabs', cost.beside), button);
      list.append(li);
    }
    for (const id of s.blockedClients) {
      const li = el('li');
      const button = el('button', 'allow-agent', 'Allow again');
      button.addEventListener('click', () => void request({ type: 'allowClient', clientId: id }));
      li.append(el('span', 'name muted', `Agent ${id} (disconnected by you)`), button);
      list.append(li);
    }
  });
}

/** The requests whose first moment has not passed. */
const requestsHeld = new Set<string>();

const LEVELS: Record<Mode, string> = { read: 'Read', explore: 'Explore', write: 'Read / Write' };

/**
 * What agents ask for. A higher level on a session, or another site for it, is the user's to allow
 * here. A tab on another site cannot be given here: that takes the user's click on that tab, where
 * the request is offered.
 */
function renderRequests(s: State): void {
  $('requests').hidden = !s.requests.length;
  const sessionHere = s.sessions.find((x) => x.tabId === currentTab?.id) ?? null;
  const holder = sessionHere && [sessionHere.id, sessionHere.clientId, sessionHere.clientName, sessionHere.origins, sessionHere.suspended];
  rebuild('requests', [s.requests, s.clients, currentTab, holder], () => {
    const box = $('requests');
    box.replaceChildren();
    for (const asked of s.requests) {
      const row = el('div', 'request');
      row.dataset.request = asked.id;
      const who = agentLabel({ name: asked.clientName, id: asked.clientId }, s.clients);
      const own = s.sessions.find((x) => x.id === asked.session);
      const what = asked.kind === 'raise'
        ? `${who} asks for ${LEVELS[asked.level]} access in ${asked.session}, on ${displayOrigin(asked.origin)}.`
        : asked.kind === 'add'
          ? `${who} asks to add ${displayOrigin(asked.origin)} to ${asked.session}${own ? `, on ${displayOrigin(own.origin)}` : ''}, with its ${LEVELS[own?.mode ?? asked.level]} access.`
          : `${who} asks for ${LEVELS[asked.level]} access to ${displayOrigin(asked.origin)}.`;
      row.append(el('p', 'what', what));
      // The agent's own words, set apart as a quotation: they are not the extension's.
      if (asked.reason) row.append(el('p', 'reason', `Its reason: \u201c${asked.reason}\u201d`));
      if (asked.kind === 'site') {
        // On a tab of exactly that site that is not the asking agent's, the notice sent the user here: say what this tab is.
        const held = requestHeldHere(asked, sessionHere, currentTab?.origin ?? null);
        if (held === 'another' && sessionHere) {
          const owner = agentLabel({ name: sessionHere.clientName, id: sessionHere.clientId }, s.clients);
          row.append(el('p', 'how', `This tab is given to ${owner}, and a tab is for one agent: authorizing it again would end ${sessionHere.id}. `
            + `To give ${who} a tab, open ${displayOrigin(asked.origin)} in another tab and click the TabGoblin icon there.`));
        } else if (held === 'any' && sessionHere) {
          row.append(el('p', 'how', `This tab is authorized for any agent, so ${who} can use it already: Dismiss if that is enough. `
            + `For a tab of its own, open ${displayOrigin(asked.origin)} in another tab and click the TabGoblin icon there.`));
        } else {
          row.append(el('p', 'how', 'To give it: open that site in a tab and click the TabGoblin icon there. '
            + 'A tab you authorize for this agent on another site answers it as well. Nothing of the site is read before.'));
        }
      }
      if (asked.kind === 'add') {
        row.append(el('p', 'how', 'Added, the agent may take this tab there. Chrome then takes the extension\'s access to the tab: '
          + 'nothing there is read until you click the TabGoblin icon on that tab and resume the session.'));
      }
      const buttons = el('div', 'row');
      const deny = el('button', 'deny-request', asked.kind === 'site' ? 'Dismiss' : 'Deny');
      deny.addEventListener('click', () => void request({ type: 'answerRequest', id: asked.id, allow: false }));
      buttons.append(deny);
      if (asked.kind !== 'site') {
        const allow = el('button', 'primary allow-request', asked.kind === 'add' ? 'Add site' : `Allow ${LEVELS[asked.level]}`);
        allow.addEventListener('click', () => void request({ type: 'answerRequest', id: asked.id, allow: true }));
        buttons.append(allow);
      }
      row.append(buttons);
      box.append(row);
      // One that is still in its first moment stays held when the list is drawn anew.
      if (requestsHeld.has(asked.id)) for (const button of Array.from(buttons.querySelectorAll('button'))) button.disabled = true;
    }
  });
  for (const asked of s.requests) {
    if (requestsShown.has(asked.id)) continue;
    requestsHeld.add(asked.id);
    setTimeout(() => requestsHeld.delete(asked.id), ANSWER_DELAY_MS);
    holdRequest(asked.id);
  }
}

function renderSessions(s: State): void {
  renderRequests(s);
  // What the policy restricts is said above the sessions, whatever tab the popup is opened on.
  const policy = policyLine(s.limits);
  $('policyNote').hidden = !policy;
  $('policyText').textContent = policy;
  // Under the strict profile the setting for asking is not the user's to loosen here.
  $<HTMLSelectElement>('askMode').disabled = s.limits.strict;
  rebuild('workspaceNames', s.sessions.map((x) => x.workspace ?? ''), () => {
    const names = [...new Set(s.sessions.map((x) => x.workspace).filter((x): x is string => !!x))].sort();
    $('workspaceNames').replaceChildren(...names.map((name) => {
      const option = el('option');
      option.value = name;
      return option;
    }));
  });
  rebuild('sessions', [s.sessions, currentTab?.id, s.clients], () => {
    const box = $('sessions');
    box.replaceChildren();
    if (!s.sessions.length) box.append(el('div', 'empty', 'No tab is authorized'));
    // Tabs of one task stand together under the task's name; those without one come first.
    const ordered = [...s.sessions].sort((a, b) => (a.workspace ?? '').localeCompare(b.workspace ?? ''));
    let headed: string | null = null;
    for (const session of ordered) {
      if (session.workspace && session.workspace !== headed) {
        headed = session.workspace;
        const members = ordered.filter((x) => x.workspace === headed);
        const head = el('div', 'workspace');
        head.dataset.workspace = headed;
        const title = el('span', 'name', headed);
        title.title = `Workspace ${headed}: a name for these tabs. Each tab keeps its own agent, access and end.`;
        head.append(title, el('span', 'muted', `${members.length} tab${members.length === 1 ? '' : 's'}`));
        const name = headed;
        const all = (label: string, cls: string, type: string): void => {
          const button = el('button', `link ${cls}`, label);
          button.addEventListener('click', () => void request({ type, workspace: name }));
          head.append(button);
        };
        if (members.some((x) => !x.paused)) all('Pause all', 'pause-all', 'pauseWorkspace');
        else all('Resume all', 'resume-all', 'resumeWorkspace');
        all('Revoke all', 'revoke-all', 'revokeWorkspace');
        box.append(head);
      }
      const row = el('div', 'session');
      row.dataset.session = session.id;

      const line = el('div', 'line');
      const more = session.origins.length > 1 ? ` +${session.origins.length - 1} site${session.origins.length > 2 ? 's' : ''}` : '';
      const origin = el('span', 'origin', displayOrigin(session.origin) + more);
      origin.title = session.origins.join('\n');
      line.append(el('span', 'sid', session.id), origin);
      // The chips stay together. Where they do not fit beside the address they go below it: the
      // address is what tells one session from another.
      const chips = el('span', 'chips');
      if (session.tabId === currentTab?.id) chips.append(el('span', 'chip', 'this tab'));
      if (session.blocked) {
        const blocked = el('span', 'chip state', 'blocked');
        blocked.title = 'On your list of blocked sites, in the TabGoblin server\'s settings file. Nothing an agent does in this tab goes through.';
        chips.append(blocked);
      }
      if (session.suspended) chips.append(el('span', 'chip state', 'suspended'));
      else if (session.paused) chips.append(el('span', 'chip state', 'paused'));
      if (chips.childElementCount) line.append(chips);

      // Said as what it is: a tab has one owner, and no other agent can use it. A tab given to
      // any agent has none until one uses it, and that agent's it is from then on.
      const owner = session.clientId
        ? `Owner: ${agentLabel({ name: session.clientName, id: session.clientId }, s.clients)}${session.ownerConnected ? '' : ' (not connected)'}`
        : 'No owner yet: the first agent to use this tab gets it';
      const parts = [owner];
      if (session.expiresAt) parts.push(`until ${new Date(session.expiresAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}`);
      // What the session has under the policy, where that is less than what it was given.
      if (session.access && session.access !== session.mode) parts.push(`policy: ${session.access === 'explore' ? 'Explore' : 'Read'} at most`);
      if (session.outside) parts.push('not on a site your policy allows');
      if (session.lastSubmission) parts.push(`last submission ${session.lastSubmission.toLowerCase()}`);

      const controls = el('div', 'row');
      const mode = el('select', 'mode');
      mode.setAttribute('aria-label', `Access for ${session.id}`);
      for (const [value, label] of MODES) {
        const option = el('option', '', label);
        option.value = value;
        mode.append(option);
      }
      mode.value = session.mode;
      mode.addEventListener('change', () => void request({ type: 'setMode', session: session.id, mode: mode.value }));
      const pause = el('button', 'pause', session.paused ? 'Resume' : 'Pause');
      pause.addEventListener('click', () => void request({ type: session.paused ? 'resume' : 'pause', session: session.id }));
      const revoke = el('button', 'revoke', 'Revoke');
      revoke.addEventListener('click', () => void request({ type: 'revoke', session: session.id }));
      controls.append(mode, pause, revoke);

      const meta = el('div', 'meta', parts.join(' · '));
      meta.title = session.clientId
        ? 'Only this agent can use this tab. To give it to another agent, revoke it and authorize the tab for that agent.'
        : 'Authorized for any agent. The first agent that uses it becomes its owner, and no other agent can use it after that.';
      row.append(line, meta);
      // Said in the row, not only in a mark: why nothing the agent does here goes through.
      // Where every site is refused, that is said once above the rows, and the row has its mark.
      if (session.blocked && !s.blocked.everything) {
        row.append(el('div', 'meta blocked-note', 'Blocked: this site is on your list of blocked sites.'));
      }
      row.append(controls);
      // The task this tab is filed under. A name only: it changes where the tab is listed.
      const filing = el('div', 'row ws');
      const workspace = el('input', 'workspace-name');
      workspace.type = 'text';
      workspace.maxLength = 40;
      workspace.placeholder = 'Workspace';
      workspace.setAttribute('list', 'workspaceNames');
      workspace.setAttribute('aria-label', `Workspace of ${session.id}`);
      workspace.value = session.workspace ?? '';
      workspace.addEventListener('change', () => void request({ type: 'setWorkspace', session: session.id, workspace: workspace.value }));
      filing.append(el('span', 'caption', 'Workspace'), workspace);
      row.append(filing);
      // Asking is a matter of submitting, which only a session with write access can do.
      if (session.mode === 'write') {
        const asking = el('div', 'row asking');
        const ask = el('select', 'ask');
        ask.setAttribute('aria-label', `When to ask before ${session.id} submits`);
        for (const [value, label] of ASKS) {
          const option = el('option', '', label);
          option.value = value;
          ask.append(option);
        }
        ask.value = session.ask;
        ask.addEventListener('change', () => void request({ type: 'setAsk', session: session.id, value: ask.value }));
        asking.append(el('span', 'caption', 'Submissions'), ask);
        row.append(asking);
      }
      // What follows from asking stands under it, in one place: a no that still stands, and what passes.
      // A no stands for a while. The user sees that it does, and can take it back.
      if (session.notAsked.all || session.notAsked.requests.length) {
        // A no is to a kind of request on a control of that name: Enter in it, or a click on it.
        const names = session.notAsked.requests.map((request) => requestName(request.how, request.label));
        const held = el('div', 'held');
        held.append(el('span', '', session.notAsked.all
          ? 'Its requests were declined or not answered. It will not ask for a few minutes.'
          : `You declined ${names.join(', ')}. It will not ask again for a few minutes.`));
        const again = el('button', 'link askagain', 'Let it ask again');
        again.addEventListener('click', () => void request({ type: 'askAgain', session: session.id }));
        held.append(again);
        row.append(held);
      }
      // What the user allowed and now passes without a question: there to see, and to end.
      if (session.passes.length) {
        const passing = el('div', 'passing');
        // An Allow is for a kind of request on a control of that name: Enter in it, or a click on it.
        // The time it has left stays in one piece when the line breaks.
        const names = session.passes.map((pass) => `${requestName(pass.how, pass.label)} (${pass.minutes}\u00a0min)`);
        passing.append(el('span', '', `Passes without asking: ${names.join(', ')}.`));
        // One button ends all of them, and says so.
        const forget = el('button', 'link forget', session.passes.length > 1 ? 'Ask about them again' : 'Ask about it again');
        forget.addEventListener('click', () => void request({ type: 'forgetAllowed', session: session.id }));
        passing.append(forget);
        row.append(passing);
      }
      box.append(row);
    }
  });

  const here = currentTab?.origin ?? null;
  // A site on the user's list of blocked sites is not offered: the server would refuse everything on it.
  const hostHere = hostOf(here);
  const entryHere = blockedBy(hostHere, s.blocked.sites);
  const blockedHere = s.blocked.everything || entryHere !== null;
  // A settings file that cannot be read is said once, above the sessions: nothing is offered below.
  $('blockedAll').hidden = !s.blocked.everything;
  // The host as the list has it, and the entry that blocks it where that is a domain above it.
  const whyBlocked = entryHere === null ? ''
      : `${entryHere === hostHere ? hostHere : `${hostHere} is blocked: ${entryHere}`} is on your list of blocked sites. No agent can work in this tab. `
        + "To change the list, press Edit in the TabGoblin server's window.";
  const sessionHere = s.sessions.find((x) => x.tabId === currentTab?.id);
  const authorizedHere = !!sessionHere && !sessionHere.suspended && !!here && sessionHere.origins.includes(here);
  $('authorizeBox').hidden = authorizedHere || s.blocked.everything;

  // A suspended session on this tab can be taken up again here, with this site added if it is new.
  const resumable = !!sessionHere && sessionHere.suspended && !!here;
  $('resumeBox').hidden = !resumable || s.blocked.everything;
  if (resumable && sessionHere && here) {
    const known = sessionHere.origins.includes(here);
    // On a blocked site there is nothing to press: the box says why.
    $('resume').hidden = !known || blockedHere;
    $('addOrigin').hidden = known || blockedHere;
    $('resumeBox').classList.toggle('blocked', blockedHere);
    $('resume').textContent = `Resume ${sessionHere.id} on this tab`;
    $('addOrigin').textContent = `Add ${displayOrigin(here)} to ${sessionHere.id}`;
    $('resumeHint').textContent = blockedHere ? whyBlocked : known
      ? `Session ${sessionHere.id} was suspended when this tab changed site. It is on one of the session's sites now.`
      : `Session ${sessionHere.id} is suspended: this tab is on a site that is not part of it.`;
  }
  if (authorizedHere || s.blocked.everything) return;
  const button = $<HTMLButtonElement>('authorize');
  button.disabled = !here;
  // On a blocked site the choices and the button are not shown: none of them could do anything.
  button.hidden = blockedHere;
  $('authorizeChoices').hidden = blockedHere;
  $('authorizeBox').classList.toggle('blocked', blockedHere);
  $('authorizeHint').textContent = !here
    ? 'This tab cannot be authorized (only http and https websites).'
    : blockedHere ? whyBlocked : 'Let an agent work in this tab, on this site only.';
  button.textContent = here ? `Authorize ${displayOrigin(here)}` : 'Authorize';

  // With one agent connected it gets the tab; with several the user chooses.
  const agent = $<HTMLSelectElement>('newAgent');
  agent.hidden = s.clients.length < 2 || blockedHere;
  rebuild('newAgent', [s.clients, s.limits.strict], () => {
    agent.replaceChildren();
    // Under the strict profile a tab is for one named agent: "Any agent" is not offered.
    if (!s.limits.strict) {
      const any = el('option', '', 'Any agent');
      any.value = '';
      agent.append(any);
    }
    for (const client of s.clients) {
      const option = el('option', '', agentLabel(client, s.clients));
      option.value = client.id;
      agent.append(option);
    }
    agent.value = s.clients.length === 1 || (s.limits.strict && s.clients.length) ? s.clients[0].id : '';
  });
  // An agent asked for a tab on this very site: its request is offered here, where the click that gives it is made.
  // One that asked for another site is named beside this tab's, and its agent and level are not chosen (offeredHere).
  const { offered: wanted, elsewhere } = offeredHere(s.requests, s.clients.map((c) => c.id), here);
  rebuild('offered', wanted?.id ?? '', () => {
    if (!wanted) return;
    $<HTMLSelectElement>('newAccess').value = wanted.level;
    agent.value = wanted.clientId;
  });
  if (wanted && !blockedHere) {
    $('authorizeHint').textContent = `${agentLabel({ name: wanted.clientName, id: wanted.clientId }, s.clients)} asked for ${LEVELS[wanted.level]} access to this site.`
      + ' Authorize gives it as chosen below; change the choices first if you want less.';
  } else if (elsewhere.length && here && !blockedHere) {
    const one = elsewhere.length === 1 ? elsewhere[0] : null;
    $('authorizeHint').textContent = (one
      ? `${agentLabel({ name: one.clientName, id: one.clientId }, s.clients)} asked for ${LEVELS[one.level]} access to ${displayOrigin(one.origin)}.`
      : 'Agents asked for other sites, listed above.')
      + ` This tab is on ${displayOrigin(here)}, another site: the agent and the level asked for are not chosen here. Authorize it only if it is the site you mean.`;
  }

}

function renderActivity(s: State): void {
  rebuild('activity', s.activity, () => {
    const list = $('activity');
    list.replaceChildren();
    // Current operations first, then the most recent finished ones.
    const entries = [...s.activity].sort((a, b) => Number(b.status === 'running') - Number(a.status === 'running') || b.id - a.id);
    if (!entries.length) list.append(el('li', 'info', 'No activity yet'));
    for (const entry of entries) {
      const li = el('li', entry.status);
      li.append(el('span', 'mark', MARKS[entry.status]));
      if (entry.session) li.append(el('span', 'sid', entry.session));
      li.append(el('span', '', entry.label));
      if (entry.note) li.append(el('span', 'note', `(${entry.note})`));
      list.append(li);
    }
  });
}

/** What a folded panel says in its one line. Text and marks only, built from what the panel shows unfolded. */
function summaryOf(panel: string, s: State): Node[] {
  const text = (value: string): HTMLElement => el('span', 'text', value);
  if (panel === 'sessions') {
    const summary = sessionsSummary(s.sessions, currentTab?.id, !$('authorizeBox').hidden);
    return summary.state ? [text(summary.text), el('span', 'chip state', summary.state)] : [text(summary.text)];
  }
  if (panel === 'activity') {
    // The entry the list shows first: what runs now, or else what happened last.
    const [first] = [...s.activity].sort((a, b) => Number(b.status === 'running') - Number(a.status === 'running') || b.id - a.id);
    if (!first) return [text('No activity yet')];
    const parts: Node[] = [el('span', `mark ${first.status}`, MARKS[first.status])];
    if (first.session) parts.push(el('span', 'sid', first.session));
    parts.push(text(first.note ? `${first.label} (${first.note})` : first.label));
    return parts;
  }
  if (panel === 'agents') return [text(agentsSummary(s.clients.map((client) => agentLabel(client, s.clients)), s.blockedClients.length))];
  if (panel === 'settings') return [text(settingsSummary(ASKS.find(([mode]) => mode === s.ask)?.[1] ?? '', s.indicator))];
  return [];
}

/** Folds the panels the user folded, and gives each of those its one line. */
function renderPanels(s: State): void {
  for (const panel of document.querySelectorAll<HTMLElement>('.panel')) {
    const name = panel.dataset.panel ?? '';
    const folded = s.folded.includes(name);
    panel.classList.toggle('folded', folded);
    panel.querySelector('.fold')?.setAttribute('aria-expanded', String(!folded));
    const summary = panel.querySelector<HTMLElement>('.summary');
    if (!summary) continue;
    summary.hidden = !folded;
    const parts = folded ? summaryOf(name, s) : [];
    // Written anew only when it says something else, like the lists.
    rebuild(`summary:${name}`, parts.map((part) => (part as HTMLElement).outerHTML), () => summary.replaceChildren(...parts));
  }
}

/**
 * A prompt that has only just appeared takes no answer. It comes up by itself and takes the
 * keyboard from the page: a key or a click that was on its way elsewhere must not become consent.
 */
const ANSWER_DELAY_MS = 700;
/** The request the prompt is showing, so that the pause is taken once for each. */
let promptShown: string | null = null;

/** How many questions are in their first moment right now: while one is, the rest of the popup takes nothing. */
let holding = 0;

/**
 * For the first moment of a question nothing else in the popup takes a key or a click. With the
 * answers held, Tab would go on to the next control, and Enter there would fold a panel or press
 * a button. Each question has its own moment; the popup is free again when the last has passed.
 */
function holdTheRest(): void {
  const rest = (): HTMLElement[] => [...document.querySelectorAll<HTMLElement>('main > :not(#confirm), footer')];
  holding++;
  for (const part of rest()) part.inert = true;
  setTimeout(() => {
    holding--;
    if (holding === 0) for (const part of rest()) part.inert = false;
  }, ANSWER_DELAY_MS);
}

function holdAnswers(id: string): void {
  promptShown = id;
  const answers = [$<HTMLButtonElement>('deny'), $<HTMLButtonElement>('allow')];
  for (const button of answers) button.disabled = true;
  holdTheRest();
  // The keyboard goes to the prompt as a whole, which announces it. No key does anything there,
  // and the first stop for Tab from it is Deny.
  $('confirm').focus();
  setTimeout(() => {
    if (promptShown === id) for (const button of answers) button.disabled = false;
  }, ANSWER_DELAY_MS);
}

/** The requests for access this popup has shown, so that the pause is taken once for each. */
const requestsShown = new Set<string>();

/**
 * A request for access that has only just appeared takes no answer either: the popup comes up
 * by itself for it, as for a submission. Its buttons are held for the same moment, and Deny
 * comes before Allow.
 */
function holdRequest(id: string): void {
  requestsShown.add(id);
  const buttons = (): HTMLButtonElement[] => [...document.querySelectorAll<HTMLButtonElement>(`.request[data-request="${id}"] button`)];
  for (const button of buttons()) button.disabled = true;
  holdTheRest();
  // The rows may have been drawn anew by then: the buttons are looked for again.
  setTimeout(() => { for (const button of buttons()) button.disabled = false; }, ANSWER_DELAY_MS);
}

function render(): void {
  if (!state) return;
  const s = state;
  // Green when connected, red for a fault. A token that a server did not take is neither: it is
  // the user's step, and amber as what waits for the user is.
  $('dot').className = `dot ${s.connection === 'connected' ? 'connected' : s.connection === 'pairing_failed' ? 'wanted' : s.connection === 'version_mismatch' ? 'failed' : ''}`;
  $('connection').textContent = connectionText(s);

  const pairing = $('pairing');
  pairing.hidden = !(showSettings || !s.hasToken || s.connection === 'pairing_failed');
  $<HTMLButtonElement>('forget').hidden = !s.hasToken;

  $('confirm').hidden = !s.pendingConfirm;
  if (s.pendingConfirm) {
    const how = s.pendingConfirm.how;
    const enter = how !== 'click';
    $('confirmTitle').textContent = s.pendingConfirm.highImpact ? 'Allow this high-impact action?'
      : enter ? 'Allow pressing Enter?' : 'Allow this submission?';
    // What deletes, pays or publishes does not look like a routine question.
    $('confirm').classList.toggle('high', s.pendingConfirm.highImpact);
    $('confirmClick').hidden = enter;
    $('confirmEnter').hidden = !enter;
    $('confirmWhy').hidden = !enter;
    $('confirmWhy').textContent = how === 'form' ? 'This submits the form the field belongs to.'
      : how === 'enter' ? 'In a message or comment box, Enter sends what is written.' : '';
    // The name comes from the page: shown as a quotation. What has no name is described in our own words.
    const label = s.pendingConfirm.label;
    $('confirmLabel').textContent = label ? `“${label}”` : enter ? 'a text box without a name' : 'a control without a name';
    $('confirmLabel').classList.toggle('unnamed', !label);
    // Where: the session, and the website it is on, so that the list below need not be searched.
    const where = s.sessions.find((x) => x.id === s.pendingConfirm?.session);
    $('confirmSession').textContent = s.pendingConfirm.session;
    // The site the tab is on now. A session can span several.
    const origin = s.pendingConfirm.origin ?? where?.origin ?? '';
    $('confirmOrigin').textContent = origin ? displayOrigin(origin) : '';
    // Who asks: the agent the session belongs to, told apart from another of the same name.
    $('confirmWho').textContent = where?.clientId ? agentLabel({ name: where.clientName, id: where.clientId }, s.clients) : 'The agent';
    // What it would send, as far as it is known: the beginning of each text. Page text, shown as a quotation.
    const sent = $('confirmSent');
    sent.hidden = s.pendingConfirm.preview.length === 0;
    sent.replaceChildren(...s.pendingConfirm.preview.map((part) => {
      const line = el('div', 'part');
      // For Enter the one field is the text box the question names already.
      if (part.field && !(enter && s.pendingConfirm?.preview.length === 1)) line.append(el('span', 'field', part.field));
      line.append(el('span', 'text', `“${part.text}”`));
      return line;
    }));
    // What an Allow would reach. Empty when it is for this once: the prompt is described by this line too.
    const lasts = s.pendingConfirm.lasts;
    $('confirmLasts').hidden = lasts === null;
    $('confirmLasts').textContent = lasts === null ? '' : `Automatic is on: after Allow, this passes without asking for ${lasts} minutes.`;
    // Why this one always asks.
    $('confirmImpact').hidden = !s.pendingConfirm.word;
    $('confirmImpact').textContent = s.pendingConfirm.word ? `Always asked about: its name says “${s.pendingConfirm.word}”.` : '';
    if (promptShown !== s.pendingConfirm.id) holdAnswers(s.pendingConfirm.id);
  } else {
    promptShown = null;
  }

  renderAgents(s);
  renderSessions(s);
  renderActivity(s);
  $<HTMLSelectElement>('askMode').value = s.ask;
  const own = s.sessions.some((x) => x.ask !== s.ask);
  $('askHint').textContent = `${ASK_HINTS[s.ask]}${own ? ' Some sessions are set differently; choosing here sets them all.' : ''}`;
  $<HTMLInputElement>('indicator').checked = s.indicator;
  renderPanels(s);
}

// The heading of a panel folds it to one line and unfolds it again. The worker keeps the choice.
for (const panel of document.querySelectorAll<HTMLElement>('.panel')) {
  panel.querySelector('.fold')?.addEventListener('click', () => {
    void request({ type: 'setFolded', panel: panel.dataset.panel, value: !panel.classList.contains('folded') });
  });
}

$('pair').addEventListener('click', () => {
  showSettings = false;
  void request({ type: 'pair', token: $<HTMLInputElement>('token').value })
    .then(() => { $<HTMLInputElement>('token').value = ''; });
});
$('forget').addEventListener('click', () => void request({ type: 'forget' }));
$('authorize').addEventListener('click', () => {
  if (!currentTab) return;
  void request({
    type: 'authorize',
    tabId: currentTab.id,
    mode: $<HTMLSelectElement>('newAccess').value,
    clientId: $<HTMLSelectElement>('newAgent').value || null,
    minutes: Number($<HTMLSelectElement>('newExpiry').value) || null,
    workspace: $<HTMLInputElement>('newWorkspace').value,
  });
});
const sessionOfThisTab = (): string | undefined => state?.sessions.find((x) => x.tabId === currentTab?.id)?.id;
$('resume').addEventListener('click', () => void request({ type: 'resumeSession', session: sessionOfThisTab(), tabId: currentTab?.id }));
$('addOrigin').addEventListener('click', () => void request({ type: 'addOrigin', session: sessionOfThisTab(), tabId: currentTab?.id }));
$('askMode').addEventListener('change', () => void request({ type: 'setAsk', value: $<HTMLSelectElement>('askMode').value }));
$('indicator').addEventListener('change', () => void request({ type: 'setIndicator', value: $<HTMLInputElement>('indicator').checked }));
$('clearActivity').addEventListener('click', () => void request({ type: 'clearActivity' }));
$('allow').addEventListener('click', () => void request({ type: 'confirm', id: state?.pendingConfirm?.id, allow: true }));
$('deny').addEventListener('click', () => void request({ type: 'confirm', id: state?.pendingConfirm?.id, allow: false }));
$('settings').addEventListener('click', () => {
  showSettings = !showSettings;
  render();
});

void findCurrentTab().then(() => request({ type: 'getState' }));
setInterval(() => void findCurrentTab().then(() => request({ type: 'getState' })), 700);
