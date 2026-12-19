# Russell Hobbs coffee maker base – ESP32-C3 SuperMini, MicroPython.
#
# The two rocker switches work as they were designed to:
#   POT  switch:  MANUAL = brew now   OFF = pot off   AUTO = brew at the alarm time
#   LAMP switch:  MANUAL = lamp on    OFF = lamp off  AUTO = lamp comes on when the coffee is ready
#
# The pot is powered through a Tapo P100/P105 plug; the lamp is an LED in the
# white cube, driven through a MOSFET. Settings are changed on a web page:
# http://coffeemaker.local (or the IP address shown in Thonny's shell).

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

CONFIG_FILE = "config.json"
DEFAULTS = {
    "wifi_ssid": "", "wifi_password": "",
    "tapo_ip": "", "tapo_email": "", "tapo_password": "",
    "alarm": "07:00",
    "days": [1, 1, 1, 1, 1, 1, 1],     # Mon … Sun
    "brew_minutes": 20,                # plug cuts the power after this
    "ready_minutes": 10,               # how long after the alarm the coffee is ready
    "lamp_minutes": 30,                # how long the lamp stays on in AUTO
    "fade_seconds": 60,                # lamp fade-in time in AUTO
    "lamp_brightness": 100,            # percent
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


def save_config(cfg):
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
        self.step = diff if fade_s <= 0 else max(diff / (fade_s * 20), 0.0005)

    def tick(self):                    # called every 50 ms
        if self.level < self.target:
            self.level = min(self.target, self.level + self.step)
        elif self.level > self.target:
            self.level = max(self.target, self.level - self.step)
        # squared for a natural-looking fade
        self.pwm.duty_u16(int(self.level * self.level * 65535))

    @property
    def is_on(self):
        return self.target > 0


pot_sw = Switch3(POT_MANUAL, POT_AUTO, "swap_pot")
lamp_sw = Switch3(LAMP_MANUAL, LAMP_AUTO, "swap_lamp")
lamp = Lamp(LAMP_PWM)
board_led = Pin(BOARD_LED, Pin.OUT, value=1)   # active low

wlan = network.WLAN(network.STA_IF)
time_ok = False
log_lines = []


def log(msg):
    stamp = "--:--"
    if time_ok:
        t = time.localtime(local_now())
        stamp = "%02d:%02d" % (t[3], t[4])
    line = "%s %s" % (stamp, msg)
    print(line)
    log_lines.insert(0, line)
    del log_lines[8:]


# ---------------- plug ----------------

def tapo():
    return Tapo(cfg["tapo_ip"], cfg["tapo_email"], cfg["tapo_password"])


def plug(action):
    """action: 'brew' or 'off'. Tries 3 times."""
    if not cfg["tapo_ip"]:
        log("Plug not set up")
        return False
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


# ---------------- switch behaviour ----------------

def on_pot(state):
    log("Pot switch: " + state)
    if state == "MANUAL":
        plug("brew")
    elif state == "OFF":
        plug("off")
    # AUTO: armed – brews at the alarm time


lamp_off_at = None


def on_lamp(state):
    global lamp_off_at
    log("Lamp switch: " + state)
    lamp_off_at = None
    lamp.set(state == "MANUAL")


# ---------------- alarm ----------------

fired = {}          # event name -> local day number it last fired


def check_alarm():
    global lamp_off_at
    now = local_now()
    t = time.localtime(now)
    today = now // 86400
    h, m = parse_hhmm(cfg["alarm"])
    alarm_t = time.mktime((t[0], t[1], t[2], h, m, 0, 0, 0))
    ready_t = alarm_t + cfg["ready_minutes"] * 60
    day_on = cfg["days"][t[6]]

    # Brew: only within 2 minutes of the alarm, so a power cut doesn't cause a late brew.
    if day_on and alarm_t <= now < alarm_t + 120 and fired.get("brew") != today:
        fired["brew"] = today
        if pot_sw.state == "AUTO":
            log("Alarm %s – brewing" % cfg["alarm"])
            plug("brew")

    # Lamp: comes on when the coffee should be ready.
    if day_on and ready_t <= now < ready_t + 120 and fired.get("lamp") != today:
        fired["lamp"] = today
        if lamp_sw.state == "AUTO":
            log("Coffee ready – lamp on")
            lamp.set(True, cfg["fade_seconds"])
            lamp_off_at = now + cfg["lamp_minutes"] * 60

    if lamp_off_at and now >= lamp_off_at:
        lamp_off_at = None
        if lamp_sw.state == "AUTO":
            lamp.set(False, 5)
            log("Lamp off")


def next_alarm_text():
    if not any(cfg["days"]):
        return "no days set"
    now = local_now()
    h, m = parse_hhmm(cfg["alarm"])
    for d in range(8):
        t = time.localtime(now + d * 86400)
        at = time.mktime((t[0], t[1], t[2], h, m, 0, 0, 0))
        if at > now and cfg["days"][t[6]]:
            return "%s %02d:%02d" % (DAY_NAMES[t[6]], h, m)
    return "none"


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
    while True:
        if time_ok:
            try:
                check_alarm()
            except Exception as e:
                log("Alarm error: %s" % e)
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


def page(msg=""):
    t = time.localtime(local_now())
    now_txt = "%02d:%02d" % (t[3], t[4]) if time_ok else "not set yet"
    days = "".join(
        '<label><input type="checkbox" name="d%d"%s>%s</label> '
        % (i, " checked" if cfg["days"][i] else "", DAY_NAMES[i]) for i in range(7))

    def num(name, label, lo, hi):
        return ('<p>%s <input type="number" name="%s" value="%d" min="%d" max="%d"></p>'
                % (label, name, cfg[name], lo, hi))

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
Next alarm: <b>%s</b></div>
<div class="c"><form method="post" action="/act">
<button class="g" name="a" value="brew">Brew now</button>
<button class="r" name="a" value="off">Pot off</button>
<button class="t" name="a" value="lamp">Test lamp</button></form></div>
<form class="c" method="post" action="/save">
<p>Alarm <input type="time" name="alarm" value="%s"></p><p>%s</p>
%s%s%s%s%s
<p><label><input type="checkbox" name="swap_pot"%s>Swap pot switch MANUAL/AUTO</label><br>
<label><input type="checkbox" name="swap_lamp"%s>Swap lamp switch MANUAL/AUTO</label></p>
<button class="t">Save</button></form>
<div class="c"><small>%s</small></div></body></html>""" % (
        msg, now_txt, pot_sw.state, lamp_sw.state, next_alarm_text(),
        cfg["alarm"], days,
        num("brew_minutes", "Pot power on for (min)", 1, 120),
        num("ready_minutes", "Coffee ready after (min)", 0, 60),
        num("lamp_minutes", "Lamp stays on for (min)", 1, 240),
        num("fade_seconds", "Lamp fade-in (s)", 0, 600),
        num("lamp_brightness", "Lamp brightness (%)", 1, 100),
        " checked" if cfg["swap_pot"] else "", " checked" if cfg["swap_lamp"] else "",
        logs)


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
        msg = ""
        if method == "POST" and path == "/save":
            f = parse_form(body)
            try:
                parse_hhmm(f.get("alarm", cfg["alarm"]))
                cfg["alarm"] = f.get("alarm", cfg["alarm"])
                cfg["days"] = [1 if ("d%d" % i) in f else 0 for i in range(7)]
                for k in ("brew_minutes", "ready_minutes", "lamp_minutes", "fade_seconds", "lamp_brightness"):
                    if k in f:
                        cfg[k] = int(f[k])
                cfg["swap_pot"] = "swap_pot" in f
                cfg["swap_lamp"] = "swap_lamp" in f
                save_config(cfg)
                fired.clear()
                msg = "Saved ✓"
            except ValueError:
                msg = "Couldn't read that – not saved"
        elif method == "POST" and path == "/act":
            a = parse_form(body).get("a")
            if a == "brew":
                msg = "Brewing ✓" if plug("brew") else "Couldn't reach the plug"
            elif a == "off":
                msg = "Pot off ✓" if plug("off") else "Couldn't reach the plug"
            elif a == "lamp":
                lamp.set(True, 0)
                await asyncio.sleep(3)
                lamp.set(lamp_sw.state == "MANUAL" or lamp_off_at is not None, 0)
                msg = "Lamp tested"
        html = page(msg).encode()
        writer.write(("HTTP/1.0 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                      "Content-Length: %d\r\nConnection: close\r\n\r\n" % len(html)).encode())
        writer.write(html)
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
