#!/usr/bin/env python3
"""
HA Remote helper for a computer on one of the TV's inputs (a Raspberry Pi on HDMI 2…).

Makes a virtual keyboard and mouse (like plugging in USB ones) and works them from the
HA Remote app over the home network. Needs python3-evdev and root (for /dev/uinput).

A phone is accepted only after pairing: run `sudo haremote-pi --pair`, then within 2 minutes
tap "Connect" in the app. The phone's key is then remembered in /var/lib/haremote-pi/phones.json.

Protocol: TCP, one JSON object per line, each answered with one line.
  {"hello": "<phone key>", "name": "<phone name>"}  -> {"ok": true} | {"ok": false, "why": "pair"}
  {"key": "UP", "mods": ["SHIFT"]}   press and release a key (evdev name without KEY_)
  {"text": "Hello @ 1"}              type text (for the keyboard layout in /etc/default/keyboard)
  {"move": [dx, dy]}                 move the pointer
  {"wheel": n}                       scroll (positive = up)
  {"buttons": mask}                  hold mouse buttons: 1 left, 2 right, 4 middle (0 = release)
  {"click": button}                  click one button
  {"ping": 1}                        keep-alive
"""
import json, os, socket, socketserver, sys, threading, time

PORT = 8790
STATE = "/var/lib/haremote-pi"
PHONES = os.path.join(STATE, "phones.json")
PAIR_FLAG = "/run/haremote-pi.pair"
PAIR_SECONDS = 120


def pair():
    with open(PAIR_FLAG, "w") as f:
        f.write(str(time.time()))
    print(f"Pairing open for {PAIR_SECONDS // 60} minutes: in HA Remote, hold Input, hold this "
          "computer's input, enter this computer's address and tap Connect.")


def pairing_open():
    try:
        return time.time() - os.path.getmtime(PAIR_FLAG) < PAIR_SECONDS
    except OSError:
        return False


def load_phones():
    try:
        with open(PHONES) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def save_phones(p):
    os.makedirs(STATE, mode=0o700, exist_ok=True)
    tmp = PHONES + ".tmp"
    with open(tmp, "w") as f:
        json.dump(p, f, indent=1)
    os.chmod(tmp, 0o600)
    os.replace(tmp, PHONES)


if len(sys.argv) > 1 and sys.argv[1] == "--pair":
    pair()
    sys.exit(0)
if len(sys.argv) > 1 and sys.argv[1] == "--list":
    for k, v in load_phones().items():
        print(v.get("name", "?"), "paired", v.get("since", ""))
    sys.exit(0)
if len(sys.argv) > 1 and sys.argv[1] == "--forget":
    save_phones({})
    print("All phones forgotten.")
    sys.exit(0)

from evdev import UInput, ecodes as e  # noqa: E402

KEYS = [v for k, v in e.ecodes.items() if k.startswith("KEY_") and isinstance(v, int) and 0 < v < 0x200]
kbd = UInput({e.EV_KEY: sorted(set(KEYS))}, name="HA Remote keyboard")
mouse = UInput({e.EV_KEY: [e.BTN_LEFT, e.BTN_RIGHT, e.BTN_MIDDLE],
                e.EV_REL: [e.REL_X, e.REL_Y, e.REL_WHEEL]}, name="HA Remote mouse")
lock = threading.Lock()


def layout():
    try:
        for line in open("/etc/default/keyboard"):
            if line.startswith("XKBLAYOUT="):
                return line.split("=", 1)[1].strip().strip('"').split(",")[0]
    except OSError:
        pass
    return "us"


def code(name):
    return getattr(e, "KEY_" + name.upper(), None)


def tap(k, mods=()):
    with lock:
        for m in mods:
            kbd.write(e.EV_KEY, m, 1)
        kbd.write(e.EV_KEY, k, 1); kbd.syn()
        kbd.write(e.EV_KEY, k, 0)
        for m in reversed(mods):
            kbd.write(e.EV_KEY, m, 0)
        kbd.syn()


S, G = e.KEY_LEFTSHIFT, e.KEY_RIGHTALT   # shift, AltGr
COMMON = {
    " ": (e.KEY_SPACE,), "\n": (e.KEY_ENTER,), "\t": (e.KEY_TAB,),
    "!": (e.KEY_1, S), "$": (e.KEY_4, S), "%": (e.KEY_5, S), "^": (e.KEY_6, S), "&": (e.KEY_7, S),
    "*": (e.KEY_8, S), "(": (e.KEY_9, S), ")": (e.KEY_0, S), "-": (e.KEY_MINUS,), "_": (e.KEY_MINUS, S),
    "=": (e.KEY_EQUAL,), "+": (e.KEY_EQUAL, S), "[": (e.KEY_LEFTBRACE,), "{": (e.KEY_LEFTBRACE, S),
    "]": (e.KEY_RIGHTBRACE,), "}": (e.KEY_RIGHTBRACE, S), ";": (e.KEY_SEMICOLON,), ":": (e.KEY_SEMICOLON, S),
    "'": (e.KEY_APOSTROPHE,), ",": (e.KEY_COMMA,), "<": (e.KEY_COMMA, S), ".": (e.KEY_DOT,),
    ">": (e.KEY_DOT, S), "/": (e.KEY_SLASH,), "?": (e.KEY_SLASH, S), "`": (e.KEY_GRAVE,),
}
GB = {'"': (e.KEY_2, S), "£": (e.KEY_3, S), "@": (e.KEY_APOSTROPHE, S), "#": (e.KEY_BACKSLASH,),
      "~": (e.KEY_BACKSLASH, S), "\\": (e.KEY_102ND,), "|": (e.KEY_102ND, S), "¬": (e.KEY_GRAVE, S),
      "€": (e.KEY_4, G)}
US = {"@": (e.KEY_2, S), "#": (e.KEY_3, S), '"': (e.KEY_APOSTROPHE, S), "\\": (e.KEY_BACKSLASH,),
      "|": (e.KEY_BACKSLASH, S), "~": (e.KEY_GRAVE, S)}


def type_text(t):
    extra = GB if layout() == "gb" else US
    for ch in t:
        if "a" <= ch <= "z":
            tap(code(ch))
        elif "A" <= ch <= "Z":
            tap(code(ch), (S,))
        elif "0" <= ch <= "9":
            tap(code(ch))
        else:
            k = extra.get(ch) or COMMON.get(ch)
            if k:
                tap(k[0], k[1:])


def clamp(v):
    return max(-1000, min(1000, int(v)))


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        who = None
        self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        for raw in self.rfile:
            try:
                m = json.loads(raw)
            except ValueError:
                break
            if who is None:
                key, name = str(m.get("hello", "")), str(m.get("name", "phone"))[:40]
                phones = load_phones()
                if len(key) < 16:
                    self.reply(ok=False, why="bad key"); break
                if key not in phones:
                    if not pairing_open():
                        self.reply(ok=False, why="pair"); break
                    phones[key] = {"name": name, "since": time.strftime("%Y-%m-%d %H:%M")}
                    save_phones(phones)
                    print(f"paired {name} ({self.client_address[0]})", flush=True)
                who = name
                print(f"{who} connected from {self.client_address[0]}", flush=True)
                self.reply(ok=True, layout=layout())
                continue
            if "key" in m:
                k = code(str(m["key"]))
                mods = [c for c in (code(x) for x in m.get("mods", [])) if c]
                if k:
                    tap(k, mods)
            elif "text" in m:
                type_text(str(m["text"])[:2000])
            elif "move" in m or "wheel" in m:
                dx, dy = m.get("move", [0, 0])
                with lock:
                    if dx: mouse.write(e.EV_REL, e.REL_X, clamp(dx))
                    if dy: mouse.write(e.EV_REL, e.REL_Y, clamp(dy))
                    if m.get("wheel"): mouse.write(e.EV_REL, e.REL_WHEEL, max(-20, min(20, int(m["wheel"]))))
                    mouse.syn()
                continue                      # moves are not answered (they come thick and fast)
            elif "buttons" in m or "click" in m:
                b = int(m.get("buttons", m.get("click", 0)))
                with lock:
                    for bit, btn in ((1, e.BTN_LEFT), (2, e.BTN_RIGHT), (4, e.BTN_MIDDLE)):
                        mouse.write(e.EV_KEY, btn, 1 if b & bit else 0)
                    mouse.syn()
                    if "click" in m:
                        for btn in (e.BTN_LEFT, e.BTN_RIGHT, e.BTN_MIDDLE):
                            mouse.write(e.EV_KEY, btn, 0)
                        mouse.syn()
            self.reply(ok=True)
        if who:
            print(f"{who} disconnected", flush=True)

    def reply(self, **kw):
        try:
            self.wfile.write((json.dumps(kw) + "\n").encode())
        except OSError:
            pass


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


print(f"HA Remote helper listening on port {PORT} (layout {layout()})", flush=True)
Server(("0.0.0.0", PORT), Handler).serve_forever()
