# Visit: Fleet Dashboard, monochrome (2026-12-05)

**Scope:** the Fleet Dashboard (`/`), the shared tokens (`index.css`), the dialog (`Modal.tsx`) and the sidebar (`App.tsx`). Other pages only pick up the new token values.

**Score before:** 9/24 (Task path 2 · Truth 1 · Native fit 2 · States 1 · Access 2 · Specificity 1).

**Score after (my judgement):** 19/24 (Task path 3 · Truth 4 · Native fit 3 · States 3 · Access 3 · Specificity 3).

## What changed

- **Truth:**
  - "Live Connection Active" used to be hard-coded. The page now shows the socket's real state: Connecting / Live / Reconnecting / Not live.
  - A failed load used to read as "No active vehicles". It now shows an error with Try again, and the figures show dashes instead of zeros.
  - The seat panel used to draw `max_capacity` "Empty" seats, because the server's `seat_map` is always null. It now shows the real fields and says that seats are not recorded one by one.
- **Task path:**
  - Vehicles are one list, with those that need someone first: full, then no upload for 10 minutes or more, then the rest, then parked.
  - A "Need attention" figure shows how many.
- **Access:**
  - Vehicle rows and map markers are real `<button>`s with names. Before, they were a clickable `div` and a DOM `div` with `onclick`.
  - The panel uses the shared dialog (Escape closes it, and its close button has a name).
  - The sidebar links close the mobile menu themselves, instead of a click handler on the container.
- **Monochrome:**
  - Status colour appears only for full, stale, offline or failing.
  - Revenue is no longer amber and the active count is no longer green.
  - Gone: glow, hover lift, emoji (in the feed text and the conductor icon), tracked-caps pills, the undefined `fadeIn`, and `Math.random` IDs.
- **Layout:**
  - The figures sit in one strip divided by hairlines, two by two on a phone.
  - The rows use a CSS grid and a container query, so the columns line up down the list and wrap to the panel's own width.

The data flow is unchanged: the same `/fleet/status` read, the same socket events, and the same marker rules (Active vehicles with a position).

## Checked

- `tsc -b` clean.
- ESLint clean on the changed files.
- vitest: 373/373, including 10 new dashboard tests and 3 mutation checks (a hard-coded live link, a swallowed load error, an unsorted list), each of which was caught.
- `npm run build` passes.
- Detector: 42 hits before, 31 after. On the changed files only two remain, both accepted in the chart.
- Screenshots of a local preview with a made-up fleet API: 1280, 768, 375 and 1920 wide, the detail panel, and the failed-load state. No horizontal scroll at 375. Keyboard check: Enter opens a row's panel, Escape closes it, and the focus ring is visible.

## Not checked

- Against the real server or a live socket. The "Live" state was only exercised in tests.
- 200% zoom, reduced motion in a real browser, and Lighthouse.
- The pages outside the scope after the token change. They should be glanced at (Login, Card Registry, Route Builder, Analytics, Audit, Conductors, Phones, Return Machines, Fleet Manager, Fares, the card designer, and the public receipt and card-entry pages).
