# Architecture

TabGoblin is a browser bridge for AI agents. It has two parts that run on the developer's
machine, a local server and a browser extension for Chrome, and an agent reaches them through
one interface, the command line (CLI): each tool is a command. One rule shapes all of it: **the
agent understands websites; TabGoblin provides generic browser operations and enforces what the
user allowed.** There is no website-specific code, selector, parser or workflow in either part.

This page describes the components, the command line and the core behind it, how the parts
connect and authenticate, how a tab is authorized,
how an operation runs, how a submission is approved, and where the trust boundaries are. The
rules themselves, with where each is enforced and where it stops, are in the
[security model](security-model.md).

## Components

![The components: a coding agent runs a command; the command's process, one for each command, reads it with the CLI and passes it through its link, which finds or starts the server, over a WebSocket on the server's one port, path /link, to the link endpoint of the one TabGoblin server; the endpoint checks the proofs and hands the command to the command adapter, which is built from the one set of tool definitions and leads into the service and the one WebSocket endpoint, which carries every agent on one connection to the extension; in Chrome the extension's worker takes the user's decisions from the popup and has the content script carry out one operation in the authorized tab.](assets/diagrams/components.svg)

| Component | Responsibility | Does not |
|---|---|---|
| Coding agent | Understand the website, plan, decide which tool to call | Touch the browser except through the tools |
| CLI (`Cli.java`) | The interface: read one command line against the tools' own definitions, send it as one tool call, print the answer as JSON with an exit code | Define a tool, decide what is allowed, or keep anything between commands |
| Link (`Link.java`) | The command's way to the server: find the one server on its ports or start it; prove the pairing token and the agent's key; pass the call and the answer | Read or change a message; send one twice; start the server again after a loss |
| Server (`Hub`, `Agent`, `Commands`, `BrowserService`, `ExtensionServer`) | Serve every agent: keep it between its commands, validate arguments, apply the settings file's policy, bind calls to sessions, time out, cancel, remember submission ids, log | Know any website; hold page content; tell one agent about another |
| Extension worker (`background.ts`, rules in `policy.ts`) | Hold the sessions; check every command against what the user allowed; drive navigation and submissions; keep the activity list | Trust the page; run code supplied by an agent |
| Content script (`content.ts`) | Read the rendered page into allowlisted text; perform one fixed operation per request | Keep anything; talk to anyone but the worker |
| Popup | Show state; take the user's decisions: pair, authorize, set a level, approve, pause, revoke | Decide anything itself |

## Trust boundaries

| Boundary | What crosses it | What protects it |
|---|---|---|
| Agent → server | Tool calls and results (text, and a JPEG for a screenshot), one command each | The command's link proves the pairing token and the key of the agent it names |
| Server → extension | One command per call; results; the policy | Loopback only; the extension's origin; mutual proof of the pairing token; protocol version |
| Extension → page | Fixed operations on a document of an authorized origin | Chrome's `activeTab` grant; the extension's own checks before each step |
| Page → agent | Allowlisted text of the rendered page, marked as untrusted | No scripts, hidden content or password values; redaction by shape |
| User → extension | Every grant and approval | Given in the popup only, which a page cannot reach |

**Local:** the agent's program, the command's process, the server, Chrome with the extension,
and the files in the home folder. TabGoblin opens no connection other than between these, on `127.0.0.1`.

**External:** the web application, which the tab talks to with the user's own session, exactly
as when the user browses; and the agent's model provider, which receives whatever the agent
puts into its prompts, including what it read through TabGoblin. TabGoblin controls neither.

## The command line

An agent runs each tool as a command in its terminal ([CLI guide](cli.md)), and that is the only
way in: no MCP is spoken anywhere, and `SeparationTest` holds that no source of the server
imports an MCP library and that the build carries none. The command line is a thin adapter over
the core: it defines no tool and decides nothing. The tools are defined once (`tools.json`, read
by `ToolDefs`), and the commands and their arguments are read from that definition. A command
reaches the server through a link and its proofs, and then speaks three messages of its own
(`call`, `cancel`, `result`), which the server runs through `BrowserService` (`Commands`). What a
command may do is decided in `BrowserService` and in the extension, and nowhere in the command
line.

How a command comes and goes:

| | |
|---|---|
| Process | One for each command; it ends with its answer |
| The proofs | Given at every command: the pairing token, and the key of the agent it names |
| The agent's name (`--agent`) | Required: it is what makes many commands one agent |
| The agent between commands | Kept by the server, with its sessions, for ten minutes after its last command (`TABGOBLIN_COMMAND_IDLE_SECONDS`) |
| Two commands of one key at once | Are the one agent |
| An answer | One JSON object on standard output and an exit code, with the error's code as a field of the result ([CLI guide](cli.md#output-errors-and-exit-codes)) |
| While a call runs | No progress is reported |
| Cancelling | Ending the process sends `cancel`: the command is stopped in the browser and says `CANCELLED` |
| No server to be had | The command ends with `NO_SERVER`; nothing was sent |
| The server is lost during a call | `CONNECTION_LOST`, outcome unknown; that command starts no server and sends nothing again |

Sessions, permissions and approvals are the extension's, bound to the agent's id
([below](#agent-connection-and-authentication)).

## Vocabulary

| Term | Meaning |
|---|---|
| TabGoblin | The browser bridge: the server, the extension and the command line together |
| Command line (CLI) | How an agent reaches TabGoblin: one command for each tool call |
| Browser extension | TabGoblin in Chrome: where the user's decisions are held and where every operation is carried out |
| Agent | One identity that uses the tools: the commands that are run under one name (`--agent`) |
| Session | One authorized tab, bound to one agent: `s1`, `s2`, … |
| Origin | Scheme, host and port, such as `https://app.example.com`. A session covers the origins the user gave it |
| Access level | Read, Explore, or Read / Write ([developer guide](developer-guide.md#access-levels)) |
| Ref | The number of an element in a snapshot, such as `[12]`. Tools act on refs |
| Suspended | The tab left the session's origins. Nothing is readable until the user resumes it on that tab |
| Policy | Restrictions from the local settings file that apply to every agent |

## Processes and ports

There is one server for all agents, and it has one port. Each command is a process of its own,
which reaches the server through a *link*, a short local connection on which it first proves
itself.

**A command's process.** An agent runs a tool as a command in its terminal ([CLI guide](cli.md)).
The command's process connects to the one server on `127.0.0.1`, proves the token and its
agent's key, sends one tool call as a `call` message, prints the answer and ends. If no server is
listening, it starts one as an independent process, which then also serves the commands that
come later, of that agent and of others. The server does not let an agent go with its command:
it keeps the agent, with its sessions as the extension reports them, its submission ids and the
user's answers to it, until no command has come for ten minutes, so that its next command finds
what the last one left.

**One port.** The server listens on one port, 47821 by default. The extension opens
one WebSocket connection to it, on the path `/`, and pairs once; every agent of the server
travels inside that connection, told apart by its id: the server names its agents to the
extension, a command names its agent, and an event or an answer names the agent it is for. The
commands' processes connect to the same port, as WebSocket clients on the path `/link`, and the
link's messages travel as text frames on that connection. A connection on `/link` carries no
`Origin`; one on `/` must carry the extension's. Inside the server each agent has its own id,
its own sessions and its own tools, and nothing else of its own.

That there is one server for a machine is what the operating system enforces: a second server
process finds the port taken and ends, and the commands connect to the one there is. Where
something listens on the port that is not a TabGoblin server, the link does not take it for one
(the server's greeting and its proof are missing), and the command ends with `NO_SERVER` and the
reason; nothing was sent. No process serves an agent alone in place of the server.

**When the system keeps a port back.** Windows can reserve ranges of ports for its own
networking (Hyper-V, WSL and Docker have it done), and a server then cannot listen on a port of
such a range. The extension cannot be told a port: it finds a server only by trying addresses.
So the server, the links and the extension share a fixed list of ports, far apart: 47821,
37821 and 27821 (`Ports.FIRST` in the server, `PORTS` in `policy.ts`). The server takes the
first that the system gives out; a link looks for the server on each in turn before it starts
one; the extension tries each while no server is connected, and stays on the one it is paired
with. The extension has no port setting: it looks at these three and at no other, and the popup
asks for the token alone. An agent whose server is on the second or the third is told so in its
status (`Ports.note`), with nothing for the user to set. Where the system keeps all three back,
no server can be had, and a command's `NO_SERVER` answer says so and how to list the ranges that
are kept back (`Agent.noPort`). `--port` names another port, for a
server the browser is not to pair with: a second server beside the one, as the end-to-end suite
runs its own and a developer opens the window on one ([runbook](agents/runbook.md#look-at-the-servers-panel));
a command reaches such a server only with the same `--port`, and an agent of it is told
in its status that the extension does not look there. The suite tells its extension the port by
writing it into the extension's storage, which no popup does.

Both kinds of connection are on `127.0.0.1` only. Agents share the process and nothing else: no
tool tells one agent anything about another.

## Agent connection and authentication

```mermaid
sequenceDiagram
  participant A as Coding agent
  participant L as CLI process
  participant S as TabGoblin server
  A->>L: runs a command (--agent name)
  L->>S: WebSocket to the server's port on 127.0.0.1, path /link, or starts the server if none runs
  S->>L: hello { nonce, link version }
  L->>S: attach { nonce, proof of the pairing token, agent, agentProof }
  break wrong token proof, another link version, server stopping, key not proven, or the key still taken in by another command
    S--xL: refused { reason }, and the socket is closed
    L-->>A: NO_SERVER or AGENT_IN_USE, nothing was sent
  end
  S->>S: the agent of that key, kept from its last command or made now
  S->>L: attached { proof of the pairing token }
  break the server's proof is wrong
    L--xS: closes: not a TabGoblin server
    L-->>A: NO_SERVER, nothing was sent
  end
  Note over A,S: The command's own messages now pass: call, then cancel or result
```

The extension connects to the server's one port, and pairs with the server once, for all its agents:

```mermaid
sequenceDiagram
  participant E as TabGoblin extension
  participant S as TabGoblin server
  E->>S: WebSocket handshake on the server's port, path /
  break Origin is not the extension's, the port is locked after failed pairings, or switched off in the server's window
    S--xE: handshake refused
  end
  S->>E: challenge { nonce, version: 1 }
  break another protocol version
    E--xS: closes (4406)
  end
  E->>S: auth { nonce, proof of the pairing token, version: 1 }
  break wrong proof or version
    S--xE: closes (4401 or 4406)
  end
  S->>E: auth_ok { proof of the pairing token, version: 1, agents: [{ id, name }, …] }
  break the server's proof is wrong
    E--xS: closes (4401)
  end
  E->>S: agents_refused: those of its agents the user disconnected
  E->>S: event sessions, for each agent: those that belong to its id
  S->>E: policy: blocked sites and the settings' limits
  S->>E: agents, whenever one comes, goes or is named
  loop every 20 seconds
    E->>S: ping, after two unanswered the server counts as gone
  end
```

Two secrets are involved, both files in the user's home folder:

- **The pairing token** links the browser with the server. The server and the extension each
  prove knowledge of it with HMAC-SHA256 over nonces of both sides; the token itself is never
  sent. The link proves the same token to the server, with a different prefix in the proof, so
  a proof made for one purpose is not valid for another.
- **An agent's key** says which agent a command speaks for. Every command names its agent with
  `--agent <name>` (or `TABGOBLIN_AGENT`), and the key file of that name is created at its first
  command. The link proves the key in the same message as the token, and the server gives the
  agent the id that follows from the key (`a-` and twelve hexadecimal digits). The extension
  never holds the key; it learns the id in the server's proven answer and binds sessions to it.

The commands of one key are processes of one agent, not agents of their own: each proves the key
anew, and all of one key are served as the one agent that key has, also when several run at
once. When two first commands of a key come together, the second waits for the first to take
the key in; one still waiting after two seconds is refused (`AGENT_IN_USE`) and sends nothing. A
command whose key could not be read or made is an agent for that one command, with an id of its
own (`c-` and eight hexadecimal digits), and no tab stays with it. A name the user revoked
(`--revoke-agent`) has no key to prove: its commands are answered `AGENT_REVOKED`.

Failure handling: a server of another protocol version is refused (close code 4406); ten
failed pairings lock the port for a minute; ten wrong link proofs in a minute and the server
accepts no link for the rest of it; a rotated token ends the pairing before its next command.
An agent the user disconnected in the popup stays an agent of the server: the extension tells
the server which agents it refuses (`agents_refused`), runs no command of theirs, and the server
tells each such agent that it has no browser until the user allows it again. The extension sends a heartbeat every 20 seconds, and a server that leaves two in a
row unanswered is treated as gone. The messages and close codes are in the
[protocol reference](development.md#protocol-reference).

## Browser session authorization

```mermaid
sequenceDiagram
  actor U as User
  participant C as Chrome
  participant P as Popup
  participant B as Extension worker
  participant S as TabGoblin server
  U->>C: clicks the TabGoblin icon on a tab
  C->>B: activeTab grant for this tab and its current origin
  U->>P: chooses access level, duration and agent, presses Authorize
  P->>B: authorize
  break not a website, a blocked site, a level above the policy's, no named agent under the strict profile, or that agent gone
    B-->>P: refused with the reason, no session
  end
  B->>B: create the session (tab, origin, level, owner, expiry), replacing any the tab had
  B->>S: event sessions: the agent's sessions
  Note over B,S: The agent's status now lists the session
```

A session exists only through this path. No tool creates one, raises its level or adds a site
to it. An agent can *ask* for a higher level or for a tab on a site, also before it has any session
(`browser_request_access`); the request is shown in the popup and grants nothing by itself.

| Session field | Meaning |
|---|---|
| `sessionId` | `s1`, `s2`, …: the handle agents use |
| `clientId`, `clientName` | The owning agent's id and display name; empty until claimed, for a tab authorized for *Any agent* |
| `tabId` | The tab |
| `origins` | Every origin the user authorized for it |
| `mode` | `read`, `explore` or `write` |
| `documentId`, `generation` | The current document and its snapshot count |
| `paused`, `suspended`, `expiresAt` | Lifecycle |
| `workspace` | An optional name the user files the tab under. It groups tabs in the popup and grants nothing |

**Ownership.** A session belongs to the agent chosen at authorization, or to the first agent
that uses an unclaimed one. Every command is checked against the owner's id, and a session
never passes to another id (`canUse` in `policy.ts`). An agent with a key has the same id at
every command and after a restart of the server, so its sessions are its own again; the
extension tells the server its sessions when it pairs. A server cannot claim a session.

## Permission enforcement

Checks happen in four places, each independent of the others:

| Where | When | What |
|---|---|---|
| Server (`BrowserService.refuseIfBlocked`) | Before a command is sent | Arguments are valid; the agent is not revoked; the session's sites and the address to go to are not blocked and are within the policy; the policy allows the access level and screenshots |
| Extension worker (`gate` and `recheck` in `background.ts`, rules in `policy.ts`) | When a command arrives, and again before each step that touches the page | The session exists and belongs to this agent; it is not paused, suspended or expired; the tab is on one of its origins at that moment; the access level covers the action; the site is not blocked; the policy allows it |
| Content script (`content.ts`) | Before each operation | Its document's origin is one of the session's |
| Chrome | Always | The `activeTab` grant covers only the tab the user clicked on, and ends when that tab changes origin |

Every rule that decides whether something is allowed is a pure function in `policy.ts`, tested
without a browser. An unknown tab address, a message that cannot be parsed and a missing owner
all mean no.

## A command, end to end

```mermaid
sequenceDiagram
  participant A as Coding agent
  participant S as TabGoblin server
  participant B as Extension worker
  participant P as Content script
  A->>S: click { session: "s1", ref: 12 }, one command
  S->>S: agent revoked? arguments valid? site blocked? within the policy?
  break a check fails
    S-->>A: its error code, nothing was sent
  end
  S->>B: command { id, agent, action: "click", session, params, deadline }, on the one connection, in the session's turn
  B->>B: id seen before? rate limit? deadline passed?
  B->>B: gate: owner, expiry, pause, suspension, tab origin, access level, settings
  break a check fails
    B-->>S: its error code, nothing was done
    S-->>A: the error code
  end
  B->>P: describe ref 12
  P-->>B: link / expander / submits a form / label
  B->>B: checkClick: may this level click this?
  B->>B: cancelled? recheck the session
  break a check fails
    B-->>S: its error code, nothing was clicked
    S-->>A: the error code
  end
  B->>P: click ref 12
  P-->>B: dispatched
  B->>B: settle: new document? route change? left the site? new tab?
  B-->>S: { id, success, result, timing, session }
  S-->>A: result as text, inside one JSON object
```

The server sends one command per session at a time, and the extension queues per tab as well,
at most twenty. Different sessions run in parallel. **Nothing is retried, anywhere:** a
command is sent once, a timed-out command is cancelled so that it cannot run later, and an
unknown outcome is reported as unknown.

### Reading a page

The content script walks what is rendered, in document order, and emits allowlisted
information only: roles, names, a few states and visible text. Scripts, styles, hidden inputs
and hidden content are not visited. Frames of the same origin are read as part of the page;
frames of another origin are reported as blocked.

- **Snapshot** (`snapshot.ts`) answers "what is here and what can I act on": an indented
  hierarchy with refs.
- **Extract** (`extract.ts`, `search.ts`) answers "what does it say": structured text with an
  outline, sections, matching lines and regions of one kind.
- **Collect** (`collect.ts`) reads over several scrolls or pages in one call, within limits;
  each step is checked like a command of its own.
- **Completeness** is computed for every result: `COMPLETE`, `PARTIAL`, `TRUNCATED`, `BLOCKED`
  or `UNKNOWN` ([tool reference](tool-reference.md#completeness)).

### Element refs

A snapshot gives listed elements a number. Three properties make refs safe to act on:

1. **Identity.** A ref is tied to one DOM element. The same element keeps its ref across
   snapshots; a replacement gets a new one.
2. **Staleness.** Before acting, the element must still be connected, visible, and carry the
   role and name it had when listed. Otherwise the command fails with `STALE_REF`.
3. **No reuse.** A number is handed out once in a browser run, and every session draws from
   its own block, so a ref from another document or tab resolves to nothing.

### Navigation

| Kind | How | Outcome reported |
|---|---|---|
| URL | The destination is resolved and checked against the session's origins, then `tabs.update` | `new-document`, `same-document`, `no-change`, `timeout`, `needs-user`; `redirected` where the site sent the tab elsewhere |
| Back, forward | In the page, to a specific entry of the Navigation API, which lists only this origin's entries | As above, or `NAVIGATION_BLOCKED` when there is none |
| Reload | `tabs.reload` | `new-document` |
| Click, key | After dispatch the tab is watched until it settles | `none`, `same-document`, `new-document`, `left-origin`, and `openedNewTab` |

The browser's own back button is not used: it skips history entries opened without a user
gesture, which is every page an agent opened, and can leave the site.

## Submission approval and revocation

Anything that sends or changes data is a submission. The agent must declare it; by default the
user approves each one. The user can relax that per session (automatic, or do not ask); it is
mandatory under the strict profile and for a control recognised as high-impact. In the
pictures, each `break` is a refusal: the submission ends there, and nothing after it runs.

```mermaid
sequenceDiagram
  participant A as Coding agent
  participant S as TabGoblin server
  participant B as Extension worker
  participant P as Content script
  actor U as User (popup)
  A->>S: submit { session, ref, fields, expect_text, submission_id }
  S->>S: the checks of every command, submission id handled before?
  break a check fails, or the id was handled before
    S-->>A: the error code, or the recorded outcome, nothing is sent
  end
  S->>B: submit
  Note over A,U: From here a refusal goes back to the agent as its error code, nothing after it runs,<br/>and the server forgets the id, so it may be used again. Every step that touches the page<br/>is preceded by the recheck, which ends it with CANCELLED or the session's code.
  B->>B: gate, as for every command, with Write access
  B->>P: prepare: resolve refs, fingerprint control, form fields and content
  break a ref does not resolve, the level does not cover this control, or the same content went out within two minutes
    B-->>S: its error code (DUPLICATE_SUBMISSION unless repeat), nothing typed
  end
  B->>B: ask the user? Their setting decides, always if strict or high-impact
  opt the user is asked
    break another question is open, or this was declined a moment ago
      B-->>S: CONFIRMATION_PENDING or SUBMIT_DENIED, the user is not asked
    end
    B->>U: prompt: agent, control, website, beginning of the content
    U-->>B: Allow (not within the first 0.7 s), Deny, or no answer within a minute
    break Deny
      B-->>S: SUBMIT_DENIED, nothing typed
    end
    break cancelled, paused, revoked or access lowered while the question was open
      B-->>S: CANCELLED, PAUSED, NOT_AUTHORIZED or WRITE_NOT_AUTHORIZED, nothing typed
    end
    break no answer
      B-->>S: SUBMIT_NOT_CONFIRMED, nothing typed
    end
  end
  B->>P: fingerprint again: same document, same content?
  break changed
    B-->>S: APPROVAL_STALE, nothing typed
  end
  B->>P: fill the fields
  break a field did not keep its text
    B-->>S: FILL_REJECTED, nothing submitted
  end
  B->>P: take a baseline, the form's own validation
  break the form rejects it
    B-->>S: FAILED, nothing dispatched
  end
  break cancelled at the last safe point
    B-->>S: CANCELLED, nothing dispatched
  end
  B->>P: click or press Enter
  B->>P: read the signals until the page settles
  B-->>S: CONFIRMED, FAILED or UNCERTAIN, with the page's evidence
  S-->>A: the verdict (a timeout or a lost connection is recorded as UNCERTAIN, never resent)
```

```mermaid
stateDiagram-v2
  state "Not submitted" as NOT_SUBMITTED
  [*] --> PREPARED: refs resolve, the level covers the control, not a duplicate
  PREPARED --> FILLED: allowed by the user, or not asked under their setting, fields filled
  FILLED --> SUBMITTING: past the last safe point
  SUBMITTING --> VERIFYING: click or Enter dispatched
  VERIFYING --> CONFIRMED: text visible, or the page reacted as if it accepted
  VERIFYING --> FAILED: error alert or field marked invalid
  VERIFYING --> UNCERTAIN: no conclusive signal, cancelled, or the tab left its sites
  SUBMITTING --> UNCERTAIN: the page stopped answering during the click
  FILLED --> FAILED: the form's own validation rejects, nothing sent
  PREPARED --> NOT_SUBMITTED: denied, unanswered, cancelled, access changed, stale, or a field refused its text
  FILLED --> NOT_SUBMITTED: cancelled at the last safe point
  SUBMITTING --> NOT_SUBMITTED: control gone or disabled in the page, or Enter only started a new line
  note right of CONFIRMED
    What the page showed, not what the site's backend stored
  end note
```

- **Replay protection.** The server remembers every `submission_id` and never sends one twice.
  A fingerprint of the content, computed in the page, lets the extension refuse identical
  content within two minutes unless the agent sets `repeat`. A timeout or a lost connection is
  recorded as `UNCERTAIN` and not resent.
- **Verification** compares a baseline taken just before the click with the page afterwards:
  the expected and submitted text outside the fields it was typed into, new alerts and status
  messages, fields marked invalid, cleared fields, and a change of address or document. The
  verdict is a pure function of those signals (`judgeSubmission` in `submit.ts`).
- **Revocation and cancellation.** When the user pauses or revokes a session, lowers its level
  or disconnects its agent, running and queued operations of that session stop at their next
  safe point: any moment before something is dispatched to the page. For a submission the last
  one is immediately before the click. What was dispatched is not undone.

| Trigger | Effect |
|---|---|
| User pauses, revokes or lowers access | Operations of that session stop at their next safe point |
| User disconnects an agent | Its operations are cancelled, a question it put to the user is withdrawn, its sessions end |
| A command's process is ended while it runs (Ctrl+C, a signal, a time limit) | The process sends `cancel` and prints `CANCELLED` with an unknown outcome; the server sends `cancel` to the extension and no answer for that call |
| Server times out waiting | The server sends `cancel`, so the command cannot run later |
| Tab closes or leaves its origins | The session ends or is suspended; its operations stop |

Whatever the trigger, an operation ends the same way:

```mermaid
flowchart TD
  T["A trigger in the table above"] --> M["The extension marks the operations of that session or agent cancelled"]
  M --> Q{"Has the step been dispatched to the page?"}
  Q -- "not yet" --> N["It stops at its next safe point: CANCELLED, nothing further is done"]
  Q -- "already" --> D["That step is not undone, and nothing further is done in the page. A submission past its click is reported as UNCERTAIN"]
```

A call that waits for the user can take a minute and a half. A command reports no progress
meanwhile; it waits for its answer up to two and a half minutes (`Cli.ANSWER_WITHIN_MS`), longer
than any tool's own limit, and then cancels the call and says `TIMEOUT`, outcome unknown.

## Session lifecycle

```mermaid
stateDiagram-v2
  [*] --> Authorized: the user authorizes the tab in the popup
  state Authorized {
    [*] --> Active
    Active --> Paused: Pause, in the popup or the notice in the page
    Paused --> Active: Resume
    --
    state "On its sites" as OnItsSites
    [*] --> OnItsSites
    OnItsSites --> Suspended: the tab leaves its origins
    Suspended --> OnItsSites: the user resumes on that tab, or adds the site
  }
  Authorized --> [*]: revoked, agent disconnected, tab closed, expired, re-authorized, browser closed
```

- **Two states at once.** Pause and suspension are independent of each other: a paused tab that
  leaves its sites is suspended as well, and resumed on that tab it is still paused. A command
  runs only in a session that is active and on its sites; anything else refuses it, and an
  operation that is running stops at its next safe point.
- **Expiry.** The user chooses a duration at authorization. The policy can add a maximum
  lifetime and an idle limit; the extension applies both at the command that finds the session
  expired, and by a periodic check.
- **Suspension.** Chrome withdraws the `activeTab` grant whenever a tab changes origin, and
  only a click on the extension's icon gives it back. After a cross-origin move the extension
  cannot read the tab whatever its own rules say. The session keeps its owner, level and
  history, and needs one click to resume.
- **Persistence.** Sessions live in `chrome.storage.session`: they survive a restart of the
  extension's worker and end when the browser closes. The token, the settings and the ids of
  agents the user disconnected are in `chrome.storage.local`.
- **The worker can stop at any time.** Manifest V3 stops an idle worker. All durable state is
  in storage; while an agent is connected the heartbeat keeps the worker alive; otherwise an
  alarm every 30 seconds, the popup or a tab switch wakes it to look for the server. After a
  restart, operations that were in flight are gone and submissions that had been dispatched
  are marked `UNCERTAIN`.

### How a server ends

An agent does not go with its command's process: when a command ends, only its own conversation
with the server closes. The server lets an agent go when it has had no command for ten minutes
(`TABGOBLIN_COMMAND_IDLE_SECONDS` sets another time), takes it out of its agents and names its
agents to the extension anew, without that one; the extension drops that agent at once, and its
connection to the server stays. Other agents are not touched. An agent for one command only
(one whose key could not be read or made, or a name the user revoked) goes with that command.

The server itself ends when its last agent has gone and none has come for three seconds, or
when the user stops it in its window, on Ctrl+C or on a signal to stop. It ends in order: the
running commands are told that the server stops, each agent's commands are ended so that nothing
new is taken on, then each agent's part of the connection, which tells the extension that the
agent goes instead of leaving it to find the connection gone, and the port is given up last. A
server the user started for its window (`--panel` alone, or the download's program) stays until
it is stopped; one whose window a command brought up (`--panel` with a command, or
`browser_show_panel`) does not.

When the server ends while a command runs, whether the user stopped it or its process was lost,
the command gets no answer: it says [`CONNECTION_LOST`](tool-reference.md#errors), outcome
unknown, and nothing is retried. It does not start the server again; the next command does, as
any command that finds none, and is the same agent there by its key.

A command line that is not understood starts nothing and sends nothing, and its exit code is 2:
a command answers `USAGE` ([CLI guide](cli.md#output-errors-and-exit-codes)), and for the
server's own options the reason and the usage text go to standard error. Options that name no
command and ask nothing of the user, as a configuration that still starts the jar as an MCP
server does, are refused the same way, with the words that TabGoblin has no MCP server to start.

## The notice in the page

While an agent works in a tab, a small bar in the corner of the page says so. It is drawn
inside the web page, in a closed shadow root, so what it is given and what it can do are kept
minimal. The worker sends the page two things (`setNotice` in `background.ts`):

| Sent | When | Carries |
|---|---|---|
| A state | A command starts (`working`); the user is asked about a submission or a higher level in that tab's session, or about a tab on a site for the agent the tab is given to (`asking`); a session is paused or resumed (`paused`, `idle`) | For `working`, the fixed words of the activity list for the running action |
| A line | A command ends | The activity list's words for it, and for a failure the short note of its error code |
| `off` | The session ends or is suspended, a screenshot is about to be taken, or the setting is switched off | Nothing |

Nothing of a page, of entered text, of a control's name, of a site or of an agent goes to the
page this way. The notice has two buttons, and both react only to a click the browser marks as
the user's: **Pause**, which can only restrict, and, while a question waits, **Answer**, which
sends the worker one fixed message. The worker then opens the popup if a question waits for
that tab's session or a request for a site that the tab is told of (`requestShownIn` in `policy.ts`), and
does nothing otherwise. A request for a site is told to every tab of the agent that asks, and to a tab of another
agent, or one for any agent, only where its session has exactly the site asked for: the user may be looking at it
there. No other tab is told of it. The answer is given in the popup. The notice
is taken out of the page before a screenshot and is in no snapshot or extract. How it is drawn
and timed is in [development](development.md#the-notice-in-the-page).

## The server's panel

The server has an optional window (`--panel`), drawn with JavaFX from a plain data model
(`PanelModel.java`) that is built from what the status tool also reads. It shows every agent
with its sessions (site, level and state; no page title or address), where the time of recent
tool calls went, and the last 300 log lines. Its controls stop the server, switch the
connection to the browser off, copy the pairing token to the clipboard, and open the settings
file. It authorizes no tab and changes no access level, and it opens no port: it is a window
of the server's process. It comes up for `--panel`, by itself when the browser has to be paired,
and when an agent asks for it with `browser_show_panel`; closing it only hides it. What a user
does with it is in the [developer guide](developer-guide.md#the-servers-panel), its rules in the
[security model](security-model.md#the-servers-panel), and how it is built in
[development](development.md#the-servers-panel).

## Where things are

```text
java-server/src/main/java/tabgoblin/
  Main.java                entry point, the options, the user's own commands, starting the server
  ToolDefs.java            reads what an agent is told: tools.json and instructions.md in resources
  Cli.java                 the tools as commands of a terminal: one tool call through a link
  Link.java                a command's way to the one server, which it starts if none runs
  Hub.java                 the one server: accepts links on the one port, identifies agents, keeps them
  Commands.java            one command as the server runs it: call, cancel, result
  Agent.java               one agent inside the server: its id, sessions, tools
  BrowserService.java      tool arguments → commands → results, submission ids, policy checks
  BlockedSites.java        the settings file: blocked sites and the security policy (Limits)
  AgentKeys.java           an agent's key file, the id that follows from it, its proof, revoking
  Audit.java               the optional record on disk, one JSON line per command
  ExtensionServer.java     the one localhost endpoint: origin check, pairing, lockout, limits, the links' path
  WebSocketBridge.java     one agent's handle on that endpoint: its sessions, its commands
  ExtensionConnection.java correlation, deadlines, cancellation, per-session ordering, one agent's refusal
  Ports.java               the ports a server may be on where the system keeps one back
  Protocol.java            typed messages, error categories
  BrowserException.java    an error for the agent: a stable code and a message
  Pairing.java             token file, rotation, HMAC proofs
  Lockout.java             failed proofs over a sliding window: the pairing's and the links'
  OwnerOnly.java           makes a file or folder readable by its owner only
  Daemons.java             the server's background threads and timers
  Timings.java             where the time of the last tool calls went
  Log.java                 diagnostics without content; the last lines, kept for the panel
  PanelModel.java          what the server's panel shows at a moment, without a window
  Panel.java               the panel's window (JavaFX)
  Setup.java, Skills.java  --setup and --install-skill
chrome-extension/src/
  background.ts            connections, sessions, gate, navigation, submissions, activity
  policy.ts                every rule, as pure functions
  protocol.ts              typed messages and their validation
  pairing.ts               HMAC proofs for the pairing, the mirror of Pairing.java
  content.ts               fixed set of page operations; holds the notice in the page
  snapshot.ts              rendered-DOM walk, roles, names, refs, hierarchy, completeness
  extract.ts               structured text, outline, sections, matching lines, regions
  search.ts                searching lines: a literal, or a regular expression in bounded time
  collect.ts               what of a further reading is new, after a scroll or on a next page
  redact.ts                what looks like a credential, taken out of text and addresses
  interact.ts              click, hover, fill, type, keys, scroll, wait
  editor.ts                text entry into rich-text and code editors
  submit.ts                baseline and signals around a submission
  notice.ts                the notice in the page
  popup.html / .ts / .css  the user's controls
  panels.ts                which panels of the popup fold, and what a folded one says
```
