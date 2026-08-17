# Phase 2 — Notifications

**Goal:** every iPhone notification appears on the watch within 2 seconds,
priority-ranked, and dismissible from the wrist.
**Status:** current · **Depends on:** Phase 1 · **Milestone tag:** `phase-2-notifications`
**Reference:** [`ADR-002`](../adr/ADR-002-ancs-watch-consumer.md) (the
architecture), `docs/spikes/ancs-spike-README.md` + `spikes/ancs-consumer-android/`
(the proven prototype), the agent's `/classify` endpoint.

> **This spec was rewritten.** The original drafted P2-001 as an "ANCS reader on
> iOS", which cannot exist: iOS gives third-party apps no device-wide
> notification access, and ANCS makes the iPhone the GATT *server* and the
> accessory the *client*. ADR-002 replaced it with **the watch as ANCS
> consumer** — validated on real hardware. Read ADR-002 before starting.

## What changed, and what it means for this phase

The notification path **does not use the custom FuseMind service at all**. The
watch bonds to the iPhone at the OS level, consumes ANCS directly, classifies
on-device, renders, and dismisses via the ANCS Control Point. The iPhone app is
not in this loop and never sees notification text.

Consequences to hold in your head while building:

- The watch runs **two GATT roles simultaneously** — server for the FuseMind
  custom service (Phase 1), client for ANCS. Keep them in separate components.
- **Android allows exactly one GATT operation in flight.** The spike failed
  until every op (MTU, discovery, descriptor write, Control Point write) went
  through a single-op queue completing on its callback. The production consumer
  **must** do the same. This is the single biggest implementation trap.
- ANCS characteristics require a **bonded/encrypted** link, and the user must
  allow notification sharing on the iPhone. Unbonded reads drop the link.
- Classification happens **watch-side**: the watch calls the agent's `/classify`
  directly over its own network, with a local heuristic fallback (golden rule #4).

### 🔒 Hard rule: never log notification content

The spike logs every title and message to logcat. Reviewing one session's output
showed it had captured **Amazon one-time passcodes, 2FA codes, caller phone
numbers, and bank messages** in plaintext — readable by anything with adb access.

Notification content is the most sensitive data FuseMind will ever handle. The
production consumer must **never** log titles or bodies, at any log level, in any
build. Log the notification UID, category, and app identifier only. Treat a
notification body the same way the project treats an API key (golden rule #5):
it does not go in logs, crash reports, or analytics. This also applies to
anything the watch sends to the agent — send what classification needs and no
more, and never persist bodies beyond what the UI requires.

---

## P2-000 — ANCS link stability (investigation: DONE — gate moved into P2-001)

**Status:** no longer a blocker. Two hypotheses were tested on hardware and both
disproven; the remaining verification cannot be done with the spike, so the
stability gate moves to P2-001's acceptance. Recorded here so nobody re-runs
these experiments.

Four sessions measured, Watch 6 ↔ bonded iPhone:

| Session | Conditions | Lifetime | Disconnect |
|---|---|---|---|
| A | Phase-1 server up, iPhone subscribed | 43 s | `status=0` (clean/local) |
| B | same | 22 s | `status=19` = `GATT_CONN_TERMINATE_PEER_USER` (iPhone hung up) |
| C | Phase-1 server stopped at ANCS connect | **11+ min, no drop** | — |
| D | ANCS connected *after* iPhone subscribed | **105 s+, no drop** | — |

**Hypotheses tested and DISPROVEN — do not re-run:**
1. ~~Steady-state coexistence of both GATT roles kills ANCS.~~ Disproven by C→D:
   with the link healthy, the iPhone subscribing to the custom service did not
   drop it (120 s observed).
2. ~~Connection order matters (ANCS must connect before the custom service).~~
   Disproven by D: ANCS connected *while* the iPhone was already subscribed and
   survived.

**Most likely remaining explanation (unproven):** A and B ran during heavy BLE
churn — repeated APK reinstalls and app force-stops within minutes. Sessions C
and D ran after things settled. Treat the early drops as environmental until
evidence says otherwise.

**Why this cannot be closed with the spike:** the acceptance test is a 30-minute
soak, and the spike has no foreground service — it dozes and dies at the screen
timeout, producing a false "drop". The instrument cannot run the experiment.
Build the production consumer (with foreground service + reconnect) and soak
*that*. The gate now lives in P2-001's acceptance criteria.

**Carry forward regardless of cause:** the link *will* drop sometimes, and
`status=19` proves iOS will hang up on its own. Reconnect-with-backoff is
mandatory, not optional.

## P2-001 — Wear OS ANCS consumer: bond, subscribe, receive
**Where:** `watch-adapters/wear-os/app/.../ancs/` (new package).
**Do:** Port the proven spike (`spikes/.../Ancs.kt`, `AncsGattClient.kt`) into the
production app as a real component: connect to the bonded iPhone, discover ANCS
`7905F431-B5CE-4E99-A40F-4B1E122D00D0`, subscribe to the Notification Source,
and decode the 8-byte tuples (EventID, EventFlags, CategoryID, CategoryCount,
NotificationUID). Serialize every GATT operation through a single-op queue.
Own its lifecycle independently of the Phase-1 GATT server.

**Unblocked, with the stability gate folded in.** Parsing is confirmed — the
Watch 6 bonds, discovers ANCS, subscribes, and decodes app/title/message
correctly, MTU 517 (see ADR-002). Link stability could not be settled with the
spike (see P2-000), so **this ticket must prove it**: build the consumer as a
foreground service with reconnect-with-backoff from the start, then soak it.

Carry these forward from that run:
- **The consumer MUST run in a foreground service.** The spike is Activity-only
  (its manifest declares no `<service>`). The moment the watch screen slept, its
  Activity stopped, the process dropped to cached, and Wear OS doze suspended the
  BLE callbacks — **ANCS delivery stopped silently, with no disconnect event**.
  Notifications sent during that window were simply never seen. Meanwhile
  `FuseMindForegroundService` kept the Phase-1 GATT server alive on the same
  watch under the same conditions. Model the ANCS consumer on that service, not
  on the spike's Activity. This is the easiest way to ship a consumer that looks
  fine on the bench and fails on the wrist.
- **Dedupe by notification UID** — the spike's retry re-fetched attributes for an
  already-completed UID, which would double-render and double-call `/classify`.
- `flags` bit `0x10` (NegativeAction) tells you a notification is dismissible —
  feed that into P2-005 rather than assuming every notification can be actioned.
- **On subscribe, ANCS replays pre-existing notifications** (the PreExisting
  flag, `0x04`). Measured on this iPhone: **60+ notifications in about one
  second** at connect time. Buzzing the wrist for each would be unusable —
  suppress haptics for PreExisting events and render them as backlog, not as
  new arrivals. Test the burst explicitly; it is the default experience on every
  reconnect, not an edge case.
- **The link drops and the consumer must reconnect itself.** A clean
  `status=0` disconnect was observed ~14s after a live notification, cause
  undetermined (idle-link teardown by iOS, or radio power management). The spike
  deliberately does *not* auto-reconnect — it holds one session until you tap
  Refresh — so do not inherit that behaviour. Reconnect with backoff, and treat
  a dropped ANCS link the same way Phase 1 treats a dropped custom-service link.
- **Long bodies already work.** A ~200-character message reassembled correctly
  from multi-packet Data Source replies, so P2-002's chunking risk is low.

**Acceptance:**
- [x] Watch 6 bonds to the iPhone and ANCS service is discovered.
- [x] `Added` / `Modified` / `Removed` events decode with correct category + UID.
- [x] Runs in a **foreground service** — survives screen-off and doze (this is
      what the spike gets wrong; see the field findings above).
- [x] **Reconnects automatically with backoff** after a drop, including a
      `status=19` peer-initiated hang-up. Also recovers from a Bluetooth
      disable/enable cycle, which does *not* reliably deliver a disconnect
      callback and left the consumer silently dead until fixed.
- [x] **30-minute soak** — **PASSED.** 32+ minutes with the watch `Dozing`
      (screen off), the condition that silently killed the Activity-only spike:
      **0 disconnects, 0 watchdog interventions, 0 process restarts**, both
      foreground services alive throughout.
- [x] **Live traffic well past connect** — three `Removed` events were received
      and decoded **23 minutes after connect**, under doze. This is live ANCS
      traffic, not backlog replay, and it is the evidence that the link stays
      genuinely alive rather than merely idle.
      *Caveat: these were `Removed`, not `Added`. A newly-arriving notification
      10+ minutes in is still the literal wording of the original criterion and
      needs a human to send one. The distinction is small but real.*
- [x] Both links survive together (the Phase-1 GATT server and the ANCS client)
      for the full soak. The iPhone's subscription to the custom service was not
      re-established during this run, so the "iPhone subscribed throughout"
      variant of this test is still worth repeating.

**Verified on hardware (Watch 6 + iPhone 17 Pro Max):** `CONNECTING → CONNECTED →
MTU 517 → ANCS found → SUBSCRIBED`, then 67 notifications fetched and decoded —
**67 unique UIDs, 67 total fetches**, a perfect 1:1 where the spike duplicated.
Zero timeouts, zero parse errors, zero notification content in logs.

## P2-002 — Fetch attributes (app, title, message)
**Where:** same package.
**Do:** For each `Added` event, write a *Get Notification Attributes* command to
the ANCS Control Point and assemble the reply from the Data Source (replies span
multiple packets — buffer until complete). Map into the `Notification` shape from
`docs/ble-protocol.md` (`id` = ANCS UID). Bounded retry per notification.
**Acceptance:**
- [ ] App identifier, title, and message are read for each notification.
- [ ] Multi-packet Data Source replies reassemble correctly.
- [ ] Works across at least 10 different apps.
- [ ] A failed/timed-out fetch is retried, then dropped — never wedges the queue.

## P2-003 — Classify on-watch (agent-first, heuristic fallback)
**Where:** watch, new classifier client.
**Do:** Call the agent's `/classify` with app/title/body to set `aiPriority`
(H/M/L). On any failure — offline, timeout, no agent — fall back to a local
heuristic. Never block rendering on the network: render immediately at the
fallback priority and upgrade in place if the agent answers.
**Acceptance:**
- [ ] `aiPriority` is populated on every notification.
- [ ] Agent unreachable → notification still renders within the 2s budget.
- [ ] The agent call never delays render.
- [ ] Classification is cached per notification; no duplicate calls.

## P2-004 — Notification list + detail UI on the watch
**Where:** `watch-adapters/wear-os/` (Jetpack Compose).
**Do:** Scrollable list, newest first, with app + title + body; detail view on
tap; haptic on arrival, stronger for high priority. Design for a ~1.4" screen
(2-line titles max).
**Acceptance:**
- [ ] Notifications render legibly with app + title + body.
- [ ] Haptic fires on arrival; stronger for high priority.
- [ ] Tapping shows full detail.
- [ ] `Removed` events (dismissed on the iPhone) clear the item on the watch.

## P2-005 — Dismiss from the watch
**Where:** watch, ANCS Control Point.
**Do:** Write a *Perform Notification Action* (negative action) for that UID to
the ANCS Control Point. Note this does **not** cross the FuseMind service —
characteristic `F0000002` is reserved and unused (see `docs/ble-protocol.md`).
**Acceptance:**
- [ ] Dismissing on the watch clears the notification on the iPhone.
- [ ] No ghost notifications on either device.
- [ ] Dismiss survives a reconnect (no stale UIDs actioned).

---

## Definition of Done (Phase 2)
- [ ] P2-000 closed: the ANCS link holds for 30 minutes with live notifications
      arriving throughout — not just the connect-time backlog.
- [ ] No notification title or body appears in any log, at any level.
- [ ] 50 notifications across 10 apps deliver accurately in < 2s, on a real
      Samsung Watch 6 + iPhone.
- [ ] Dismissal syncs both ways reliably.
- [ ] ANCS link and the Phase-1 custom-service link coexist without interference.
- [ ] Battery impact on the watch < 20% extra per day.
- [ ] No notification content ever passes through the iOS core (ADR-002).
- [ ] Tagged `phase-2-notifications`.

## Notes
- The spike stays a throwaway reference; it is not shipped. Port the parsing,
  not the Activity.
- Re-bonding UX matters: if the user unpairs or denies notification sharing, the
  watch must say so plainly rather than sit silently empty.
- MTU on the ANCS link is separate from the Phase-1 link's. Data Source replies
  are chunked by ANCS regardless, so reassembly is required either way.
