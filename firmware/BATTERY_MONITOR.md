# Battery monitor (INA219)

An optional current sensor for the Return Machine, used as a bench and field measuring tool for the
battery-life table. It is **not** a battery gauge and it is **not** in the product build.

Nothing in this file was run on a board. Every "reads" below is what the code and the datasheet say it will
do; the checklist at the end is what the bench has to confirm.

## Why a second battery path exists

`battery_read()` (`src/battery.c`) still reports "not measurable": GPIO1 is reserved for a divider that was
never wired (`HW_NOTES.md`). The heartbeat's `battery_pct` / `battery_mv` fields are therefore `0xFF` / `0`
and are **unchanged by this feature**. The INA219 reading sits **beside** them and feeds diagnostics only:
the read-only diag command `09`, a console line, and the diagnostic app's Power view. It does not replace the
GPIO1 hook, and it does not touch the heartbeat or `card_read` layouts. If a battery percentage is wanted
later, a fuel-gauge chip (MAX17048, BQ27xxx) is the right tool and is a possible follow-up for the product;
this monitor deliberately has **no percent-of-charge estimate**.

## Wiring

```
 cell +  ──►  INA219 Vin+  ──[ 0.1 ohm shunt ]──  Vin-  ──►  charge/boost module BAT+
 cell -  ─────────────────────────────────────────────────►  module BAT-  (common ground)

 INA219  Vcc = 3.3 V rail     GND = common     SDA = GPIO2     SCL = GPIO7     A0 = A1 = GND  -> 0x40
```

* The shunt is in series on the cell's **plus lead**, between the cell and the charge module's battery pins:
  Vin+ on the cell side, Vin- on the module side (the breakout board's own 0.1 ohm resistor).
* SDA GPIO2 and SCL GPIO7 are the PN532's bus (`I2C0`). The overlay (`app.overlay`) and the netlist
  (`return-machine-v2-netlist.txt`: `ESP_TO_RFID_SDA` / `ESP_TO_RFID_SCL`) agree: no difference found.
* The PN532 answers at 0x24, the INA219 at 0x40 (A0 = A1 = GND, datasheet Table 1). No other device is on the
  bus (the LCD is SPI), so there is no address clash.
* **The INA219's own draw is counted.** Its Vcc is the 3.3 V rail, so its supply current (datasheet: 0.7 mA
  typical, 1 mA max, continuous; 6 uA typical, 15 uA max, power-down) is drawn from the very cell it measures
  and shows up in every reading. That figure is **not measured by us**. Use the `CONFIG_TOMS_INA219_POWER_DOWN`
  bench step below to find out what it is on the real board.
* The bus voltage is measured at Vin- (the module side) against ground, so it reads the cell voltage **minus**
  the drop across the shunt (current x 0.1 ohm; 100 mA is 10 mV).

## Sign convention

Current **into the cell** (charging) reads **negative**; current out of the cell (discharging) reads positive.
That follows from which side the cell is on (Vin+). **Unverified until the bench check** (checklist item 5).
If it turns out the other way round, swap Vin+ and Vin- on the breakout, or change the sign in the app's
display; do not change the firmware's arithmetic.

## What is read, and the units on the wire

| Quantity | Unit | Type | Source |
| --- | --- | --- | --- |
| Bus voltage | mV | unsigned 16-bit | bus register `>> 3`, 4 mV per count (datasheet 8.5.1) |
| Current | 0.1 mA | signed 16-bit, saturating at +-32767 | current register, 1 count = 0.1 mA with the calibration below |
| min / max / average | 0.1 mA | signed 16-bit | over the last 60 samples |
| Charge counter | uAh | signed 32-bit, saturating | the current times the real time between samples |
| Samples | count | unsigned 16-bit, saturating | good samples since boot |

The charge counter is a **signed** counter since boot (charging counts down, discharging up). It drifts (it
integrates a number with an offset error, see below), and it **resets at power-up**; the machine has no
non-volatile place to keep it. A gap longer than 5 s between good samples is not integrated across.

## Range choice (justified)

| Setting | Value | Why |
| --- | --- | --- |
| Shunt | 0.1 ohm (the breakout's resistor) | given |
| PGA | /8, +-320 mV | 320 mV / 0.1 ohm = **+-3.2 A**. A 5 V / 1 A load behind a boost module is about 1.5 A from the cell; a 1 A charger is 1 A into it. A smaller range (+-1.6 A at /4) would saturate on a start-up surge; the 3.2 A end is the datasheet's reset default and the usual choice. |
| Bus range | 16 V (BRNG = 0) | the cell is at most 4.2 V; both ranges have the same 4 mV LSB, so the 32 V range buys nothing here |
| Current LSB | 100 uA (0.1 mA) | `Current_LSB = max expected / 2^15` (datasheet Eq. 2): 3.2 A / 32768 = 97.7 uA, rounded **up** to 100 uA so the register never overflows |
| Calibration | `Cal = trunc(0.04096 / (100e-6 x 0.1)) = 4096` (`0x1000`) | datasheet Eq. 1; bit 0 of the register is void. With this value the current register equals the shunt register, one count = 10 uV = 0.1 mA |
| ADC | 12-bit, 128-sample averaging on both channels (68.1 ms each, ~136 ms per cycle) | a boost converter draws pulsed current; the longest averaging gives the steadiest number at a 1 Hz sample rate. It only adds latency |
| Mode | shunt and bus, continuous | |

Resolution: 0.1 mA per count is far finer than the part's accuracy. Datasheet error (25 C): current
+-0.2 % typical, +-0.5 % max (INA219A); shunt offset +-40 uV typical at /8, +-200 uV max (+-100 uV for the B grade),
which is **+-0.4 mA typical, +-2 mA max** on a 0.1 ohm shunt. At the low currents a sleeping Return Machine draws
(tens of mA) that offset is a visible fraction of the reading; calibrate it out with the bench steps.

## Why this does not use Zephyr's in-tree INA219 driver

Zephyr has one (`drivers/sensor/ti/ina219`, `ti,ina219`). I compared v4.2.0 and v4.5.0: the register code is the
same in both (v4.5.0 adds a shunt-voltage channel and drops a sign-handling workaround). The checked-out
workspace is on 4.5.0 although the older notes say 4.2.0. I did not use it, for these reasons:

1. **Its calibration constant is ten times smaller than the datasheet's.** `INA219_SCALING_FACTOR 4096000`
   divides a shunt in milliohm and an LSB in microamp, which should be `40960000` to match Eq. 1:

   | Inputs | Datasheet Eq. 1 | In-tree driver | Ratio |
   | --- | --- | --- | --- |
   | 2 mohm shunt, 1 mA LSB (the datasheet's own worked example, 9.2.2) | 20480 (`0x5000`) | 2048 | 10 |
   | 100 mohm shunt, 100 uA LSB (this project) | 4096 | 409 | 10 |

2. **The reported ampere value mostly hides it.** The driver's `channel_get` multiplies the register by
   `lsb x 1e-5`, which is ten times the nominal LSB, so the two factors of ten cancel. Worked through for 0.5 A on
   this project's shunt: true 0.5000 A, the in-tree driver reports 0.4993 A (the register holds 499 counts where
   it could hold 5000), mine reads 0.5000 A. So the damage is **a tenth of the register's resolution and a 0.14 %
   error from truncating 409.6**, not a wrong number in amperes. That is a smaller finding than "ten times off",
   and it is the honest one. "Not confirmed": whether the upstream constant is a deliberate scaling I misread; the
   arithmetic is from the datasheet and the driver source, not from a part.
3. It waits in an unbounded loop for the conversion-ready bit (`while (!CNVR) { read; k_sleep }`,
   `ina219.c:137`), so a part that never signals ready would spin for ever in whoever called it.
4. It needs `double` arithmetic (`sensor_value_from_double`), and returns no overflow or error state beyond a
   log line.

The part is therefore driven by `lib/toms_core/src/ina219.c` through two register accessors, and the devicetree
node uses its own compatible `toms,ina219-shunt` so the in-tree driver does **not** bind to it (it would otherwise
write its calibration over ours).

## How a missing or failing part is handled

* **Not fitted** (the 0x40 write is not acknowledged): status "not fitted"; one NACKed transfer every 60 s
  (`TOMS_INA_REPROBE_MS`), never a loop. A device that answers but does not read back the reset value `0x399F`
  is also "not fitted".
* **Read error**: after 3 failed samples in a row (`TOMS_INA_ERR_LIMIT`) the status is "read error", sampling
  slows to once every 10 s (`TOMS_INA_BACKOFF_MS`) and the charging flag stops changing. The last good
  numbers stay readable; the charge counter does not integrate across the outage.
* **Overflow bit** set in the bus register (datasheet 8.6.3.2: "current and power data may be meaningless"):
  the sample is discarded. **Conversion not ready**: not a sample, not an error. **Calibration lost** (the
  register no longer reads what we wrote, e.g. after a brown-out): the sample is refused and the calibration
  and configuration are written again.
* None of this can delay a card read, the BLE link, the watchdog feed or the read log:
  * sampling runs in its **own** thread at the lowest application priority
    (`K_LOWEST_APPLICATION_THREAD_PRIO`), below NFC, display, BLE and the watchdog thread;
  * each INA219 transfer is **one complete I2C transaction** (`i2c_write_read` or a 3-byte write). The ESP32
    I2C driver serialises whole transfers with its own semaphore (`i2c_esp32.c`, `transfer_sem`, taken around the
    entire `i2c_transfer()` call: Zephyr v4.2.0 line 658, v4.5.0 line 743), so the PN532 and the INA219 are never
    on the wire at once, and a PN532 transfer that arrives meanwhile waits for **one** INA219 transfer, never a
    whole sample;
  * the sampler takes **no lock of ours** and holds nothing between transfers. The diag command and the console
    read a copy (`pub`) made after each step under a mutex held for microseconds, never across the bus.
* The PN532 code itself is unchanged and has **no** application-level bus lock (only `irq_sem`). The two
  threads that call it (the NFC thread and, for diag `04`, the Bluetooth RX thread) were already able to
  interleave PN532 commands; that existing hazard is not touched here and is not made worse. The wait a card
  read sees behind one INA219 transfer is about 125 us of bus time for a register read at 400 kHz (50 bit-times,
  computed from the protocol, **not measured**), plus whatever the driver adds for interrupts and its semaphore.

## Named constants (all UNMEASURED: first guesses to be tuned on the bench)

| Constant | Value | Meaning | How it was chosen |
| --- | --- | --- | --- |
| `SAMPLE_PERIOD_MS` (`power_mon.c`) | 1000 | sample once a second | the chip averages ~136 ms per cycle, so faster only re-reads the same value; 3 short transfers a second is a tiny share of the bus |
| `TOMS_INA_WINDOW` | 60 | samples in min / max / average | one minute at 1 Hz |
| `TOMS_INA_CHG_ON_01MA` | -500 (-50 mA) | charging starts when the current stays at or below this | a guess: above the sleeping draw, well below a real charger |
| `TOMS_INA_CHG_OFF_01MA` | -200 (-20 mA) | charging ends when the current stays above this | hysteresis band of 30 mA so noise at either level cannot flip it |
| `TOMS_INA_CHG_HOLD_MS` | 3000 | each change has to hold this long | longer than the chip's ~136 ms cycle and a few load pulses |
| `TOMS_INA_MAX_GAP_MS` | 5000 | the longest gap the charge counter integrates across | five sample periods |
| `TOMS_INA_ERR_LIMIT` | 3 | failed samples in a row before "read error" | |
| `TOMS_INA_BACKOFF_MS` / `TOMS_INA_REPROBE_MS` | 10000 / 60000 | retry spacing after an error / when not fitted | |

## Turning it on

* **Product build: off.** `CONFIG_TOMS_INA219` defaults to `n`. With it off the image is the one built before the
  option existed: same size, same behaviour (the binary differs from the build of `main` only in the compile
  timestamp string and the image checksum byte; checked, see the PR).
* **Dev-mode build: on.** `prj_dev.conf` sets `CONFIG_TOMS_INA219=y`
  (`west build ... -- -DEXTRA_CONF_FILE=prj_dev.conf`).
* `CONFIG_TOMS_INA219_CONSOLE` (default y when the monitor is on): one plain line per second on the console:

  `INA ok mv=3984 i=-123.4mA chg=1 min=-130.2 max=-100.0 avg=-118.9 q=-45uAh n=42`

  Numbers and fixed words only (`not-fitted`, `ok`, `read-error`, `powered-down`). No card UID, bond or key
  is anywhere near it. It is not printed while the part is "not fitted".
* `CONFIG_TOMS_INA219_POWER_DOWN`: holds the chip in power-down (MODE = 000) for the self-draw step.

## Bench steps (all open; none done)

1. **I2C scan** with the INA219 fitted: addresses 0x24 and 0x40 both answer; unplug the INA219 and 0x24 still does.
2. **Voltage**: the INA219 voltage against a multimeter at the cell. Expect it to read a few mV low (the drop across
   the shunt); note the offset.
3. **Current at two loads**: a multimeter in series (current mode) with the load at, say, a sleeping and a busy
   state. Compare. Use the two points to find the offset and the gain error; if needed adjust the calibration
   register (datasheet Eq. 6) or subtract the offset in the log.
4. **Own draw**: build with `CONFIG_TOMS_INA219_POWER_DOWN=y`, measure the battery current (multimeter), then
   build without it and compare. The difference is the INA219's own contribution (expected ~0.7 mA).
5. **Sign**: plug the charger in; the current should go **negative** and the flag should set after 3 s.
   Unplug: positive again, flag clears after 3 s.
6. **Flicker**: watch `chg=` on the console for a minute at the charge-end taper; it must not toggle.
7. **100 card reads** end to end with the INA219 sampling: no new errors, no dropped reads, no change in the
   read-log counters.
8. **PN532 with the INA219 unplugged**: reads still work, the console shows nothing, `09` answers "not fitted".
9. **Diagnostic app**: the Power view and the CSV on the real machine.
10. **Product build**: built without `CONFIG_TOMS_INA219`, same size and behaviour as before.

## The diag command and the diagnostic app

`09` is read-only and follows the bench pattern of `01`-`04` (it needs a diagnostic session, the machine's local
diagnostic mode or a dev build, not a signature); the reply holds numbers only, no key, bond or card data. The
bytes are in `PROTOCOL.md` section 9. The diagnostic app's Power view (`toms_android/ota`) shows the reading and
writes a CSV (`time_ms,mv,current_0.1ma`, only readings with data) to `Download/`.

## Not done, on purpose

* A percent-of-charge estimate (a battery gauge chip, MAX17048 or BQ27xxx, is the product answer).
* Anything in the heartbeat or `card_read`: unchanged, byte for byte.
* The LCD: no power screen.
