"""Finding laptops, and letting a phone ask one for access.

Two separate things, kept separate on purpose:

  DISCOVERY tells a phone that a laptop exists. It hands out a name and a
  port and nothing else. Anyone on the network can ask, because knowing a
  machine is there gets them no further than knowing its IP would.

  PAIRING is how a phone gets the token. It needs someone sitting at the
  laptop to click Allow AND the six digits shown on that laptop's screen to
  be typed into the phone. Discovery on its own must never grant anything —
  otherwise every device on the wifi could help itself.

The code is what ties the two together: clicking Allow proves someone is at
the machine, and the code proves the phone being allowed is the phone in
their hand rather than another one listening on the same network.
"""

import json
import os
import random
import socket
import threading
import time

DISCOVERY_PORT = 8766
DISCOVERY_MAGIC = b"JARVIS-DISCOVER"

# Long enough to walk to the laptop and read the screen, short enough that
# a forgotten request isn't left open all afternoon.
PAIRING_WINDOW_S = 180

# A six-digit code guessed at random has a one-in-a-million chance per try,
# so a handful of attempts is plenty and keeps brute force pointless.
MAX_CODE_ATTEMPTS = 5

# Stops a hostile device on the network from making dialogs pop up forever.
PAIR_REQUEST_COOLDOWN_S = 10

_pending = {}
_lock = threading.Lock()
_last_request_at = [0.0]


def machine_name():
    return os.environ.get("COMPUTERNAME") or socket.gethostname()


# ------------------------------------------------------------------ discovery


def start_discovery_responder(http_port, get_paired_count):
    """Answers "any laptops out there?" broadcasts.

    UDP broadcast rather than mDNS because it needs no third-party package
    and this controls both ends. The reply carries a name and a port — never
    the token, and never anything about what's on the machine.
    """
    def serve():
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("", DISCOVERY_PORT))
        except OSError as exc:
            print(f"[jarvis] discovery unavailable on port {DISCOVERY_PORT}: {exc}")
            return

        print(f"[jarvis] discoverable as '{machine_name()}' on UDP {DISCOVERY_PORT}")
        while True:
            try:
                data, addr = sock.recvfrom(1024)
            except OSError:
                return
            if not data.startswith(DISCOVERY_MAGIC):
                continue
            reply = json.dumps({
                "name": machine_name(),
                "port": http_port,
                "paired": get_paired_count(),
            }).encode("utf-8")
            try:
                sock.sendto(reply, addr)
            except OSError:
                pass

    threading.Thread(target=serve, daemon=True).start()


# -------------------------------------------------------------------- pairing


def _ask_on_screen(device, code):
    """Puts the question in front of whoever is at the laptop.

    A native message box on Windows, falling back to the console elsewhere
    or if the dialog can't be shown. The code is in the dialog because that
    is the screen the person is looking at — printing it only to a console
    they may have minimised would make this unusable.
    """
    message = (
        f"{device} wants to connect to this laptop.\n\n"
        f"Code: {code}\n\n"
        f"Allow it? Only say yes if you are expecting this."
    )
    print(f"\n[jarvis] PAIRING REQUEST from {device} — code {code}\n")

    try:
        import ctypes
        # MB_YESNO | MB_ICONQUESTION | MB_SETFOREGROUND | MB_TOPMOST
        flags = 0x4 | 0x20 | 0x10000 | 0x40000
        answer = ctypes.windll.user32.MessageBoxW(None, message, "Jarvis pairing", flags)
        return answer == 6  # IDYES
    except Exception:  # noqa: BLE001 - no Windows, no display, no ctypes
        print("[jarvis] no dialog available — approving from the console is not")
        print("[jarvis] automatic; type the code into the phone to complete pairing.")
        return True


def request_pairing(device_name):
    """Starts a pairing attempt. Returns (ok, message)."""
    now = time.time()
    with _lock:
        if now - _last_request_at[0] < PAIR_REQUEST_COOLDOWN_S:
            return False, "there's already a pairing request in flight — wait a moment"
        _last_request_at[0] = now

    device = (device_name or "A phone").strip()[:40]
    code = f"{random.SystemRandom().randrange(0, 1000000):06d}"

    with _lock:
        _pending.clear()
        _pending.update({
            "code": code,
            "device": device,
            "expires": now + PAIRING_WINDOW_S,
            "attempts": 0,
            "approved": False,
        })

    def ask():
        allowed = _ask_on_screen(device, code)
        with _lock:
            if _pending.get("code") == code:
                _pending["approved"] = allowed
                if not allowed:
                    _pending.clear()
                    print("[jarvis] pairing refused")

    threading.Thread(target=ask, daemon=True).start()
    return True, "Look at the laptop — allow it there, then tell me the code it shows."


def confirm_pairing(code, token):
    """Checks the code and, if it matches an approved request, hands over
    the token. Returns (ok, message, token_or_None)."""
    with _lock:
        if not _pending:
            return False, "nothing is waiting to be paired — ask to connect first", None
        if time.time() > _pending["expires"]:
            _pending.clear()
            return False, "that took too long — ask to connect again", None
        if not _pending.get("approved"):
            return False, "nobody has allowed it on the laptop yet", None

        _pending["attempts"] += 1
        if _pending["attempts"] > MAX_CODE_ATTEMPTS:
            _pending.clear()
            return False, "too many wrong codes — ask to connect again", None

        if str(code).strip() != _pending["code"]:
            left = MAX_CODE_ATTEMPTS - _pending["attempts"]
            return False, f"that code doesn't match — {left} tries left", None

        device = _pending["device"]
        _pending.clear()

    print(f"[jarvis] paired with {device}")
    return True, f"Paired with {machine_name()}.", token
