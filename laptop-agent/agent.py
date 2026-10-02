#!/usr/bin/env python3
"""Jarvis laptop agent — lets the phone drive this machine over the LAN.

Deliberately built out of the standard library alone: no pip install, no
virtualenv, nothing to keep up to date. Run it and it works.

SECURITY, because this is the part that matters. This process executes
commands on your machine on behalf of anything that can reach the port, so:

  * A token is REQUIRED. There is no default and the agent refuses to start
    without one. Compared with compare_digest, not ==, so it can't be
    guessed a character at a time by timing the reply.
  * Only NAMED operations run. There is no "run this shell string" endpoint
    and adding one would undo the rest of this. Tasks are whatever you list
    in the config file, nothing else.
  * Paths are resolved and must sit under a configured root, so
    ../../Windows/System32 doesn't resolve to anything runnable.
  * No shell. Every subprocess gets an argument list, so a path containing
    "; rm -rf" is a silly filename and not a command.

It binds to all interfaces so the phone can reach it, which is the whole
point — but that also means anything on your network can knock. On a home
network with a real token that's a reasonable trade. On a cafe's wifi it is
not: run it on a LAN you trust, or put it behind Tailscale.
"""

import hmac
import json
import os
import threading
import time
import uuid
import shlex
import shutil
import subprocess
import sys
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pairing

CONFIG_PATH = Path(__file__).with_name("agent.config.json")
DEFAULT_PORT = 8765

# A command that hasn't finished by now is either interactive (waiting for
# input that will never come) or wedged. Either way the phone shouldn't be
# left holding the line.
COMMAND_TIMEOUT_S = 180


def load_config():
    if not CONFIG_PATH.exists():
        sys.exit(
            f"No config at {CONFIG_PATH}.\n"
            "Copy agent.config.example.json to agent.config.json and edit it."
        )
    with CONFIG_PATH.open(encoding="utf-8") as f:
        config = json.load(f)

    token = config.get("token", "")
    if not token or token == "CHANGE-ME":
        sys.exit(
            "Set a real 'token' in agent.config.json first.\n"
            "Anything that can reach this port can run commands without one."
        )
    _CONFIG_TOOL_PATHS.update(config.get("tool_paths", {}))
    config["roots"] = [Path(p).expanduser().resolve() for p in config.get("roots", [])]
    if not config["roots"]:
        sys.exit("Set at least one path in 'roots' — the folders the phone may touch.")
    return config


# The places a person names out loud. Without these, "Desktop" is just a
# relative path and lands wherever the first root happens to be — which is
# how "create a folder on my desktop" quietly created one in Downloads.
#
# These are a convenience for NAMING, not a widening of access: whatever a
# name resolves to is still checked against the roots below, so a place
# that isn't in roots is still refused.
def named_places():
    home = Path.home()
    return {
        "home": home,
        "downloads": home / "Downloads",
        "desktop": home / "Desktop",
        "documents": home / "Documents",
        "docs": home / "Documents",
        "pictures": home / "Pictures",
        "videos": home / "Videos",
        "music": home / "Music",
    }


def resolve_in_roots(config, raw_path):
    """A real path under one of the configured roots, or None.

    Understands three shapes, because all three are things a person says:
    an absolute path, a named place ("Desktop", "Downloads/projects"), and
    a bare relative path.

    resolve() runs before the root check, so symlinks and .. are already
    collapsed — checking the string as supplied would be defeated by
    '../..'.
    """
    if not raw_path:
        return None

    candidate = Path(str(raw_path).strip().strip('"\'')).expanduser()

    if not candidate.is_absolute():
        parts = candidate.parts
        base = named_places().get(parts[0].lower()) if parts else None
        if base is not None:
            # "Desktop/experiments" -> <home>/Desktop/experiments
            candidate = base.joinpath(*parts[1:])
        else:
            candidate = config["roots"][0] / candidate

    candidate = candidate.resolve()
    for root in config["roots"]:
        if candidate == root or root in candidate.parents:
            return candidate
    return None


# Where to look when a tool isn't on PATH.
#
# PATH is inherited when a process starts, so a tool installed AFTER the
# agent was launched is invisible to it until it restarts — which reads as
# "not installed" and sends you checking an install that is perfectly fine.
# Add an entry here, or "tool_paths" in the config, for anything that lands
# somewhere predictable.
FALLBACK_PATHS = {
    "gh": [r"C:\Program Files\GitHub CLI\gh.exe",
           r"C:\Program Files (x86)\GitHub CLI\gh.exe"],
    "code": [os.path.expandvars(r"%LOCALAPPDATA%\Programs\Microsoft VS Code\bin\code.cmd")],
}

_CONFIG_TOOL_PATHS = {}


def locate(name):
    """The tool's executable, from PATH or a known location."""
    found = shutil.which(name)
    if found:
        return found
    configured = _CONFIG_TOOL_PATHS.get(name)
    if configured and Path(configured).exists():
        return configured
    for candidate in FALLBACK_PATHS.get(name, []):
        if Path(candidate).exists():
            return candidate
    return None


def run(args, cwd=None, env=None, timeout=None):
    """Runs an argument list with no shell involved."""
    exe = locate(args[0])
    if exe is None:
        return False, f"{args[0]} isn't on this machine's PATH"
    merged = None
    if env:
        merged = dict(os.environ)
        merged.update(env)
    try:
        completed = subprocess.run(
            [exe] + args[1:],
            cwd=str(cwd) if cwd else None,
            capture_output=True,
            text=True,
            timeout=timeout or COMMAND_TIMEOUT_S,
            env=merged,
            # Explicitly no shell: a path containing "; rm -rf ~" is then
            # just an odd filename rather than a second command.
            shell=False,
        )
    except subprocess.TimeoutExpired:
        return False, f"timed out after {timeout or COMMAND_TIMEOUT_S}s"
    except Exception as exc:  # noqa: BLE001 - reported, never raised at the phone
        return False, f"couldn't run it: {exc}"

    output = (completed.stdout or "") + (completed.stderr or "")
    return completed.returncode == 0, output.strip()


# Work that takes minutes rather than seconds.
#
# Scaffolding a React app is an npm install: three to five minutes, easily.
# Holding the phone's HTTP connection open that long is the wrong shape —
# the user gets silence, the request times out somewhere in the middle, and
# the work carries on invisibly with nobody able to see how it went.
#
# So the long jobs run on a thread, the call returns at once with an id,
# and the phone asks for the result when the user wonders about it. Same
# pattern as any build server, for the same reason.
JOBS = {}
JOBS_LOCK = threading.Lock()

# How much of the tail to keep. These tools narrate at length and only the
# end of it says whether the thing worked.
JOB_OUTPUT_CHARS = 4000


def run_streaming(args, cwd, timeout, on_line):
    """Runs a command, handing each line over as it arrives.

    subprocess.run captures everything and returns at the end, which is
    fine for a command that takes a second and useless for one that takes
    five minutes — the user asks "is it building?" and all we can honestly
    say is "still going". Reading the pipe live means we can say what it is
    doing right now.
    """
    exe = locate(args[0])
    if exe is None:
        return False, f"{args[0]} isn't on this machine's PATH"

    env = dict(os.environ)
    env["GIT_TERMINAL_PROMPT"] = "0"
    try:
        proc = subprocess.Popen(
            [exe] + [str(a) for a in args[1:]],
            cwd=str(cwd) if cwd else None,
            stdout=subprocess.PIPE,
            # Folded together deliberately: these tools narrate progress on
            # stderr, so keeping them apart would hide the very lines worth
            # reporting.
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
            env=env,
            shell=False,
        )
    except Exception as exc:  # noqa: BLE001
        return False, f"couldn't run it: {exc}"

    # Reading the pipe blocks, so the deadline can't be checked in the
    # loop; a timer kills the process and the loop ends on its own.
    timed_out = {"hit": False}

    def give_up():
        timed_out["hit"] = True
        proc.kill()

    killer = threading.Timer(timeout, give_up)
    killer.start()
    try:
        collected = []
        for line in proc.stdout:
            line = line.rstrip()
            collected.append(line)
            if line.strip():
                on_line(line.strip())
        proc.wait()
    finally:
        killer.cancel()

    if timed_out["hit"]:
        return False, f"timed out after {timeout}s\n" + "\n".join(collected[-40:])
    return proc.returncode == 0, "\n".join(collected).strip()


def start_job(name, label, args, cwd, timeout):
    """Starts a background job under a NAME, not a random id.

    "Job cfb08849" is unusable by voice: nobody can hear it, remember it or
    say it back — confirmed, when asked how the work was going the reply
    was "what is job id". A job named for what it actually is ("codex in
    calc-demo") can be asked after in the words anyone would use.
    """
    with JOBS_LOCK:
        # Same tool, same folder, started again — keep them distinct without
        # inventing anything unpronounceable.
        unique, n = name, 2
        while unique in JOBS and JOBS[unique]["state"] == "running":
            unique, n = f"{name} {n}", n + 1
        JOBS[unique] = {
            "label": label, "state": "running", "output": "",
            "last": "", "lines": 0,
            "started": time.time(), "finished": None,
        }

    def note(line):
        with JOBS_LOCK:
            JOBS[unique]["last"] = line[:200]
            JOBS[unique]["lines"] = JOBS[unique].get("lines", 0) + 1

    def work():
        ok, out = run_streaming(args, cwd, timeout, note)
        with JOBS_LOCK:
            JOBS[unique].update(
                state="done" if ok else "failed",
                output=out[-JOB_OUTPUT_CHARS:],
                finished=time.time(),
            )
        print(f"[jarvis] job '{unique}' {'done' if ok else 'failed'}")

    print(f"[jarvis] job '{unique}' started: {' '.join(str(a) for a in args[:3])}...")
    threading.Thread(target=work, daemon=True).start()
    return unique


def find_job(wanted):
    """The job someone means. No name given: the most recent.

    Matched loosely on purpose — the name is spoken, so "codex" or
    "calc-demo" should both reach "codex in calc-demo".
    """
    with JOBS_LOCK:
        if not JOBS:
            return None, None
        if not wanted:
            key = max(JOBS, key=lambda k: JOBS[k]["started"])
            return key, dict(JOBS[key])
        needle = str(wanted).strip().lower()
        matches = [k for k in JOBS if needle in k.lower() or k.lower() in needle]
        if not matches:
            return None, None
        key = max(matches, key=lambda k: JOBS[k]["started"])
        return key, dict(JOBS[key])


def op_job_status(config, body):
    """How a job is getting on."""
    name, job = find_job(body.get("name") or body.get("id"))
    if job is None:
        with JOBS_LOCK:
            known = sorted(JOBS)
        if not known:
            return True, "I haven't started anything on your laptop yet"
        return False, "I don't have that one. I've got: " + ", ".join(known)

    if job["state"] == "running":
        mins = int((time.time() - job["started"]) // 60)
        been = f"{mins} minute{'s' if mins != 1 else ''}" if mins else "less than a minute"
        message = f"{name} is still going — {been} so far."
        # What it is doing RIGHT NOW is the part that answers "is this
        # actually working, or has it hung?"
        if job.get("last"):
            message += f" Right now: {job['last']}"
        elif job.get("lines", 0) == 0:
            message += " Nothing back from it yet."
        return True, message
    took = int(job["finished"] - job["started"])
    verb = "finished" if job["state"] == "done" else "failed"
    return job["state"] == "done", f"{name} {verb} after {took} seconds.\n{job['output']}"


def op_list_jobs(config, body):
    with JOBS_LOCK:
        if not JOBS:
            return True, "nothing has been started on your laptop"
        parts = [f"{k} ({v['state']})" for k, v in
                 sorted(JOBS.items(), key=lambda kv: -kv[1]["started"])]
    return True, "Jobs: " + ", ".join(parts)


# ---------------------------------------------------------------- operations


def op_open_folder(config, body):
    # No path means an EMPTY editor, not a guess at which project they
    # meant. Opening the first configured root was a hardcoded assumption
    # that happened to be right once and wrong every time after.
    raw = body.get("path")
    if not raw:
        ok, out = run(["code", "-n"])
        return ok, out or "opened an empty VS Code window"

    path = resolve_in_roots(config, raw)
    if path is None:
        return False, f"I'm not allowed to open '{raw}' — it's outside the folders I can touch"
    if not path.exists():
        return False, f"there's no '{path.name}' there"
    ok, out = run(["code", str(path)])
    return ok, out or f"opened {path.name} in VS Code"


def op_open_file(config, body):
    path = resolve_in_roots(config, body.get("path"))
    if path is None:
        return False, "that file isn't one I'm allowed to open"
    line = body.get("line")
    # -g is what makes VS Code jump to a line rather than just open the file.
    target = f"{path}:{line}" if line else str(path)
    ok, out = run(["code", "-g", target])
    return ok, out or f"opened {path.name}" + (f" at line {line}" if line else "")


def op_diff(config, body):
    left = resolve_in_roots(config, body.get("left"))
    right = resolve_in_roots(config, body.get("right"))
    if left is None or right is None:
        return False, "one of those files isn't one I'm allowed to open"
    ok, out = run(["code", "--diff", str(left), str(right)])
    return ok, out or f"showing {left.name} against {right.name}"


def op_task(config, body):
    """Runs one of the named tasks from the config.

    The allowlist IS the security model here. A generic "run this string"
    endpoint would be easier and would also hand anyone on the network a
    shell, so tasks are declared ahead of time and matched by name.
    """
    name = (body.get("name") or "").strip().lower()
    tasks = {k.lower(): v for k, v in config.get("tasks", {}).items()}
    task = tasks.get(name)
    if task is None:
        return False, f"I don't have a task called '{name}'. I know: {', '.join(sorted(tasks)) or 'none'}"

    cwd = resolve_in_roots(config, task.get("cwd") or str(config["roots"][0]))
    if cwd is None:
        return False, f"the folder for '{name}' isn't one I'm allowed to use"
    return run(shlex.split(task["command"]), cwd=cwd)


def op_claude(config, body):
    """Asks Claude Code for something, headlessly.

    -p (print) rather than the interactive TUI on purpose: it takes a
    prompt, answers, and exits. Driving the TUI down a socket would mean
    emulating a terminal — cursor moves, redraws, ANSI escapes — for no
    gain. Print mode is request-and-response, which is exactly the shape
    the phone already speaks.
    """
    prompt = (body.get("prompt") or "").strip()
    if not prompt:
        return False, "no prompt given"
    cwd = resolve_in_roots(config, body.get("cwd") or str(config["roots"][0]))
    if cwd is None:
        return False, "that folder isn't one I'm allowed to work in"
    command = config.get("claude_command", "claude")
    # --permission-mode acceptEdits lets it write inside the working folder
    # without a prompt nobody is there to answer, while stopping short of
    # bypassing every check.
    args = config.get("claude_print_args", ["-p", "--permission-mode", "acceptEdits"])
    full = [command] + list(args) + [prompt]

    if body.get("background", True):
        job = start_job(f"claude in {cwd.name}", f"Claude Code working in {cwd.name}",
                        full, cwd, config.get("agent_timeout_s", 1800))
        return True, (
            f"Claude Code has started on that in {cwd.name}. It usually takes a few "
            f"minutes — ask me how {job} is getting on."
        )
    return run(full, cwd=cwd, timeout=config.get("agent_timeout_s", 1800))


def op_create_folder(config, body):
    """Makes a folder, inside the allowed roots and nowhere else.

    The name is taken as a literal path segment, not a path: "a/b" or
    "../x" would otherwise let a folder name walk out of the roots before
    the check even runs.
    """
    name = (body.get("name") or "").strip().strip("/\\")
    if not name:
        return False, "no folder name given"
    if any(part in ("..", ".") for part in Path(name).parts):
        return False, "that folder name isn't allowed"

    parent = resolve_in_roots(config, body.get("parent") or str(config["roots"][0]))
    if parent is None:
        return False, "I'm not allowed to create anything there"

    target = (parent / name).resolve()
    # Re-checked after joining, because the name could still have contained
    # something that resolves outside once combined with the parent.
    if resolve_in_roots(config, str(target)) is None:
        return False, "that would end up outside the folders I'm allowed to use"
    if target.exists():
        return True, f"{target.name} already exists in {parent.name}"

    try:
        target.mkdir(parents=True)
    except Exception as exc:  # noqa: BLE001
        return False, f"couldn't create it: {exc}"
    # The full path comes back so a following step can act on it without
    # having to guess where it ended up.
    return True, f"created {target.name} in {parent.name} ({target})"


def op_create_file(config, body):
    """Writes a file, inside the allowed roots and nowhere else.

    Same rules as create_folder: the name is a single path segment, and the
    joined path is re-checked, because a name can only escape once combined
    with its parent. Refuses to overwrite — a file appearing is recoverable,
    a file being silently replaced is not.
    """
    name = (body.get("name") or "").strip().strip("/\\")
    if not name:
        return False, "no file name given"
    if any(part in ("..", ".") for part in Path(name).parts):
        return False, "that file name isn't allowed"
    if len(Path(name).parts) > 1:
        return False, "give me just a file name, and the folder separately"

    parent = resolve_in_roots(config, body.get("parent") or str(config["roots"][0]))
    if parent is None:
        return False, "I'm not allowed to create anything there"
    if not parent.is_dir():
        return False, f"{parent.name} isn't a folder"

    target = (parent / name).resolve()
    if resolve_in_roots(config, str(target)) is None:
        return False, "that would end up outside the folders I'm allowed to use"
    if target.exists():
        return False, f"{target.name} already exists in {parent.name} — I won't overwrite it"

    try:
        target.write_text(body.get("content") or "", encoding="utf-8")
    except Exception as exc:  # noqa: BLE001
        return False, f"couldn't create it: {exc}"
    return True, f"created {target.name} in {parent.name} ({target})"


def op_list_folder(config, body):
    path = resolve_in_roots(config, body.get("path") or str(config["roots"][0]))
    if path is None:
        return False, "I'm not allowed to look in there"
    if not path.is_dir():
        return False, f"{path.name} isn't a folder"
    entries = sorted(e.name + ("/" if e.is_dir() else "") for e in path.iterdir())
    if not entries:
        return True, f"{path.name} is empty"
    return True, f"{path.name} contains: " + ", ".join(entries[:40])


def op_codex(config, body):
    """Puts a prompt to the Codex CLI, non-interactively.

    The exact sub-command differs between versions, so it is configurable
    rather than hardcoded — set "codex_exec_args" if yours wants something
    other than "exec".
    """
    prompt = (body.get("prompt") or "").strip()
    if not prompt:
        return False, "no prompt given"
    cwd = resolve_in_roots(config, body.get("cwd") or str(config["roots"][0]))
    if cwd is None:
        return False, "that folder isn't one I'm allowed to work in"

    command = config.get("codex_command", "codex")
    # workspace-write, not the default and not full access: the model needs
    # to create files to build anything, but "danger-full-access" would let
    # it off the leash entirely. --skip-git-repo-check because a folder made
    # thirty seconds ago isn't a repo and codex otherwise refuses to start.
    args = config.get(
        "codex_exec_args",
        ["exec", "-s", "workspace-write", "--skip-git-repo-check"],
    )
    full = [command] + list(args) + ["-C", str(cwd), prompt]

    if body.get("background", True):
        job = start_job(f"codex in {cwd.name}", f"Codex working in {cwd.name}",
                        full, cwd, config.get("agent_timeout_s", 1800))
        return True, (
            f"Codex has started on that in {cwd.name}. It usually takes a few "
            f"minutes — ask me how {job} is getting on."
        )
    return run(full, cwd=cwd, timeout=config.get("agent_timeout_s", 1800))


# Git as a vocabulary, not a set of canned pipelines.
#
# One "git" operation taking a subcommand beats an op per workflow: the
# planner already knows git, so it can compose "checkout -b", "pull
# --rebase", "push origin main" itself, and this side's job is to say what
# is allowed rather than to enumerate every sequence anyone might want.
#
# The allowlist is on the VERB, because git's own options are the sharp
# edge: -c runs arbitrary config, --exec-path and --upload-pack point it at
# other binaries, and an alias can shell out. Those are refused outright.
GIT_SAFE_VERBS = {
    "status", "log", "diff", "show", "branch", "checkout", "switch",
    "pull", "fetch", "push", "add", "commit", "restore", "remote",
    "init", "clone", "stash", "merge", "rebase", "tag", "rev-parse",
    "describe", "blame", "shortlog", "ls-files", "config",
}

# Options that turn git into a way to run something else, or to rewrite
# the machine's configuration. Rejected wherever they appear.
GIT_FORBIDDEN = ("-c", "--exec-path", "--upload-pack", "--receive-pack",
                 "--config-env", "--git-dir", "--work-tree", "--namespace")


def git_available():
    return locate("git") is not None


def is_repo(path):
    """True if `path` is inside a git working tree."""
    ok, out = run(["git", "rev-parse", "--is-inside-work-tree"], cwd=path)
    return ok and out.strip() == "true"


def op_git(config, body):
    """Runs one git command, checking the ground first.

    Checks in the order a person would: is git installed, is this actually
    a repository, is the command one we allow. Each gets its own message,
    because "it failed" sends you looking in the wrong place.
    """
    if not git_available():
        return False, "git isn't installed on this laptop, or isn't on its PATH"

    cwd = resolve_in_roots(config, body.get("cwd") or str(config["roots"][0]))
    if cwd is None:
        return False, "that folder isn't one I'm allowed to use"

    raw = body.get("args") or ""
    args = raw if isinstance(raw, list) else shlex.split(raw)
    args = [a for a in (str(x).strip() for x in args) if a]
    if not args:
        return False, "no git command given"

    verb = args[0].lower()
    if verb not in GIT_SAFE_VERBS:
        return False, (
            f"I'm not allowed to run 'git {verb}'. "
            f"I can do: {', '.join(sorted(GIT_SAFE_VERBS))}"
        )
    for arg in args:
        if arg.lower().startswith(GIT_FORBIDDEN):
            return False, f"'{arg}' isn't allowed — it can point git at another program"

    # Force-pushing rewrites history for everyone who has the branch. Off
    # unless the config explicitly turns it on.
    if verb == "push" and not config.get("allow_force_push", False):
        if any(a in ("-f", "--force", "--force-with-lease") for a in args):
            return False, "force pushing is switched off — do that one yourself"

    # config is read-only here: setting values would let this quietly
    # rewrite identity, remotes or credential helpers.
    if verb == "config" and not any(a in ("--get", "--list", "-l", "--get-all") for a in args):
        return False, "I can read git config but not change it"

    if verb not in ("init", "clone") and not is_repo(cwd):
        return False, f"{cwd.name} isn't a git repository. Say the word and I can init one."

    # Without this, anything needing credentials sits waiting for a
    # username that will never be typed, until the command times out. Fail
    # fast and say so instead.
    ok, out = run(["git"] + args, cwd=cwd, env={"GIT_TERMINAL_PROMPT": "0"})
    if not ok and ("could not read Username" in out or "Authentication failed" in out
                   or "terminal prompts disabled" in out):
        return False, (
            "git needs credentials for that and I can't type them. "
            "Do it once yourself on the laptop and the credential manager will remember."
        )
    return ok, out or f"git {verb} finished"


# GitHub, through gh. Same shape as git: an allowlist, because gh is a
# doorway to the account rather than just the working copy.
#
# The pairs are (verb, subcommand), since "gh repo view" and "gh repo
# delete" are nothing like each other. Anything not named here is refused,
# so a new gh feature can't quietly become reachable.
GH_SAFE = {
    "repo": {"create", "view", "list", "clone", "set-default", "sync"},
    "pr": {"create", "list", "view", "status", "checks", "diff"},
    "issue": {"create", "list", "view", "status"},
    "run": {"list", "view", "watch"},
    "release": {"list", "view"},
    "auth": {"status"},
    "browse": set(),
}

# Reachable ways to run code or hand out credentials. Named explicitly so
# the refusal can say why.
GH_FORBIDDEN = {
    "api": "it can call any GitHub endpoint, including destructive ones",
    "alias": "aliases can run shell commands",
    "extension": "that installs and runs third-party code",
    "secret": "those are credentials",
    "variable": "those belong to your repository settings",
    "ssh-key": "those are credentials",
    "gpg-key": "those are credentials",
    "codespace": "that spends money and runs code remotely",
    "config": "that changes how gh authenticates",
}


def op_gh(config, body):
    """Runs one gh command, after checking it's installed and logged in."""
    if locate("gh") is None:
        return False, "the GitHub CLI isn't installed on this laptop, or isn't on its PATH"

    raw = body.get("args") or ""
    args = raw if isinstance(raw, list) else shlex.split(raw)
    args = [a for a in (str(x).strip() for x in args) if a]
    if not args:
        return False, "no gh command given"

    verb = args[0].lower()
    if verb in GH_FORBIDDEN:
        return False, f"I won't run 'gh {verb}' — {GH_FORBIDDEN[verb]}"
    if verb not in GH_SAFE:
        return False, f"I'm not allowed to run 'gh {verb}'. I can do: {', '.join(sorted(GH_SAFE))}"

    allowed_subs = GH_SAFE[verb]
    if allowed_subs:
        sub = args[1].lower() if len(args) > 1 else ""
        if sub not in allowed_subs:
            return False, (
                f"I can't do 'gh {verb} {sub}'. For {verb} I can: "
                f"{', '.join(sorted(allowed_subs))}"
            )

    cwd = resolve_in_roots(config, body.get("cwd") or str(config["roots"][0]))
    if cwd is None:
        return False, "that folder isn't one I'm allowed to use"

    # A repository created without anyone saying "public" should not be
    # public. Making it private is recoverable in one click; publishing
    # someone's code by default is not.
    if verb == "repo" and len(args) > 1 and args[1].lower() == "create":
        if not any(a in ("--public", "--private", "--internal") for a in args):
            args.append("--private")

    ok, out = run(
        ["gh"] + args, cwd=cwd,
        # Without this gh waits on a prompt nobody will answer.
        env={"GH_PROMPT_DISABLED": "1", "GH_NO_UPDATE_NOTIFIER": "1"},
    )
    if not ok and ("not logged" in out.lower() or "authentication" in out.lower()
                   or "gh auth login" in out.lower()):
        return False, (
            "the GitHub CLI isn't logged in yet. Run 'gh auth login' once on the "
            "laptop and I can use it after that."
        )
    return ok, out or f"gh {verb} finished"


def op_git_status(config, body):
    return op_git(config, {"cwd": body.get("cwd"), "args": ["status", "--short", "--branch"]})


def op_open_url(config, body):
    url = (body.get("url") or "").strip()
    # Only http(s). Without this, file:// and other schemes turn "open a
    # page" into "open anything on this machine".
    if not url.startswith(("http://", "https://")):
        return False, "I can only open http or https links"

    browser = config.get("browser_command", "chrome")
    if locate(browser):
        ok, out = run([browser, url])
        return ok, out or "opened it in the browser"

    # Chrome usually isn't on PATH on Windows even when it's installed.
    # The default handler is what a double-clicked link would use anyway,
    # so falling back to it beats reporting a missing browser.
    try:
        webbrowser.open(url)
        return True, "opened it in the default browser"
    except Exception as exc:  # noqa: BLE001
        return False, f"couldn't open a browser: {exc}"


def op_list_tasks(config, body):
    tasks = sorted(config.get("tasks", {}))
    if not tasks:
        return True, "no tasks are set up yet"
    return True, "I can run: " + ", ".join(tasks)


def op_ping(config, body):
    return True, f"Jarvis agent is up on {os.environ.get('COMPUTERNAME', 'this machine')}"


OPERATIONS = {
    "open_folder": op_open_folder,
    "open_file": op_open_file,
    "diff": op_diff,
    "task": op_task,
    "claude": op_claude,
    "git_status": op_git_status,
    "git": op_git,
    "gh": op_gh,
    "open_url": op_open_url,
    "list_tasks": op_list_tasks,
    "create_folder": op_create_folder,
    "create_file": op_create_file,
    "list_folder": op_list_folder,
    "codex": op_codex,
    "job_status": op_job_status,
    "list_jobs": op_list_jobs,
    "ping": op_ping,
}


# ------------------------------------------------------------------- serving


class Handler(BaseHTTPRequestHandler):
    config = None

    def _reply(self, status, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_body(self):
        length = int(self.headers.get("Content-Length", 0) or 0)
        try:
            return json.loads(self.rfile.read(length) or b"{}")
        except json.JSONDecodeError:
            return None

    def do_POST(self):  # noqa: N802 - name fixed by BaseHTTPRequestHandler
        # Pairing is deliberately outside the token check: a phone that has
        # never been paired has no token, so requiring one would make
        # pairing impossible. What guards these instead is someone at the
        # laptop clicking Allow and reading back a six-digit code.
        peeked = self._read_body()
        if peeked is None:
            self._reply(400, {"ok": False, "output": "that wasn't valid JSON"})
            return

        op = peeked.get("op", "")
        if op == "pair_request":
            ok, message = pairing.request_pairing(peeked.get("device"))
            self._reply(200, {"ok": ok, "output": message})
            return
        if op == "pair_confirm":
            ok, message, token = pairing.confirm_pairing(
                peeked.get("code", ""), self.config["token"]
            )
            payload = {"ok": ok, "output": message}
            if token:
                payload["token"] = token
                payload["name"] = pairing.machine_name()
            self._reply(200, payload)
            return

        supplied = self.headers.get("X-Jarvis-Token", "")
        # compare_digest, not ==: a plain comparison returns faster the
        # sooner it finds a wrong character, which leaks the token one
        # character at a time to anyone patient enough to measure.
        if not hmac.compare_digest(supplied, self.config["token"]):
            self._reply(401, {"ok": False, "output": "bad token"})
            return

        body = peeked
        operation = OPERATIONS.get(body.get("op", ""))
        if operation is None:
            self._reply(400, {
                "ok": False,
                "output": f"unknown operation. I can: {', '.join(sorted(OPERATIONS))}",
            })
            return

        print(f"[jarvis] {body.get('op')} {json.dumps({k: v for k, v in body.items() if k != 'op'})}")
        try:
            ok, output = operation(self.config, body)
        except Exception as exc:  # noqa: BLE001
            ok, output = False, f"that failed: {exc}"

        # Truncated because the other end reads this out loud, and because
        # a build log is not a sentence.
        self._reply(200, {"ok": ok, "output": (output or "")[:4000]})

    def log_message(self, fmt, *args):
        pass  # the operation log above is the useful one


def lan_address():
    """This machine's address on the local network.

    There is no device discovery in any of this — the phone is told one
    fixed address and dials it — so the least this can do is say what that
    address should be, instead of leaving you to decode ipconfig.

    Works by asking the OS which local interface it would use to reach the
    outside world. No packet is actually sent; a UDP socket connect() only
    picks a route.
    """
    import socket
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("8.8.8.8", 80))
        return probe.getsockname()[0]
    except Exception:  # noqa: BLE001
        return "127.0.0.1"
    finally:
        probe.close()


def main():
    config = load_config()
    Handler.config = config
    port = int(config.get("port", DEFAULT_PORT))
    # Windows lets a SECOND process bind a port that is already bound, and
    # then hands incoming requests to whichever it feels like — so starting
    # the agent twice leaves two versions answering at random, which looks
    # exactly like edits not taking effect. Refusing to reuse the address
    # turns that into an honest "port already in use" on startup.
    ThreadingHTTPServer.allow_reuse_address = False
    try:
        server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    except OSError as exc:
        sys.exit(
            f"Couldn't listen on port {port}: {exc}\n"
            "The agent is probably already running in another window."
        )

    address = f"http://{lan_address()}:{port}"
    print("Jarvis laptop agent")
    print(f"  listening on   {address}")
    print(f"  allowed folders {', '.join(str(r) for r in config['roots'])}")
    print(f"  tasks          {', '.join(sorted(config.get('tasks', {}))) or '(none configured)'}")
    print()
    pairing.start_discovery_responder(port, lambda: 0)
    print()
    print(f"  phone's local.properties should say: laptop.agent.url={address}")
    print("  if that IP changes (DHCP), update it there and rebuild the app.")
    print()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nstopped")


if __name__ == "__main__":
    main()
