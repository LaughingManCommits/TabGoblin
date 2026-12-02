# Architecture

TabGoblin is a browser bridge for AI agents. It has two parts that run on the developer's
machine, a local server and a browser extension for Chrome, and two integration interfaces
through which an agent reaches them: a CLI and MCP. One rule shapes all of it: **the agent
understands websites; TabGoblin provides generic browser operations and enforces what the user
allowed.** There is no website-specific code, selector, parser or workflow in either part.

This page describes the components, the two interfaces and what they share, how the parts
connect and authenticate, how a tab is authorized,
how an operation runs, how a submission is approved, and where the trust boundaries are. The
rules themselves, with where each is enforced and where it stops, are in the
[security model](security-model.md).

## Components

![The components: a coding agent uses the CLI (one process per command) or the MCP link (one process per agent); both connect over a WebSocket on the server's one port, path /link, to the link endpoint of the one TabGoblin server, which checks the proofs and hands a command to the command adapter and an MCP call to the MCP adapter; both adapters are built from one set of tool definitions and lead into one service and one WebSocket endpoint, which carries every agent on one connection to the extension; in Chrome the extension's worker takes the user's decisions from the popup and has the content script carry out one operation in the authorized tab.](assets/diagrams/components.svg)

| Component | Responsibility | Does not |
|---|---|---|
| Coding agent | Understand the website, plan, decide which tool to call | Touch the browser except through the tools |
| CLI (`Cli.java`) | One interface: read one command line against the tools' own definitions, send it as one tool call through a link, print the answer as JSON | Define a tool, decide what is allowed, or keep anything between commands |
| MCP link (`Link.java`) | The other interface: pass an MCP client's messages to the server and the answers back; start the server if none runs; prove the pairing token and the agent's key | Read or change a message; send one twice |
| Server (`Hub`, `Agent`, `McpMain`, `BrowserService`, `ExtensionServer`) | Serve every connected agent: define the tools, validate arguments, apply the settings file's policy, bind calls to sessions, time out, cancel, remember submission ids, log | Know any website; hold page content; tell one agent about another |
| Extension worker (`background.ts`, rules in `policy.ts`) | Hold the sessions; check every command against what the user allowed; drive navigation and submissions; keep the activity list | Trust the page; run code supplied by an agent |
| Content script (`content.ts`) | Read the rendered page into allowlisted text; perform one fixed operation per request | Keep anything; talk to anyone but the worker |
| Popup | Show state; take the user's decisions: pair, authorize, set a level, approve, pause, revoke | Decide anything itself |

## Trust boundaries

| Boundary | What crosses it | What protects it |
|---|---|---|
| Agent → server | Tool calls and results (text, and a JPEG for a screenshot), as CLI commands or over MCP | The link proves the pairing token and, for a named agent, that agent's key. A command goes through the same link, and always names its agent |
| Server → extension | One command per call; results; the policy | Loopback only; the extension's origin; mutual proof of the pairing token; protocol version |
| Extension → page | Fixed operations on a document of an authorized origin | Chrome's `activeTab` grant; the extension's own checks before each step |
| Page → agent | Allowlisted text of the rendered page, marked as untrusted | No scripts, hidden content or password values; redaction by shape |
| User → extension | Every grant and approval | Given in the popup only, which a page cannot reach |

**Local:** the agent's program, the link, the server, Chrome with the extension, and the files
in the home folder. TabGoblin opens no connection other than between these, on `127.0.0.1`.

**External:** the web application, which the tab talks to with the user's own session, exactly
as when the user browses; and the agent's model provider, which receives whatever the agent
puts into its prompts, including what it read through TabGoblin. TabGoblin controls neither.

## Integration interfaces: CLI and MCP

An agent reaches TabGoblin as CLI commands or as MCP tools. Both are thin adapters, side by
side over one core: neither defines a tool or decides what is allowed, and neither runs through
the other. The tools are defined once, in no protocol's terms (`tools.json`, read by `ToolDefs`); the MCP server
builds its tool specifications from that, and the CLI its commands. A CLI command reaches the
server through the same link and the same proofs as an MCP client's process, and then speaks
three messages of its own (`call`, `cancel`, `result`), which the server runs straight through
`BrowserService` (`Commands`); an MCP call goes through the MCP SDK to the same place. From
`BrowserService` on everything is one path. The settings file can turn either interface off
(`interfaces`).

**Shared by both, without exception:**

| | |
|---|---|
| Tools | The same fifteen, from one definition (`tools.json`, read by `ToolDefs`); a CLI command's arguments are the tool's input schema |
| The user's control | A tab is authorized by the user's click in the extension's popup; access levels; approval of submissions, as the user's setting and the policy have it; pause, revoke, disconnect |
| Scope | One tab, exact origins, one agent per session, checked before every command and step |
| Policy | Blocked sites, allowed sites, maximum access level, no screenshots, time limits, the strict profile |
| Authentication | Proof of the pairing token to the server, and of the agent's key; the extension's pairing |
| What leaves the page | The same allowlisted text, redaction and marking as untrusted |
| Reliability rules | Nothing is retried; an unknown outcome is reported as unknown; a submission id is used once |
| Records | The same log lines, activity list and optional audit record |

**Where they differ** is in how a process comes and goes, and in the form of an answer:

| | CLI | MCP |
|---|---|---|
| Process | One for each command; it ends with its answer | One link for each agent, for as long as the agent's program runs |
| When the proofs are given | At every command | When the link connects, and again if the server is started anew |
| The agent's name (`--agent`) | Required: it is the only thing that makes many commands one agent | Optional: without it the agent has an id for that start, and no tab comes back to it |
| The agent between calls | Kept by the server for ten minutes after its last command | There while its link is connected; gone when the program closes it |
| Two processes with one key at once | Are the one agent | The second gets an id of its own |
| A name in use on the other interface | A command is refused (`AGENT_IN_USE`) while an MCP agent holds the name | An MCP agent that connects while the name is kept for the CLI gets an id for that start only |
| The wire to the server | The link's proofs, then `call` and `result` lines of the command line's own; no MCP is spoken or run for a command | The link's proofs, then MCP over the link as over stdio |
| An answer | One JSON object and an exit code, with the error's code as a field of the result | An MCP result: text, an object, an image |
| While a call runs | No progress is reported | Progress, for a client that asked for it |
| Cancelling | Ending the process sends `cancel`: the command is stopped in the browser and says `CANCELLED` | `notifications/cancelled`: stopped in the browser, no answer |
| No server to be had | The command ends with `NO_SERVER`; nothing was sent | The link's process serves its agent alone |
| The server is lost during a call | `CONNECTION_LOST`; that command starts no server | `CONNECTION_LOST`; the link starts the server anew for the calls that follow |
| Turned off by the settings (`interfaces`) | A command says `INTERFACE_NOT_ALLOWED` and sends nothing | The start ends with the reason before any MCP message; a connected agent is answered `INTERFACE_NOT_ALLOWED` by every tool |

None of these differences is a difference in what an agent may do. Sessions, permissions and
approvals are the extension's, bound to the agent's id, and the extension has no rule that
asks by which interface a command came. The CLI is described for its users in the [CLI guide](cli.md).

## Vocabulary

| Term | Meaning |
|---|---|
| TabGoblin | The browser bridge: the server, the extension and the two interfaces together |
| Integration interface | How an agent reaches TabGoblin: the CLI (commands) or MCP (tools). Both carry the same tool calls |
| Browser extension | TabGoblin in Chrome: where the user's decisions are held and where every operation is carried out |
| Agent | One identity that uses the tools: an MCP client, or the CLI commands that are run under one name |
| Session | One authorized tab, bound to one agent: `s1`, `s2`, … |
| Origin | Scheme, host and port, such as `https://app.example.com`. A session covers the origins the user gave it |
| Access level | Read, Explore, or Read / Write ([developer guide](developer-guide.md#access-levels)) |
| Ref | The number of an element in a snapshot, such as `[12]`. Tools act on refs |
| Suspended | The tab left the session's origins. Nothing is readable until the user resumes it on that tab |
| Policy | Restrictions from the local settings file that apply to every agent |

## Processes and ports

There is one server for all agents, whichever interface they use, and it has one port. An
agent's process reaches it through a *link*, a short local connection on which it first proves
itself.

**MCP.** An MCP client starts its server as a child process and talks to it over stdio. So that
all agents share one server, that child is only a link: it connects to the one server on
`127.0.0.1` and passes its agent's messages on, one message a frame. If no server is listening,
the link starts one as an independent process, which then also serves the agents that come
later.

**One port.** The server listens on one port, 47821 by default. The extension opens
one WebSocket connection to it, on the path `/`, and pairs once; every agent of the server
travels inside that connection, told apart by its id: the server names its agents to the
extension, a command names its agent, and an event or an answer names the agent it is for. The
agents' processes connect to the same port, as WebSocket clients on the path `/link`, and the
link's messages travel as text frames on that connection. A connection on `/link` carries no
`Origin`; one on `/` must carry the extension's. Inside the server each agent has its own id,
its own sessions and its own tools, and nothing else of its own.

That there is one server for a machine is what the operating system enforces: a second process
finds the port taken and joins. Where something listens on the port that is not a TabGoblin
server, the link does not take it for one (the server's greeting and its proof are missing), and
the process an agent started serves that agent alone, without a browser, and says why in its
log and in the agent's status (`Agent.noPort`).

**When the system keeps a port back.** Windows can reserve ranges of ports for its own
networking (Hyper-V, WSL and Docker have it done), and a server then cannot listen on a port of
such a range. The extension cannot be told a port: it finds a server only by trying addresses.
So the server, the links and the extension share a fixed list of ports, far apart: 47821,
37821 and 27821 (`Ports.FIRST` in the server, `PORTS` in `policy.ts`). The server takes the
first that the system gives out; a link looks for the server on each in turn before it starts
one; the extension tries each while no server is connected, and stays on the one it is paired
with. The extension has no port setting: it looks at these three and at no other, and the popup
asks for the token alone. An agent whose server is on the second or the third is told so in its
status (`Ports.note`), with nothing for the user to set. `--port` names another port, for a
server the browser is not to pair with: a second server beside the one, as the end-to-end suite
runs its own and a developer opens the window on one ([runbook](agents/runbook.md#look-at-the-servers-panel));
a link or a command reaches such a server only with the same `--port`, and an agent of it is told
in its status that the extension does not look there. The suite tells its extension the port by
writing it into the extension's storage, which no popup does.

Both kinds of connection are on `127.0.0.1` only. Agents share the process and nothing else: no
tool tells one agent anything about another.

**CLI.** An agent runs a tool as a command in its terminal ([CLI guide](cli.md)). Such a
command is a link that lives for one call: it connects to the one server, or starts it, proves
the token and its agent's key, sends one tool call as a `call` message of the command line's own
(no MCP is spoken), prints the answer and ends. There is no second server for it, and from
`BrowserService` on what runs the call is what runs it for an MCP client. The server does not
let such an agent go with each command: it keeps the agent, with its sessions as the extension
reports them, its submission ids and the user's answers to it, until no command has come for ten
minutes, so that its next command finds what the last one left. A command that finds no server
to be had ends with an error; it does not serve its agent alone.

## Agent connection and authentication

```mermaid
sequenceDiagram
  participant A as Coding agent
  participant L as CLI process or MCP link
  participant S as TabGoblin server
  A->>L: starts the process (--agent name)
  L->>S: WebSocket to the server's port on 127.0.0.1, path /link, or starts the server if none runs
  S->>L: hello { nonce, link version }
  L->>S: attach { nonce, proof of the pairing token, agent, agentProof, cli }
  break wrong token proof, another link version, server stopping, interface turned off, key not proven, or a command's key held by an MCP agent
    S--xL: refused { reason }, and the socket is closed
    L-->>A: nothing passes to this server
  end
  S->>S: derive the agent's id from its key
  S->>L: attached { proof of the pairing token }
  break the server's proof is wrong
    L--xS: closes: not a TabGoblin server, nothing passes
  end
  Note over A,S: Tool calls now pass: a CLI command's own messages (call, cancel, result), or an MCP client's calls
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
- **An agent's key** says which agent a link speaks for. A program that names its agent with
  `--agent <name>` gets a key file of its own, created at first use. The link proves the key
  in the same message as the token, and the server gives the agent the id that follows from
  the key (`a-` and twelve hexadecimal digits). The extension never holds the key; it learns
  the id in the server's proven answer and binds sessions to it.

An agent started without `--agent` gets an id for that start only. A key has one agent at a
time: a second process with the same key gets an id of its own. The commands of the command
line are processes of one agent, not agents of their own: each proves the key anew, and all of
one key are served as the one agent that key has, also when several run at once. A command
whose key is held by an agent that stays connected through MCP is refused.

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
to it. An agent can *ask* for a higher level, for another site for a session, or for a tab on a
site, also before it has any session (`browser_request_access`); the request is shown in the
popup and grants nothing by itself. A higher level and another site are given by the user's
answer there; a tab only by their click on it.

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
never passes to another id (`canUse` in `policy.ts`). An agent with a key has the same id after
a restart of its program or of the server, so its sessions are its own again; the extension
tells the server its sessions when it pairs. A server cannot claim a session.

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
  A->>S: click { session: "s1", ref: 12 }, as a CLI command or an MCP call
  S->>S: agent revoked? interface on? arguments valid? site blocked? within the policy?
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
  S-->>A: result as text (CLI: inside one JSON object)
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
| MCP client sends `notifications/cancelled` | The tool call is interrupted; the server sends `cancel` to the extension and no answer for that call |
| A CLI command's process is ended while it runs (Ctrl+C, a signal, a time limit) | The process sends `cancel` and prints `CANCELLED` with an unknown outcome; the server sends `cancel` to the extension and no answer for that call |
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

A call that waits for the user can take a minute and a half. A client that sent a progress
token is told every three seconds that the call is still running.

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

A link ends when its agent's program closes the input, on Ctrl+C or on a signal to stop. The
server then closes that agent's MCP conversation and names its agents to the extension anew,
without that one; the extension drops that agent at once, and its connection to the server
stays. Other agents are not touched.

An agent of the command line does not go with its command's process: the server lets it go
when it has had no command for ten minutes, and takes it out of its agents then. A command that
ends closes only its own conversation.

The server itself ends when its last agent has gone and none has come for three seconds, or
when the user stops it in its window. A server the user started with `--panel` in a terminal
stays until it is stopped; one whose window an agent brought up (`browser_show_panel`) does not.

When the server's process is gone and nobody stopped it, each link that still has its agent
starts the server again or connects to the one another link started. Three things keep that
from sending anything twice: the link itself answers every request its agent was waiting for
(a tool call gets [`CONNECTION_LOST`](tool-reference.md#errors): outcome unknown, nothing
retried); it proves its agent's key to the new server and replays only the agent's opening
message; and a message that had not reached the old server goes to the new one once. When the
user stopped the server, links are told first and do not start it again.

A command line that is not understood starts nothing: the reason and the usage text go to
standard error, and the exit code is 2.

## The notice in the page

While an agent works in a tab, a small bar in the corner of the page says so. It is drawn
inside the web page, in a closed shadow root, so what it is given and what it can do are kept
minimal. The worker sends the page two things (`setNotice` in `background.ts`):

| Sent | When | Carries |
|---|---|---|
| A state | A command starts (`working`); the user is asked about a submission, a higher level or another site in that tab's session, or about a tab on a site for the agent the tab is given to (`asking`); a session is paused or resumed (`paused`, `idle`) | For `working`, the fixed words of the activity list for the running action |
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
  McpMain.java             entry point, the server's options, the MCP tool specifications
  ToolDefs.java            reads what an agent is told: tools.json and instructions.md in resources
  Link.java                the process an agent starts: passes messages to the one server
  Cli.java                 the tools as commands of a terminal: one tool call through a link
  Hub.java                 the one server: accepts links on the one port, identifies agents
  Agent.java               one agent inside the server: its id, sessions, tools
  StdinTap.java            end of input, client-side cancellation
  Progress.java            tells a client that asked for it that a call is still running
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
