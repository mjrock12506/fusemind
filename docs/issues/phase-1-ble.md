# Phase 1 — BLE Bridge

**Goal:** the watch and iPhone establish a stable BLE connection and stay
connected, auto-reconnecting when they go out of range.
**Status:** ⏭️ next · **Depends on:** Phase 0 (✅) · **Milestone tag:** `phase-1-ble`
**Reference:** `docs/ble-protocol.md` (UUIDs + payloads), `WatchAdapter.swift`,
`FuseMindWatchService.kt`.

This is the most important phase — every later feature rides on this link.
Build the watch GATT server and the iOS central, then make the connection
durable. No notifications or health yet; just a rock-solid pipe.

---

## P1-001 — Wear OS GATT server advertises the FuseMind service
**Where:** `watch-adapters/wear-os/app/.../FuseMindWatchService.kt`
**Do:** Implement `startGattServer()` — open a `BluetoothGattServer`, register
`FuseMindGatt.SERVICE` with all six characteristics from the protocol doc, and
begin BLE advertising the service UUID. Hold a `WakeLock` so advertising
survives screen timeout.
**Acceptance:**
- [ ] Watch advertises the service UUID on app start.
- [ ] Service is visible in a generic BLE scanner app (e.g. nRF Connect).
- [ ] Advertising continues after the watch screen turns off.
- [ ] All six characteristics are registered with correct properties.

## P1-002 — iOS CoreBluetooth central discovers and connects
**Where:** `core/fusemind-ios/` (new `BLEWatchAdapter.swift` implementing
`WatchAdapter`).
**Do:** Implement `connect()` — a `CBCentralManager` that scans for the FuseMind
service UUID, connects to the watch, discovers services/characteristics, and
reads the `Capabilities` characteristic once. Wire `state` through the
`ConnectionState` enum. Enable CoreBluetooth **background mode** so the link
survives the app being backgrounded.
**Acceptance:**
- [ ] iPhone discovers the watch within 10s of both apps running.
- [ ] Connection completes (handshake) in < 5s.
- [ ] `capabilities()` is populated from the watch after connect.
- [ ] Connection survives the iOS app going to background / lock screen.

## P1-003 — Connection persistence + auto-reconnect
**Where:** both sides.
**Do:** Detect disconnects on both ends. On the iOS side, retain the peripheral
and re-initiate connection when it comes back in range. On the watch side,
restart advertising if the link drops. Surface `degraded` state while
disconnected.
**Acceptance:**
- [ ] Walking out of range → state becomes `degraded`, not `disconnected`.
- [ ] Returning in range → auto-reconnects in < 10s, no user action.
- [ ] Restarting Bluetooth on either device recovers the link.
- [ ] A 30-minute idle connection stays up (no silent drop).

## P1-004 — Connection-status UI on both devices
**Where:** iOS SwiftUI view + Wear OS Compose view.
**Do:** A simple indicator on each device showing Connected / Connecting /
Degraded / Disconnected, driven by the connection state.
**Acceptance:**
- [ ] Both devices show the current state live.
- [ ] State updates within ~1s of an actual change.

## P1-005 — DEFECT: iOS reports `connected` against a dead GATT server
**Where:** `core/fusemind-ios/Sources/FuseMindCore/BLEWatchAdapter.swift`.
**Found:** on hardware, 2026-08-16.

**Symptom:** the iPhone app displays **Connected** while no traffic is possible.
The watch's GATT server logged **zero** CCCD subscribes for the whole period the
app claimed to be connected. Recovering required a manual Disconnect → Connect;
the app never noticed on its own.

**Cause:** the watch app was restarted, destroying and rebuilding its GATT
server — but the **ACL link between the devices stayed up**, because the ANCS
connection runs over it in the opposite direction. iOS therefore never delivered
`didDisconnectPeripheral`. `BLEWatchAdapter` kept a `CBPeripheral` it believed
was connected, holding **stale cached characteristic handles** for services that
no longer existed. This is not hypothetical to Phase 2 — with ANCS in the
picture the ACL is *routinely* held up by something other than our service, so
this will be the normal case, not an edge case.

**Why it matters beyond cosmetics:**
- Defeats **P1-003** entirely: auto-reconnect cannot fire for a drop that is
  never detected.
- Violates **P1-004**: the state is not merely late, it is wrong indefinitely.
- Actively misleads during debugging — it cost real time this session, with the
  UI reading Connected while nothing worked.

**Do:**
- Treat `connected` as *services discovered **and** subscribed*, not merely
  `CBPeripheral.state == .connected`.
- Re-run service/characteristic discovery on resume; never trust cached
  `CBCharacteristic` handles across a peer restart.
- Detect the dead-server case actively — e.g. a periodic lightweight read of
  Capabilities, treating failure as a disconnect and driving `degraded`.
- Surface `degraded` rather than `connected` whenever the last successful
  exchange is older than a threshold.

**Acceptance:**
- [ ] Restarting the watch app moves iOS to `degraded` within ~1s, with no user action.
- [ ] Recovery is automatic — no manual Disconnect → Connect.
- [ ] Stale characteristic handles are never reused after a peer restart.
- [ ] Holds while the ACL is kept alive by an unrelated link (i.e. with ANCS running).

---

## Definition of Done (Phase 1)
- [ ] Pair in < 5s on a real Samsung Watch 6 Classic + iPhone.
- [ ] Connection survives background, screen-off, and a 30-min idle.
- [ ] Auto-reconnect in < 10s after going out of and back into range.
- [ ] No platform-specific code leaked into anything outside the adapter.
- [ ] Tagged `phase-1-ble`; this issue's boxes all checked.

## Notes
- Request a larger MTU on connect — notification bodies (Phase 2) exceed the
  23-byte default.
- Emulator BLE is unreliable; test on real hardware from the start.
- Keep `BLEWatchAdapter` conforming strictly to `WatchAdapter` so future
  platforms slot in unchanged.
