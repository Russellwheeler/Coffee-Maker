# Coffee maker base – ESP32-C3 SuperMini

MicroPython code that brings the original Russell Hobbs switches back to life.
The pot is powered through the Tapo plug, and the lamp is an LED inside the white cube.

| Switch | MANUAL | OFF | AUTO |
|---|---|---|---|
| **Pot** | Brews now | Pot off | Brews at the alarm time |
| **Lamp** | Lamp on | Lamp off | Fades on when the coffee is ready, then goes off after the set time |

The plug always cuts the power itself after **Pot power on for** minutes.

**Filled check:** an alarm brew only happens if the pot was confirmed filled since the last brew – by
moving the POT switch to AUTO (as you would after filling it) or tapping **Yes, it's filled** on the
phone's bedtime reminder. Turn it off on the web page if you don't want it.

**Skip next:** from the phone app, skips just the next alarm.

**Coffee ready:** with a Tapo P110/P115 (energy monitoring) the base watches the power: heating above
200 W, then below 80 W = ready. If it heated for under 90 seconds the pot was probably empty, so the
base switches it off and the phone warns you. With a P100/P105 it simply waits **Ready after** minutes.
When ready, the lamp fades on (if its switch is on AUTO) and the phone says "Coffee's ready".

**Phone app:** in the app's ⚙ settings, enter the base's IP address. The daily schedule then lives in
the base, and the app shows the switch positions, lets you change the alarm, skip, and mark filled.
At power-up the pot is never switched on, even if its switch is on MANUAL, and a missed alarm (more than 2 minutes late) is skipped.

## Wiring (low voltage only – no mains in the base)

```
Each rocker is MANUAL / OFF / AUTO (on-off-on), with 3 terminals:
  centre (common) terminal  -> GND
  one outer terminal        -> GPIO (MANUAL)
  other outer terminal      -> GPIO (AUTO)

POT switch:    MANUAL -> GPIO3    AUTO -> GPIO4    centre -> GND
LAMP switch:   MANUAL -> GPIO5    AUTO -> GPIO6    centre -> GND

Lamp LED (5 V LED module or short warm-white strip), low-side switched:
  5V  ->  LED +
  LED -  ->  MOSFET drain
  MOSFET source  ->  GND
  GPIO7  ->  220 Ω  ->  MOSFET gate
  gate  ->  100 kΩ  ->  GND   (keeps the lamp off while booting)
  Use a logic-level N-channel MOSFET, e.g. AO3400 or IRLZ44N.

Power: 5 V USB supply into the SuperMini's USB-C (or 5V pin), which also feeds the LED.
```

No resistors are needed on the switches – the ESP32's internal pull-ups are used.
If a switch reads MANUAL when you press it to AUTO, tick **Swap … switch** on the web page.

## Setting up

1. Flash MicroPython for ESP32-C3 (Thonny: Tools → Options → Interpreter → Install MicroPython).
2. Edit `config.json` with your Wi-Fi name and password and the Tapo plug's IP, email and password.
3. Copy `main.py`, `tapo.py` and `config.json` to the board with Thonny.
4. Reset the board. The shell prints the web address; the blue LED lights steadily once Wi-Fi and the time are OK.
5. Open http://coffeemaker.local (or the IP address) on your phone to set the alarm, days and timings.
   The page shows each switch's position live, so you can check the wiring.

The clock is set from the internet and changes for British Summer Time by itself.
