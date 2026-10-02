# Jarvis laptop agent

Lets the phone drive this machine: open things in VS Code, run tasks, put a
prompt to Claude Code, check git.

Standard library only — nothing to install.

## Setup

1. Copy the example config and edit it:

   ```bash
   cp agent.config.example.json agent.config.json
   ```

   - `token` — make up a long random string. The agent refuses to start
     with the placeholder, because without a real one anything that can
     reach the port can run commands on this machine.
   - `roots` — the folders the phone is allowed to touch. Paths outside
     these are refused, `..` included.
   - `tasks` — the named things you can ask for out loud. This allowlist
     *is* the security model: there is no "run any shell command" endpoint.

2. Start it:

   ```bash
   python mobile/laptop-agent/agent.py
   ```

3. Find this machine's LAN address (`ipconfig` on Windows, look for IPv4
   under your Wi-Fi adapter), then put it and the token into the phone's
   `mobile/local.properties`:

   ```
   laptop.agent.url=http://192.168.1.14:8765
   laptop.agent.token=<the same token>
   ```

4. Rebuild the app. Leaving either value blank disables the laptop actions
   entirely.

## Try it

Say to the phone:

- "hey jarvis, check git status on my laptop"
- "hey jarvis, run the tests on my laptop"
- "hey jarvis, open the jarvis project in vs code"
- "hey jarvis, ask claude code to explain the unlock flow"

Long output is summarised before it's read aloud, because a build log
recited line by line is no use to anybody.

## Scope, and why

**Named operations only.** There is deliberately no endpoint that takes a
shell string. Adding one would be less code and would also hand a shell to
anything on the network, including a misplanned command from an LLM —
which this project has already seen happen.

**No shell interpretation.** Every subprocess gets an argument list, so a
filename containing `; rm -rf ~` is an odd filename, not a second command.

**Paths are resolved before they're checked**, so `../..` is collapsed
first and can't escape the configured roots.

**The token is compared with `compare_digest`.** A plain `==` returns
sooner the earlier it finds a wrong character, which leaks the token a
character at a time to anyone willing to measure the reply time.

## Claude Code: CLI or the extension?

This uses the **CLI in print mode** (`claude -p "<prompt>"`) — a prompt in,
an answer out, then it exits. That's the right shape for something a phone
talks to.

The **VS Code extension is a GUI panel**. It has no remote API: you can
*launch* it, but you can't hold a conversation with it from outside or read
its replies back. To trigger it remotely at all you'd have to write a small
VS Code extension of your own that runs a local server and calls
`vscode.commands.executeCommand(...)` — that does unlock every command in
the editor, including other extensions', and is the proper route if you
ever want deeper editor control than the `code` CLI gives.

Driving the interactive TUI over a socket is the option worth avoiding: it
means emulating a terminal — cursor moves, redraws, ANSI escapes — for no
benefit over print mode.

## Away from home

The agent binds to all interfaces so the phone can reach it on the LAN.
That also means anything on the network can knock, so run it on a network
you trust.

When you want this working on mobile data, nothing here changes: the phone
side only knows "POST to a URL". Put the laptop on Tailscale, or run
`cloudflared`, and point `laptop.agent.url` at the new address. NAT
traversal is the laptop's problem, not the app's.
