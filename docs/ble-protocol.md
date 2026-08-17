# FuseMind BLE Protocol Specification

**Status:** amended in Phase 2 — see *Why the watch → phone characteristics
Notify* and *Notifications are not carried by this service* below
**Audience:** anyone writing a watch adapter (iOS-side or watch-side)

This is the single source of truth both sides agree on. The iPhone app and
every watch companion app (Wear OS, Garmin, Fitbit, Amazfit) implement these
exact UUIDs and payloads. Get this right and any watch works with any iPhone.

---

## Custom GATT Service

| Item | UUID |
|---|---|
| **FuseMind Service** | `F0000000-0000-1000-8000-00805F9B34FB` |

The watch advertises this service. The iPhone scans for it and connects as
GATT central; the watch acts as GATT peripheral/server.

## Characteristics

| Name | UUID | Direction | Properties | Payload |
|---|---|---|---|---|
| Notification Push | `F0000001-…` | phone → watch | Write, Notify | JSON `Notification` |
| *(reserved)* | `F0000002-…` | — | — | — |
| Call Control | `F0000003-…` | bidirectional | Write, Notify | JSON `CallEvent` |
| Media Command | `F0000004-…` | watch → phone | Notify, Write | UTF-8 enum (see below) |
| Health Data | `F0000005-…` | watch → phone | Read, Notify | JSON `HealthSnapshot` |
| Capabilities | `F0000006-…` | watch → phone | Read | JSON `WatchCapabilities` |

(Each `…` is `0000-1000-8000-00805F9B34FB`.)

### Why the watch → phone characteristics Notify rather than Write

The watch is the GATT **server** and the phone is the **central**. A server
cannot *write* to a central — it can only **Notify** it (the central subscribes
via the CCCD `00002902-…`). The original table listed the watch → phone
characteristics as `Write`, which is not implementable in this role. Media
Command is therefore **Notify** (watch → phone, the real direction) **+ Write**
(retained so the phone can push a command to the watch; used for echo/tests).

`F0000002-…` was *Notification Dismiss* (watch → phone). It is **reserved and
unused**: under [ADR-002](adr/ADR-002-ancs-watch-consumer.md) the watch dismisses
notifications by writing a *Perform Notification Action* to the **ANCS Control
Point** directly, so the dismissal never crosses this service. The UUID is kept
reserved so it is never reused for something else.

### Notifications are not carried by this service

Per [ADR-002](adr/ADR-002-ancs-watch-consumer.md), iPhone notifications reach the
watch over **ANCS** — a separate link where the roles are reversed (iPhone =
GATT server, watch = GATT client). The `Notification Push` characteristic above
is **unused for iPhone notifications**; it remains in the contract for
phone-originated pushes (e.g. FuseMind's own alerts) and for watch platforms
that cannot consume ANCS. See the ANCS UUID table in ADR-002.

---

## Payload schemas (JSON, UTF-8)

### Notification (phone → watch)
```json
{ "id": "ancs-4821", "appName": "WhatsApp", "title": "Sara",
  "body": "On my way", "aiPriority": "H", "timestamp": 1716700000 }
```
`aiPriority` is one of `"H"`, `"M"`, `"L"` (set by the AI agent).

Note: this schema is also the **watch-internal** shape for notifications the
watch builds from ANCS attributes (ADR-002) — `id` carries the ANCS
notification UID. Keeping one shape means the watch UI and the agent's
`/classify` contract are identical whichever source a notification came from.

### CallEvent (bidirectional)
```json
{ "action": "ring", "caller": "Dad", "number": "+44…" }
```
`action` ∈ `ring | accept | reject | end`.

### Media Command (watch → phone)
UTF-8 string, one of: `play | pause | next | previous | volumeUp | volumeDown`.

### HealthSnapshot (watch → phone)
```json
{ "heartRate": 62, "hrv": 45.0, "steps": 4200,
  "sourceAdapter": "wear_os", "recordedAt": 1716700000 }
```
Any field may be `null` if the watch lacks that sensor.

### WatchCapabilities (watch → phone, read once on connect)
```json
{ "hasMic": true, "hasSpeaker": true, "hasGPS": true,
  "hasHRM": true, "maxNotifLength": 120 }
```
The iPhone reads this **before** using any feature. Example: if `hasSpeaker`
is `false` (e.g. most Garmin watches), the phone never opens a call-audio
channel and shows "answer on phone" instead. This is graceful degradation,
not an error.

---

## Connection lifecycle

1. Watch boots → starts GATT server → advertises FuseMind Service.
2. iPhone scans → discovers service → connects (target: < 5 s).
3. iPhone reads `Capabilities` once.
4. Steady state: calls/media flow over BLE; health pushed on a timer.
5. Out of range → `degraded`; back in range → auto-reconnect (target: < 10 s).

**The ANCS link runs in parallel and independently** (ADR-002): the watch bonds
to the iPhone at the OS level and acts as GATT *client* to the iPhone's ANCS
GATT *server*. It has its own lifecycle and does not depend on the link above —
notifications keep working if this custom service drops, and vice versa. The
watch therefore holds both GATT roles at once.

## Notes for adapter authors

- **MTU:** request a larger MTU on connect; notification bodies can exceed the
  23-byte default. Chunk if the platform caps MTU.
- **Audio:** voice-call audio uses BLE SCO, negotiated separately from this
  GATT service. Only relevant when `hasMic && hasSpeaker`.
- **Files/images:** NOT carried over BLE (too slow). The phone and watch switch
  to Wi-Fi/LAN for transfers; this spec covers control + small payloads only.
