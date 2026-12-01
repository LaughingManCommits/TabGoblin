TabGoblin

A browser bridge for AI agents: it lets the agents on your machine read and operate the Chrome
tabs you authorize, and nothing else of your browser. An agent uses it by running tabgoblin
commands in its terminal.

What is in this folder

  tabgoblin                  (tabgoblin.cmd on Windows) for you: setup, the server's window, the token;
                             for an agent: one tool as a command
  TabGoblin.exe              Windows, to double-click: opens the server's window, and starts the server if none runs
  tabgoblin-token.cmd        Windows, to double-click: shows the pairing token for the extension's popup
  tabgoblin.jar              the server
  app                        Windows: the settings of TabGoblin.exe, which name the jar
  runtime                    the Java the server runs on; nothing has to be installed
  extension                  the Chrome extension, to be loaded unpacked
  docs                       the documentation for this version, to read offline: start with
                             docs/installation.md; README.md beside this file is the overview
  LICENSE                    the licence

Set it up, once

  1. Put this folder where it can stay: your agent is told its place.

  2. In a terminal in this folder, run setup for your agent, which is one of claude-code, codex
     and copilot:

         tabgoblin --setup claude-code

     (On Linux and macOS: ./tabgoblin.) It installs the skill that tells the agent how to use
     the commands, and prints the three things that are left for you, with this folder's own
     paths: the command the agent runs, how to load the extension into Chrome, and how to pair
     the two. Nothing is registered with the agent.

  3. Do those three. Then start your agent anew and ask it for the browser status: from then on
     the popup lists it. Open a website, click the goblin on that tab, choose the agent if the
     popup offers a choice, press Authorize, and ask for the status again.

The CLI

  Any agent that can run a command can use TabGoblin:

         tabgoblin tools                           the commands
         tabgoblin status --agent my-agent         is the browser connected, which tabs are mine

  Each command is one tool, under the rules you set in the popup, and prints one JSON object.

Update

  Unpack a newer download over this folder. Then press the reload arrow on TabGoblin's card at
  chrome://extensions. Nothing has to be set up again: the paths are the same.

More

  tabgoblin --help                          every command
  docs/installation.md, docs/developer-guide.md, docs/cli.md   in this folder, for this version;
  the newest at https://github.com/LaughingManCommits/TabGoblin/blob/main/docs/installation.md
