# Russell Hobbs coffee maker base – ESP32-C3 SuperMini, MicroPython.
#
# The two rocker switches work as they were designed to:
#   POT  switch:  MANUAL = brew now   OFF = pot off   AUTO = brew at the alarm time
#   LAMP switch:  MANUAL = lamp on    OFF = lamp off  AUTO = lamp comes on when the coffee is ready
#
# Filled check: an alarm brew only happens if the pot was "armed" since the last
# brew – by moving the POT switch to AUTO (as you would after filling it), or by
# tapping "Yes, it's filled" in the phone app. Can be turned off in settings.
#
# Coffee ready: if the plug measures power (Tapo P110/P115) the base watches the
# heater and calls the coffee ready when it drops to keep-warm. A P100/P105 can't
# measure power, so "ready" is simply a set number of minutes after brewing starts.
#
# Web page:  http://coffeemaker.local  (or the IP address shown in Thonny's shell)
# App API:   GET /api/status   POST /api/set (JSON)   POST /api/brew   POST /api/off

import json
import time
import network
import ntptime
import asyncio
from machine import Pin, PWM

from tapo import Tapo, TapoError

# ---------------- pins ----------------
POT_MANUAL = 3    # switch terminals go to these pins, the centre (common) terminal to GND
POT_AUTO = 4
LAMP_MANUAL = 5
LAMP_AUTO = 6
LAMP_PWM = 7      # gate of the lamp MOSFET
BOARD_LED = 8     # the little blue LED (on = Wi-Fi and time OK)

# ---------------- brew detection (only used if the plug measures power) ----------------
HEAT_W = 200          # above this the percolator is heating
COOL_W = 80           # below this (twice in a row) brewing has finished
EMPTY_S = 90          # heating for less than this suggests an empty pot
MAX_BREW_S = 30 * 60  # give up watching after this

CONFIG_FILE = "config.json"
DEFAULTS = {
    "wifi_ssid": "", "wifi_password": "",
    "tapo_ip": "", "tapo_email": "", "tapo_password": "",
    "alarm": "07:00",
    "days": [1, 1, 1, 1, 1, 1, 1],     # Mon … Sun
    "brew_minutes": 20,                # plug cuts the power after this
    "ready_minutes": 10,               # used when the plug can't measure power
    "lamp_minutes": 30,                # how long the lamp stays on in AUTO
    "fade_seconds": 60,                # lamp fade-in time in AUTO
    "lamp_brightness": 100,            # percent
    "require_fill": True,              # only brew on the alarm if armed since the last brew
    "armed": False,
    "skip_day": -1,                    # local day number of an alarm to skip
    "swap_pot": False,                 # set True if MANUAL/AUTO come out the wrong way round
    "swap_lamp": False,
}

DAY_NAMES = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")


def load_config():
    cfg = dict(DEFAULTS)
    try:
        with open(CONFIG_FILE) as f:
            cfg.update(json.load(f))
    except (OSError, ValueError):
        pass
    return cfg


def save_config():
    with open(CONFIG_FILE, "w") as f:
        json.dump(cfg, f)


cfg = load_config()

# ---------------- UK time ----------------

def _last_sunday(year, month):
    t = time.mktime((year, month, 31, 1, 0, 0, 0, 0))   # 01:00 UTC on the 31st
    wd = time.localtime(t)[6]                            # Mon=0 … Sun=6
    return t - ((wd + 1) % 7) * 86400


def uk_offset(utc):
    y = time.localtime(utc)[0]
    return 3600 if _last_sunday(y, 3) <= utc < _last_sunday(y, 10) else 0


def local_now():
    """Seconds (MicroPython epoch) in UK local time."""
    u = time.time()
    return u + uk_offset(u)


def parse_hhmm(s):
    h, m = s.split(":")
    return int(h) % 24, int(m) % 60


def hhmm(t):
    lt = time.localtime(t)
    return "%02d:%02d" % (lt[3], lt[4])


# ---------------- hardware ----------------

class Switch3:
    """A MANUAL / OFF / AUTO rocker with its common terminal to GND."""

    def __init__(self, pin_manual, pin_auto, swap_key):
        self.pm = Pin(pin_manual, Pin.IN, Pin.PULL_UP)
        self.pa = Pin(pin_auto, Pin.IN, Pin.PULL_UP)
        self.swap_key = swap_key
        self.state = self._raw()
        self._cand = self.state
        self._count = 0

    def _raw(self):
        m = self.pm.value() == 0
        a = self.pa.value() == 0
        if cfg.get(self.swap_key):
            m, a = a, m
        if m and not a:
            return "MANUAL"
        if a and not m:
            return "AUTO"
        return "OFF"

    def poll(self):
        """Returns the new state after a debounced change, else None."""
        r = self._raw()
        if r == self.state:
            self._count = 0
            return None
        if r != self._cand:
            self._cand, self._count = r, 0
        self._count += 1
        if self._count >= 3:          # stable for 3 polls (~60 ms)
            self.state, self._count = r, 0
            return r
        return None


class Lamp:
    def __init__(self, pin):
        self.pwm = PWM(Pin(pin), freq=1000, duty_u16=0)
        self.level = 0.0
        self.target = 0.0
        self.step = 1.0

    def set(self, on, fade_s=0):
        self.target = (cfg["lamp_brightness"] / 100) if on else 0.0
        diff = abs(self.target - self.level)
        self.step = diff if fade_s <= 0 else max(diff / (fade_s * 50), 0.0002)

    def tick(self):                    # called every 20 ms
        if self.level < self.target:
            self.level = min(self.target, self.level + self.step)
        elif self.level > self.target:
            self.level = max(self.target, self.level - self.step)
        # squared for a natural-looking fade
        self.pwm.duty_u16(int(self.level * self.level * 65535))


pot_sw = Switch3(POT_MANUAL, POT_AUTO, "swap_pot")
lamp_sw = Switch3(LAMP_MANUAL, LAMP_AUTO, "swap_lamp")
lamp = Lamp(LAMP_PWM)
board_led = Pin(BOARD_LED, Pin.OUT, value=1)   # active low

wlan = network.WLAN(network.STA_IF)
time_ok = False
log_lines = []


def log(msg):
    stamp = hhmm(local_now()) if time_ok else "--:--"
    line = "%s %s" % (stamp, msg)
    print(line)
    log_lines.insert(0, line)
    del log_lines[10:]


# ---------------- plug ----------------

def tapo():
    return Tapo(cfg["tapo_ip"], cfg["tapo_email"], cfg["tapo_password"])


def plug(action):
    """action: 'brew' or 'off'. Tries 3 times."""
    if not cfg["tapo_ip"]:
        log("Plug not set up")
        return False
    err = None
    for attempt in range(3):
        try:
            if action == "brew":
                tapo().brew(cfg["brew_minutes"])
                log("Pot on (power off after %d min)" % cfg["brew_minutes"])
            else:
                tapo().set_on(False)
                log("Pot off")
            return True
        except (TapoError, OSError) as e:
            err = e
            time.sleep(1)
    log("Plug failed: %s" % err)
    return False


# ---------------- brewing and ready detection ----------------

# phase: idle | brewing | ready | empty | failed
brew = {"phase": "idle", "id": 0, "start": 0, "ready": 0, "heat": 0, "low": 0, "energy": None, "watts": None}
lamp_off_at = None


def start_brew(source):
    if not plug("brew"):
        brew["phase"] = "failed"
        return False
    now = local_now()
    brew.update(phase="brewing", id=now, start=now, ready=0, heat=0, low=0, watts=None)
    if cfg["armed"]:
        cfg["armed"] = False
        save_config()
    log("Brewing (%s)" % source)
    return True


def stop_brew():
    plug("off")
    if brew["phase"] == "brewing":
        brew["phase"] = "idle"


def coffee_ready():
    global lamp_off_at
    now = local_now()
    brew.update(phase="ready", ready=now)
    log("Coffee ready after %d min" % ((now - brew["start"]) // 60))
    if lamp_sw.state == "AUTO":
        lamp.set(True, cfg["fade_seconds"])
        lamp_off_at = now + cfg["lamp_minutes"] * 60


def watch_brew():
    """Called every 15 s while brewing."""
    now = local_now()
    elapsed = now - brew["start"]
    watts = None
    if brew["energy"] is not False:
        try:
            watts = tapo().power()
        except (TapoError, OSError):
            return                      # try again next time
        brew["energy"] = watts is not None
        brew["watts"] = watts

    if watts is None:                   # plug can't measure power: use the timer
        if elapsed >= cfg["ready_minutes"] * 60:
            coffee_ready()
        return

    if watts >= HEAT_W:
        brew["heat"] += 15
        brew["low"] = 0
    elif watts < COOL_W and brew["heat"] > 0:
        brew["low"] += 1
        if brew["low"] >= 2:
            if brew["heat"] < EMPTY_S:
                plug("off")
                brew["phase"] = "empty"
                log("Heated only %d s – pot may be EMPTY. Switched off." % brew["heat"])
            else:
                coffee_ready()
            return
    if brew["heat"] == 0 and elapsed > 180:
        # never saw it heating (pot switched off at the pot, or very low power): fall back
        if elapsed >= cfg["ready_minutes"] * 60:
            coffee_ready()
    elif elapsed > MAX_BREW_S:
        coffee_ready()


# ---------------- switch behaviour ----------------

def on_pot(state):
    log("Pot switch: " + state)
    if state == "MANUAL":
        start_brew("switch")
    elif state == "OFF":
        stop_brew()
    elif state == "AUTO":
        cfg["armed"] = True             # set to AUTO = pot filled and ready for the alarm
        save_config()
        log("Armed for %s" % next_alarm_text())


def on_lamp(state):
    global lamp_off_at
    log("Lamp switch: " + state)
    lamp_off_at = None
    lamp.set(state == "MANUAL")


# ---------------- alarm ----------------

fired = {}          # local day number -> True once the alarm has been handled


def next_alarm():
    """Local epoch of the next alarm (ignoring skip), or None."""
    if not any(cfg["days"]):
        return None
    now = local_now()
    h, m = parse_hhmm(cfg["alarm"])
    for d in range(8):
        t = time.localtime(now + d * 86400)
        at = time.mktime((t[0], t[1], t[2], h, m, 0, 0, 0))
        if at > now and cfg["days"][t[6]]:
            return at
    return None


def next_alarm_text():
    at = next_alarm()
    if at is None:
        return "no days set"
    t = time.localtime(at)
    txt = "%s %02d:%02d" % (DAY_NAMES[t[6]], t[3], t[4])
    if at // 86400 == cfg["skip_day"]:
        txt += " (skipped)"
    return txt


def check_alarm():
    global lamp_off_at
    now = local_now()
    t = time.localtime(now)
    today = now // 86400
    h, m = parse_hhmm(cfg["alarm"])
    alarm_t = time.mktime((t[0], t[1], t[2], h, m, 0, 0, 0))

    # Only within 2 minutes of the alarm, so a power cut doesn't cause a late brew.
    if cfg["days"][t[6]] and alarm_t <= now < alarm_t + 120 and not fired.get(today):
        fired[today] = True
        if pot_sw.state != "AUTO":
            pass
        elif cfg["skip_day"] == today:
            log("Alarm skipped (skip set)")
        elif cfg["require_fill"] and not cfg["armed"]:
            log("Alarm NOT brewed – pot not confirmed filled")
        else:
            log("Alarm %s" % cfg["alarm"])
            start_brew("alarm")
        if cfg["skip_day"] == today:
            cfg["skip_day"] = -1
            save_config()

    if lamp_off_at and now >= lamp_off_at:
        lamp_off_at = None
        if lamp_sw.state == "AUTO":
            lamp.set(False, 5)
            log("Lamp off")


def status():
    now = local_now()
    at = next_alarm()
    b = brew
    return {
        "time": hhmm(now) if time_ok else None,
        "pot_switch": pot_sw.state,
        "lamp_switch": lamp_sw.state,
        "lamp_on": lamp.target > 0,
        "alarm": cfg["alarm"],
        "days": cfg["days"],
        "next": next_alarm_text(),
        "next_in_s": (at - now) if (at and time_ok) else None,
        "skip_next": bool(at and at // 86400 == cfg["skip_day"]),
        "require_fill": cfg["require_fill"],
        "armed": cfg["armed"],
        "brew_minutes": cfg["brew_minutes"],
        "ready_minutes": cfg["ready_minutes"],
        "brew": {
            "phase": b["phase"],
            "id": b["id"],
            "started_s_ago": (now - b["start"]) if b["start"] else None,
            "ready_s_ago": (now - b["ready"]) if b["ready"] else None,
            "watts": b["watts"],
            "energy": b["energy"],
        },
        "log": log_lines[:5],
    }


def apply_settings(d):
    if "alarm" in d:
        parse_hhmm(d["alarm"])           # raises ValueError if bad
        cfg["alarm"] = d["alarm"]
    if "days" in d:
        cfg["days"] = [1 if x else 0 for x in d["days"]][:7]
    for k in ("brew_minutes", "ready_minutes", "lamp_minutes", "fade_seconds", "lamp_brightness"):
        if k in d:
            cfg[k] = int(d[k])
    if "require_fill" in d:
        cfg["require_fill"] = bool(d["require_fill"])
    if "armed" in d:
        cfg["armed"] = bool(d["armed"])
        if cfg["armed"]:
            log("Armed (from app)")
    if "skip_next" in d:
        at = next_alarm()
        cfg["skip_day"] = (at // 86400) if (d["skip_next"] and at) else -1
        log("Next alarm skipped" if cfg["skip_day"] >= 0 else "Skip cleared")
    fired.clear()
    save_config()


# ---------------- tasks ----------------

async def switch_task():
    while True:
        s = pot_sw.poll()
        if s:
            on_pot(s)
        s = lamp_sw.poll()
        if s:
            on_lamp(s)
        lamp.tick()
        await asyncio.sleep_ms(20)


async def wifi_time_task():
    global time_ok
    network.hostname("coffeemaker")
    wlan.active(True)
    last_sync = None
    while True:
        if not wlan.isconnected():
            board_led.value(1)
            if cfg["wifi_ssid"]:
                print("Connecting to Wi-Fi", cfg["wifi_ssid"])
                wlan.connect(cfg["wifi_ssid"], cfg["wifi_password"])
                for _ in range(40):
                    if wlan.isconnected():
                        break
                    await asyncio.sleep_ms(500)
            if wlan.isconnected():
                log("Wi-Fi OK – http://%s  (or http://coffeemaker.local)" % wlan.ifconfig()[0])
            else:
                await asyncio.sleep(10)
                continue
        if last_sync is None or time.ticks_diff(time.ticks_ms(), last_sync) > 6 * 3600 * 1000:
            try:
                ntptime.settime()
                time_ok = True
                last_sync = time.ticks_ms()
                log("Clock set from internet")
            except OSError:
                pass
        board_led.value(0 if time_ok else 1)
        await asyncio.sleep(15)


async def alarm_task():
    n = 0
    while True:
        if time_ok:
            try:
                check_alarm()
                if brew["phase"] == "brewing" and n % 15 == 0:
                    watch_brew()
            except Exception as e:
                log("Error: %s" % e)
        n += 1
        await asyncio.sleep(1)


# ---------------- web page ----------------

def unquote(s):
    s = s.replace("+", " ")
    out, i = "", 0
    while i < len(s):
        if s[i] == "%" and i + 2 < len(s):
            out += chr(int(s[i + 1:i + 3], 16))
            i += 3
        else:
            out += s[i]
            i += 1
    return out


def parse_form(body):
    form = {}
    for pair in body.split("&"):
        if "=" in pair:
            k, v = pair.split("=", 1)
            form[unquote(k)] = unquote(v)
    return form


PHASE_TEXT = {"idle": "–", "brewing": "Brewing…", "ready": "Ready ☕", "empty": "Stopped – pot may be EMPTY",
              "failed": "Couldn't reach plug"}


def page(msg=""):
    now_txt = hhmm(local_now()) if time_ok else "not set yet"
    days = "".join(
        '<label><input type="checkbox" name="d%d"%s>%s</label> '
        % (i, " checked" if cfg["days"][i] else "", DAY_NAMES[i]) for i in range(7))

    def num(name, label, lo, hi):
        return ('<p>%s <input type="number" name="%s" value="%d" min="%d" max="%d"></p>'
                % (label, name, cfg[name], lo, hi))

    def chk(name, label):
        return '<label><input type="checkbox" name="%s"%s>%s</label><br>' % (
            name, " checked" if cfg[name] else "", label)

    watts = "" if brew["watts"] is None else " (%d W)" % brew["watts"]
    logs = "<br>".join(log_lines) or "–"
    return """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Coffee Maker</title><style>
body{font-family:sans-serif;background:#2b1d14;color:#f3e9dc;margin:0;padding:16px;max-width:520px}
.c{background:#3e2c20;border-radius:12px;padding:14px;margin:12px 0}
input[type=time],input[type=number]{font-size:18px;width:90px}
button{font-size:18px;padding:10px 16px;border:0;border-radius:10px;color:#fff;margin:4px 4px 0 0}
.g{background:#3d8b5a}.r{background:#a8433a}.t{background:#a0522d}small{color:#bfa88f}
label{display:inline-block;margin:4px 8px 4px 0}h1{margin:4px 0}</style></head><body>
<h1>Coffee Maker</h1><b>%s</b>
<div class="c">Time now: <b>%s</b><br>Pot switch: <b>%s</b> &nbsp; Lamp switch: <b>%s</b><br>
Next alarm: <b>%s</b><br>Filled: <b>%s</b><br>Brew: <b>%s%s</b></div>
<div class="c"><form method="post" action="/act">
<button class="g" name="a" value="brew">Brew now</button>
<button class="r" name="a" value="off">Pot off</button>
<button class="t" name="a" value="lamp">Test lamp</button></form></div>
<form class="c" method="post" action="/save">
<p>Alarm <input type="time" name="alarm" value="%s"></p><p>%s</p>
%s%s%s%s%s
<p>%s%s%s</p>
<button class="t">Save</button></form>
<div class="c"><small>%s</small></div></body></html>""" % (
        msg, now_txt, pot_sw.state, lamp_sw.state, next_alarm_text(),
        ("yes" if cfg["armed"] else "not confirmed") if cfg["require_fill"] else "check off",
        PHASE_TEXT.get(brew["phase"], brew["phase"]), watts,
        cfg["alarm"], days,
        num("brew_minutes", "Pot power on for (min)", 1, 120),
        num("ready_minutes", "Ready after (min, if plug can't measure power)", 0, 60),
        num("lamp_minutes", "Lamp stays on for (min)", 1, 240),
        num("fade_seconds", "Lamp fade-in (s)", 0, 600),
        num("lamp_brightness", "Lamp brightness (%)", 1, 100),
        chk("require_fill", "Only brew on the alarm if the pot was confirmed filled"),
        chk("swap_pot", "Swap pot switch MANUAL/AUTO"),
        chk("swap_lamp", "Swap lamp switch MANUAL/AUTO"),
        logs)


def reply(writer, body, ctype):
    writer.write(("HTTP/1.0 200 OK\r\nContent-Type: %s\r\nAccess-Control-Allow-Origin: *\r\n"
                  "Content-Length: %d\r\nConnection: close\r\n\r\n" % (ctype, len(body))).encode())
    writer.write(body)


async def handle(reader, writer):
    try:
        req = await reader.readline()
        method, path = req.decode().split()[:2]
        length = 0
        while True:
            line = await reader.readline()
            if not line or line == b"\r\n":
                break
            if line.lower().startswith(b"content-length:"):
                length = int(line.split(b":")[1])
        body = (await reader.readexactly(length)).decode() if length else ""

        # ----- JSON API for the phone app -----
        if path.startswith("/api/"):
            ok = True
            err = None
            try:
                if path == "/api/set" and method == "POST":
                    apply_settings(json.loads(body or "{}"))
                elif path == "/api/brew" and method == "POST":
                    ok = start_brew("app")
                elif path == "/api/off" and method == "POST":
                    stop_brew()
                elif path != "/api/status":
                    ok, err = False, "unknown"
            except (ValueError, KeyError, TypeError) as e:
                ok, err = False, str(e)
            out = status()
            out["ok"] = ok
            if err:
                out["error"] = err
            reply(writer, json.dumps(out).encode(), "application/json")
            await writer.drain()
            return

        # ----- web page -----
        msg = ""
        if method == "POST" and path == "/save":
            f = parse_form(body)
            try:
                d = {"alarm": f.get("alarm", cfg["alarm"]),
                     "days": [("d%d" % i) in f for i in range(7)],
                     "require_fill": "require_fill" in f}
                for k in ("brew_minutes", "ready_minutes", "lamp_minutes", "fade_seconds", "lamp_brightness"):
                    if k in f:
                        d[k] = f[k]
                apply_settings(d)
                cfg["swap_pot"] = "swap_pot" in f
                cfg["swap_lamp"] = "swap_lamp" in f
                save_config()
                msg = "Saved ✓"
            except ValueError:
                msg = "Couldn't read that – not saved"
        elif method == "POST" and path == "/act":
            a = parse_form(body).get("a")
            if a == "brew":
                msg = "Brewing ✓" if start_brew("web page") else "Couldn't reach the plug"
            elif a == "off":
                stop_brew()
                msg = "Pot off"
            elif a == "lamp":
                lamp.set(True, 0)
                await asyncio.sleep(3)
                lamp.set(lamp_sw.state == "MANUAL" or lamp_off_at is not None, 0)
                msg = "Lamp tested"
        reply(writer, page(msg).encode(), "text/html; charset=utf-8")
        await writer.drain()
    except Exception as e:
        print("web error", e)
    finally:
        writer.close()
        await writer.wait_closed()


async def main():
    print("Coffee maker starting. Pot switch:", pot_sw.state, " Lamp switch:", lamp_sw.state)
    # Lamp follows its switch at power-up. The pot is NOT switched on at power-up,
    # even if its switch is on MANUAL, so a power cut can't start a surprise brew.
    lamp.set(lamp_sw.state == "MANUAL")
    asyncio.create_task(switch_task())
    asyncio.create_task(wifi_time_task())
    asyncio.create_task(alarm_task())
    await asyncio.start_server(handle, "0.0.0.0", 80)
    while True:
        await asyncio.sleep(3600)


asyncio.run(main())
