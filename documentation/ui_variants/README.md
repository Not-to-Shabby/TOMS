# Layouts for the usability survey

Six layouts, switchable in a **debug build** without rebuilding (More → Test layout). A release build has no switch, always shows A and writes no log. Nothing here says one layout is better; the survey decides.

**Nothing here has been checked on a phone.** The pictures in this folder are drawn on a computer (Robolectric native graphics, 720×1640 at 296 dpi) from made-up stops, trips and card numbers. Fonts, system bars and line wrapping on the phone can differ.

| Layout | Differs from A in one way |
| --- | --- |
| A | Nothing: today's layout, and the default. |
| B | Thumb zone: the total and the tap result are at the top; From, To, passenger buttons and Clear are at the bottom, above the tab bar. |
| C | The destination is picked from buttons on Board. |
| D | A "Keep this type" button beside Clear. |
| E | Collect rows are shorter, grouped by destination; "Lost" is behind "⋯". Board is A's. |
| F | Added after the first five, and **differs from A in several ways**: eight stop buttons plus "More stops", a From row for where the passenger boarded, a "Tap card" chip instead of the TAP CARD box, and the fare on one line. Collect is A's. |

While a layout other than A is on, "Layout B" (C to F) is shown on the header line.

## How each behaves

- **B.** The From row and the passenger buttons mirror for the left hand. With no tap yet the result area fills the space between the total and the From row. With a trip card the upper part scrolls if it has to, and scrolls down to the card.
- **C.** Up to **6** stops are all shown, in route order, three to a row. A longer route shows the **5** stops after the boarding stop in list order (wrapping to the start, because the phone does not know the direction of travel) plus **More stops**, which opens the full list. A chosen stop further on takes the fifth place, so the choice is always visible. The buttons mirror for the left hand. The Board scrolls, and follows a tap result down, so the stop buttons can be off screen right after a tap.
- **Why 6:** two rows of three is what fits above the passenger buttons. The real route length is **not confirmed**: the repository has only the pilot example (3 stops, `scripts/pilot-data.example.json`) and the test config (4 stops).
- **D.** While on, the button is filled and reads "✓ Keeping this type", and the line under the total ends "· kept". It turns off on: Clear, any passenger button, another layout, shift end and shift start. A refused tap leaves it on. Changing the destination leaves it on. It cannot be turned on with no passengers.
- **E.** Money still owed comes first, then paid cards to be returned, each grouped by destination, so one destination can have two headings. Buttons are on the thumb side. "Lost" appears on the far side after "⋯" and still asks before it does anything.

- **F.** A three by three grid whose last place is always **More stops**, which opens the full list. Up to **8** stops are all shown; a longer route shows **8** of them, chosen the same way as C. The From row opens the stop list, with "Use <nearest stop>" beside it. A tap's result (trip card, refusal, waiting for GPS) appears at the top in place of the chip. The stop buttons and the From row mirror for the left hand.

## The usability log

One row per card tap **on Board**, only in a build with the switch. CSV columns: `layout, app_version, tap_time, seconds_since_first_press, button_presses, clear_used, result`.

- `result` is `started`, `existing` (the card was already on a trip) or `refused`. A tap that did not start a trip keeps its presses, which carry into the next tap.
- A press is a passenger button, Clear, a stop choice (in the list, opening and picking are two), More stops, the From row, "Use <stop>", or Keep this type. The trip card's Paid/Calc/Lost are not counted.
- No card UID, card id, trip id, name, vehicle, stop or location. The file stays in the app's private storage and leaves the phone only through **Export usability log (CSV)** on More. It is never cleared by the app; clearing the app's data deletes it.

## Practice boardings and real data

**A test boarding is not marked as a test in any way.** On an enrolled phone it uploads like any other: `trip_created` (card UID and id, stops, fare, discount, GPS, shift), `card_state_changed` when paid or returned, `shift_started` / `shift_ended`, `fare_written_off`, and `device_status` heartbeats. The server takes the vehicle from the enrolment, and the revenue and trip views count these trips.

What does **not** keep them off the real server:

- A separate **test vehicle** on the real server: the trips still upload and still count in fleet-wide totals.
- Practising with no token or no server address: the events **stay queued on the phone** and upload once the phone is enrolled.

Smallest safe way with no server change (**proposed, not tried**): run a **practice server** (the backend on a laptop) with its own vehicle, route, fares and the survey cards, and enrol the survey phone only there. The debug build already allows HTTP and starts at `http://127.0.0.1:3000` (`adb reverse tcp:3000 tcp:3000`). Before the phone goes back to real work, **clear the app's data** (this erases the queue, the token and the log, so export the log first) and enrol again; it gets a new Device ID. A second phone kept for the survey avoids the switching.

## Sources for the placement choices

- Android Accessibility Help, [Touch target size](https://support.google.com/accessibility/android/answer/7101858): at least 48×48 dp, 8 dp or more apart. Android developers, [Compose accessibility defaults](https://developer.android.com/develop/ui/compose/accessibility/api-defaults): minimum 48 dp. Every control added here is at least `TouchTarget` (64 dp, about 10 mm), except the From row, which is as small as it is in A.
- Parhi, Karlson and Bederson, "Target size study for one-handed thumb use on small touchscreen devices", MobileHCI '06, [doi 10.1145/1152215.1152260](https://doi.org/10.1145/1152215.1152260) ([summary](https://www.cs.umd.edu/hcil/trs/2006-11/2006-11.htm)): recommends at least 9.2 mm for single taps and 9.6 mm for tap sequences. 20 right-handed people, standing, with a PDA; not on a moving vehicle.
- Hoober, ["How Do Users Really Hold Mobile Devices?"](https://www.uxmatters.com/mt/archives/2013/02/how-do-users-really-hold-mobile-devices.php), UXmatters 2013: of 780 observed people touching their screens, 49% used one hand (67% of those the right thumb). The author later asked readers to **ignore the article's thumb-reach drawings**, and reports people are more accurate near the centre than at edges.
- Bergstrom-Lehtovirta and Oulasvirta, "Modeling the functional area of the thumb on mobile touchscreen surfaces", CHI '14, [doi 10.1145/2556288.2557354](https://doi.org/10.1145/2556288.2557354): that the thumb's comfortable area can be modelled. Only the record was retrieved, not the paper, so its findings are **not confirmed** here.
- **Not confirmed:** that the bottom of this phone is easier to reach for these conductors (B); that buttons beat a list for stops (C); that a lock helps or causes wrong fares (D); that grouping by destination helps collecting (E); any effect of a moving vehicle; any Material Design guidance on bottom placement (not retrieved).
