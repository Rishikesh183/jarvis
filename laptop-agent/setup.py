#!/usr/bin/env python3
"""One-command setup for a laptop.

Generates a token, writes agent.config.json, works out this machine's
address, and prints the two lines to paste into the phone's build.

Safe to run twice: an existing config is never overwritten, and running it
again just reprints the settings the phone needs. Regenerating a token
behind your back would silently break the phone you already set up.
"""

import io
import json
import secrets
import socket
import sys
from pathlib import Path

HERE = Path(__file__).parent
CONFIG = HERE / "agent.config.json"
DEFAULT_PORT = 8765


def lan_address():
    """This machine's address on the local network.

    Asks the OS which interface it would use to reach the outside world.
    No packet is sent — a UDP connect() only picks a route.
    """
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("8.8.8.8", 80))
        return probe.getsockname()[0]
    except Exception:  # noqa: BLE001
        return "127.0.0.1"
    finally:
        probe.close()


def default_roots():
    """Folders the phone may touch. Deliberately not the whole home
    directory — this is the boundary everything else is checked against."""
    home = Path.home()
    wanted = [home / "Downloads", home / "Desktop", home / "Documents"]
    return [str(p).replace("\\", "/") for p in wanted if p.exists()]


def build_config():
    home = str(Path.home()).replace("\\", "/")
    return {
        "token": secrets.token_urlsafe(24),
        "port": DEFAULT_PORT,
        "roots": default_roots(),
        "allow_force_push": False,
        "claude_command": "claude",
        "codex_command": "codex",
        "browser_command": "chrome",
        "codex_exec_args": ["exec", "-s", "workspace-write", "--skip-git-repo-check"],
        "claude_print_args": ["-p", "--permission-mode", "acceptEdits"],
        "agent_timeout_s": 1800,
        "tasks": {
            "git status": {"command": "git status --short --branch", "cwd": home + "/Downloads"},
            "git log": {"command": "git log --oneline -10", "cwd": home + "/Downloads"},
        },
    }


def pairing_name():
    import os
    return os.environ.get("COMPUTERNAME") or socket.gethostname()


def main():
    if CONFIG.exists():
        config = json.load(io.open(CONFIG, encoding="utf-8"))
        print(f"Config already exists at {CONFIG}")
        print("Keeping the token it already has — regenerating would break the phone")
        print("you set up with the old one.\n")
    else:
        config = build_config()
        if not config["roots"]:
            sys.exit("Couldn't find Downloads, Desktop or Documents. Edit roots by hand.")
        with io.open(CONFIG, "w", encoding="utf-8") as f:
            json.dump(config, f, indent=2)
        print(f"Wrote {CONFIG}\n")

    address = f"http://{lan_address()}:{config.get('port', DEFAULT_PORT)}"

    print("Folders the phone may touch:")
    for root in config["roots"]:
        print(f"  {root}")
    print()
    print("=" * 66)
    print("  Next: start the agent, then pair from the phone.")
    print()
    print("    1.  start-agent.bat          (or: python agent.py)")
    print("    2.  On the phone, open Jarvis -> Find laptops on this wifi")
    print("    3.  Allow it here, type the 6-digit code into the phone")
    print("=" * 66)
    print()
    print(f"This machine is {pairing_name()} at {address}")
    print()
    print("You do NOT need to copy the token anywhere — pairing sends it to the")
    print("phone for you. The values below are only for the older manual setup:")
    print()
    print(f"  laptop.agent.url={address}")
    print(f"  laptop.agent.token={config['token']}")
    print()
    print("Notes:")
    print(" - The agent has to be RUNNING for the phone to find it. Nothing")
    print("   listening means nothing to discover.")
    print(" - That address comes from DHCP and can change, but pairing stores")
    print("   it per device, so it only matters if it moves after pairing.")
    print(" - Keep agent.config.json out of git — the token is in it.")


if __name__ == "__main__":
    main()
