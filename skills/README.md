# Skills for agents that use TabGoblin

A skill is a folder with a `SKILL.md` in it: instructions that an agent loads when a task calls
for them. These three tell an agent how to work with TabGoblin's commands
([the command line](../docs/cli.md)): how to get a tab authorized, how to read a long page, how
to act and to submit, and what to do when a command refuses. TabGoblin itself tells every agent
a few lines of this, in `tabgoblin tools --json`; a skill has room for the rest.

There is one for each of three agents. They follow the same open format
([agentskills.io](https://agentskills.io/specification)), and each agent looks for skills in a
place of its own:

| Agent | The skill here | For you, in every project | For one project |
|---|---|---|---|
| Claude Code | `claude-code/tabgoblin/` | `~/.claude/skills/tabgoblin/` | `.claude/skills/tabgoblin/` |
| Codex | `codex/tabgoblin/` | `~/.agents/skills/tabgoblin/` | `.agents/skills/tabgoblin/` |
| GitHub Copilot | `copilot/tabgoblin/` | `~/.copilot/skills/tabgoblin/` | `.github/skills/tabgoblin/` |

`~` is your home folder.

## Install one

The server's jar carries the three skills and puts one in its place for you, in every project:

```sh
java -jar java-server/target/tabgoblin.jar --install-skill claude-code
```

with `claude-code`, `codex` or `copilot`. It says where it put the skill. `--setup` with
the same name does this as its first step, and goes on to print the command the agent runs
([installation guide](../docs/installation.md#set-up-your-agent)). Run again when the skill is
there already, it writes nothing. If a skill of that name is there and is not this one, yours
perhaps, or one of an older version, it is left as it is and the command says so; `--replace`
after the agent's name overwrites it. Files in that folder that the skill does not have are not
touched.

For one project, copy the skill's folder into that project yourself, with its name kept: the
folder has to be called `tabgoblin`, as the skill is. For Claude Code, from the folder you
cloned TabGoblin into:

```sh
mkdir -p <your project>/.claude/skills
cp -r skills/claude-code/tabgoblin <your project>/.claude/skills/
```

Start the agent again if it does not show the skill. Nothing is registered with the agent: it
only has to find the `tabgoblin` command. Each skill speaks of commands
(`tabgoblin snapshot --interactive-only`), the JSON answer, the exit codes, and that every
command names its agent.

## What is the same and what is not

The three say the same about TabGoblin. That part begins at "Start with the status" and is word
for word the same in the three; a test of the server's suite (`SkillsTest`) fails when one of
them drifts from the others, when a skill leaves a command out or names one the server does not
have, when it names an option that no command has, a tool by its `browser_` name or MCP, and when
it names an error code that the [tool reference](../docs/tool-reference.md#errors) does not
know. What differs is each one's head:

- **Claude Code:** that the commands run in its terminal tool, and that Claude Code may ask the
  user to allow one. Its front matter has `when_to_use`, which Claude Code reads beside the
  description.
- **Codex:** how the skill is asked for by name, and `agents/openai.yaml`, where Codex reads how
  to show the skill and that it may use it without being asked.
- **GitHub Copilot:** `argument-hint` in its front matter, which Copilot shows when the skill is
  called as a command.

## What was checked, and what was not

`SkillsTest` holds the three skills to the server's commands, to the tool reference's error
codes and to each other, and checks that `--install-skill` puts each one in its place. The
places and the front-matter fields follow each agent's own documentation. No agent has yet been
observed working with one of these skills.

The skills say what the tools do in fewer words than the [tool reference](../docs/tool-reference.md),
which stays the place where each tool's text is written down. Where the two differ, the tool
reference is right and the skill has to be mended.
