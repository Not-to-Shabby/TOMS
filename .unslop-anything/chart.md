# TOMS web: design chart

- **Platforms:** web (toms_web, React + Vite). Admin app, dark only. The public receipt and card-entry pages share the tokens but are their own scope.
- **Style:** monochrome. Black, white and a gray ramp; one radius (8px); hairlines instead of shadows; two weights (400, 600); tabular figures for numbers; monospace for IDs.
- **Accent:** near-white `#ededed`, only for the primary action, the selected item and focus.
- **Status colour:** red, amber and green only when something really is full, stale, offline or failing.
- **Font:** the system font. Inter was dropped (2026-12-05), which also removes a Google Fonts request.
- **Product:** a live board for a minibus operator's office, used at a desk all day and sometimes on a phone. Character: exact, quiet, a little dry.
- **Signature:** the vehicle ID in monospace, with its data age in tabular figures ("BUS-1 · synced 2 min ago").

## Accepted

- Palette tell (an all-neutral palette): waived by the monochrome style, 2026-12-05.
- `focus-removed` on `components/Modal.tsx`: the dialog panel takes focus only so Escape and Tab start inside it. It is not a control.
- `clickable-div` on the mobile sidebar backdrop (`App.tsx`): a mouse shortcut, `aria-hidden`. The menu button is the keyboard way to close the menu.

## Visits

- 2026-12-05 Fleet Dashboard, tokens, sidebar, dialog.
- 2026-12-06 Icons and leftover cyan: Fleet Manager and Card Registry emoji replaced with lucide icons (MapPin, User, Info); Card Registry filters and Route Builder Confirm/toggles fixed (white text or knob on the near-white accent was unreadable); Route Builder path tabs are neutral with a colour swatch, because path colours are data and match the map lines; the cyan tints left in Card Registry, Audit, Analytics, Conductors and the card row menu are now neutral.
- 2026-12-06 Sign-in screen: a plain form with no card, labels above the fields, 16px inputs, a full-width primary button, the error in words under the fields, and focus back on the password after a refusal. The disabled button is now gray instead of half-faded white.

- 2026-12-25 Route Builder: numbered list beside the map, explicit Add stop, shaping points, undo, unsaved-changes question, shared Modal instead of its own dialog. Path colours stay data. The `Switch` in `components/route` is a real switch button.

## Open

- `Login.tsx` fails `react-refresh/only-export-components`: `loginErrorMessage` is exported beside the component. This was already the case before the restyle.

- Pages other than the Fleet Dashboard and sign-in still have their own layouts (big headers, cards around every section). Each needs its own visit.
- New routes still get the cyan `#00d4ff` as their Primary path colour (RouteBuilder). That colour is saved data and shows on the map, so it was left alone.
- The map basemap (CARTO dark-matter) is a third-party style. It is near-monochrome but not tokenised.
