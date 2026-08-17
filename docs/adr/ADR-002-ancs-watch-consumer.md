# ADR-002: The watch is the ANCS consumer (notifications), not the iPhone app

- **Status:** Accepted — **ANCS parsing confirmed on the Samsung Watch 6 Classic;
  link stability is an OPEN RISK that blocks Phase 2 (see below)**
- **Phase:** 2 (Notifications)
- **Author:** Mridhul (Architect) · drafted with Claude Code
- **Supersedes nothing; clarifies:** `docs/issues/phase-2-notifications.md` P2-001
  ("ANCS reader on iOS"), which is not implementable as written — see below.

## Context

Phase 2's goal is "every iPhone notification (WhatsApp, Mail, texts, calls)
appears on the watch." The Phase-2 issue spec drafted P2-001 as an **ANCS reader
living in the iOS app** (`core/fusemind-ios/`) that reads the iPhone's own
notifications, classifies them, and pushes them to the watch.

While starting Phase 2 we found that flow cannot work on iOS, for two
compounding reasons:

1. **No device-wide notification access for third-party apps.** iOS exposes no
   public API for an app to read the system-wide notification stream (other
   apps' notifications). A `UNNotificationServiceExtension` only sees *its own
   app's* remote push notifications. This is a deliberate Apple privacy
   boundary — it is why no general "notification-mirroring" app exists on the
   App Store.

2. **ANCS runs the opposite direction.** In Apple's **Apple Notification Center
   Service** specification the **iPhone is the GATT server** (the *Notification
   Provider*) and a **separate bonded accessory is the GATT client** (the
   *Notification Consumer*). ANCS is exposed *to an external accessory* over an
   encrypted/bonded BLE link — never to an app running on the same iPhone. So an
   "ANCS reader on iOS" is a contradiction: the consumer is always the
   accessory, not the phone app.

There is also a **BLE-role conflict** with Phase 1. ANCS requires the iPhone to
act as the GATT server and the watch as the GATT client. Phase 1 (P1-002) made
the iPhone the GATT *central* and the watch the GATT *peripheral/server* for the
custom FuseMind service. Those are opposite GATT roles; the ANCS direction is
the reverse of the FuseMind-service direction.

**Knock-on effect:** because the iPhone app can never see the notification text,
it also cannot run the agent `/classify` step on arbitrary notifications
(P2-002 as drafted). The documented "phone reads → phone classifies → phone
pushes" pipeline cannot exist on iOS.

This is, in fact, how every real third-party watch (Garmin, Amazfit, Fitbit,
Pebble historically) gets iPhone notifications: **the watch itself** bonds to
the iPhone as a BLE accessory and consumes ANCS directly. The phone app is not
in that loop. Notably, ADR-001 already anticipated this — "ANCS … does not care
which watch reads it" — so the *watch-as-consumer* model is the original intent;
the "reader on iOS" wording in the Phase-2 spec was the inconsistency.

## Decision

**Option A — the watch is the ANCS consumer.** The Wear OS companion (and every
future watch adapter) acts as the ANCS *Notification Consumer*: it bonds to the
iPhone, discovers the ANCS service
`7905F431-B5CE-4E99-A40F-4B1E122D00D0`, subscribes to the Notification Source,
and fetches attributes (app id, title, message) over the Data Source. On-device
filtering/priority happens watch-side (the watch can call the FuseMind agent, or
apply a local heuristic, to set H/M/L) rather than on the iPhone.

This is the only path to the **full product promise** — *all* notifications from
*all* apps, filtered on the wrist — and it matches how shipping non-Apple watches
already do it.

Because watch↔iPhone ANCS bonding by a non-Apple (Android/Wear OS) consumer is
uncharted for this project, the decision is gated by a **feasibility spike**
(`docs/spikes/ancs-spike-README.md`, `spikes/ancs-consumer-android/`) that proves
or disproves whether a BLE central can actually receive ANCS from a bonded
iPhone in our setup, *before* we invest in the production Wear OS implementation.

## Feasibility result (spike outcome) — ✅ CONFIRMED

The `spikes/ancs-consumer-android/` probe was run on real hardware against a
bonded iPhone. Outcome:

- The BLE central **discovered the ANCS service** (`7905F431-…`) on the iPhone.
- It **subscribed** to the Notification Source and held a **stable connection**.
- It **received live `NOTIFICATION: Added` events with correct categories**
  (Other, HealthAndFitness, Voicemail, BusinessAndFinance, Social, …) as the
  iPhone got real notifications.
- After serializing GATT operations through a single-op queue (Android allows
  only one in-flight op; the Control Point write was colliding with other ops),
  the **Get Notification Attributes** round-trip succeeds and the consumer reads
  the **app identifier, title, and message** off the Data Source.

**Conclusion:** a non-Apple BLE central *can* consume iPhone ANCS in our setup.
**Option A is validated** — FuseMind proceeds to design the production Wear OS
ANCS consumer (reusing the parsing in `spikes/…/Ancs.kt`). The spike itself
stays as a throwaway reference and is not shipped.

### Confirmed on the Samsung Watch 6 Classic — the last open item ✅

The result above was obtained on an Android *phone*. It has now been repeated on
the actual target, a **Galaxy Watch 6 Classic (SM-R965U, Wear OS)**, against the
same bonded iPhone:

```
Bond state: BONDED (iPhone)
MTU=517 (status=0)
onServicesDiscovered status=0; 9 services:
   • 7905f431-b5ce-4e99-a40f-4b1e122d00d0
✓ ANCS service FOUND. Subscribing to Notification Source + Data Source…
CCCD written for NotificationSource status=0
CCCD written for DataSource status=0
NOTIFICATION: Added Other uid=62 flags=0x10 count=52
   app: com.google.Gmail   title: <sender>   message: <body>
```

**Wear OS behaves identically to the test phone** for *reading* ANCS. The risk
that the Watch 6's Bluetooth stack would not bond to or parse iPhone ANCS is
closed.

> ⚠️ **The transport is NOT confirmed.** An earlier revision of this ADR claimed
> "no open risks remain". That was wrong — it generalised from a single lucky
> 43-second window. See *Open risk: link stability* below. Decoding works;
> staying connected does not. Phase 2 is **blocked** on that, not unblocked.

Additional findings from this run, which shape the production tickets:

- **MTU negotiated to 517** on the ANCS link, so no chunking concerns there
  (Data Source replies are still chunked by ANCS itself and must be reassembled).
- ~~**Both GATT roles ran simultaneously without interference.**~~ **RETRACTED —
  this is now the leading suspect for the instability below.** Both roles were
  active during every short-lived session; with the Phase-1 GATT server stopped,
  the ANCS link ran materially longer. See *Open risk: link stability*.
- **`flags=0x10` is the ANCS NegativeAction flag**, i.e. the notification
  advertises a dismiss action — which is exactly the mechanism P2-005 uses.
- **Attributes were fetched twice for the same UID** (the spike's bounded retry
  re-firing after a successful fetch). Harmless in a probe; the production
  consumer **must dedupe by notification UID** or it will double-render and
  double-call `/classify`.
- **The iPhone also exposes `89d3502b-0f36-433a-8ef4-c502ad55f8dc` — the Apple
  Media Service (AMS).** Phase 6 media control can therefore follow this same
  watch-as-client pattern rather than routing over the custom service. Worth its
  own ADR when Phase 6 starts; noted here because the evidence surfaced now.

> Note for the production build: Android delivers exactly one GATT operation at
> a time. The production consumer MUST serialize GATT ops (MTU, discovery,
> descriptor writes, Control Point writes) through a queue, completing each on
> its callback — exactly as the spike now does.

## Alternatives considered

1. **Option A — watch-as-ANCS-consumer (chosen).**
   - *Pros:* the only design that surfaces every iPhone notification; matches how
     real products work; keeps the iOS core thin.
   - *Cons:* re-founds the Phase-1 BLE role model for the notification path
     (iPhone becomes peripheral/GATT-server for ANCS); Wear OS → iPhone ANCS
     bonding may be limited or unsupported by the Wear OS Bluetooth stack —
     hence the spike; classification moves watch-side.

2. **Option B — controlled-source MVP.** Keep the clean Phase-1 architecture, but
   instead of real ANCS, have the iPhone relay notifications from a source it
   *is* allowed to see (its own pushes, or a test feed) to prove the
   classify → relay → render → dismiss pipeline.
   - *Pros:* low cost; builds directly on the working Phase-1 pipe; keeps the AI
     classify step on the iPhone.
   - *Cons:* does **not** deliver the product promise (cannot see other apps'
     notifications); a demo, not the real feature. *Rejected as the end state*
     (may still be used as an interim test harness).

3. **Option C — document-and-defer.** Record the iOS limitation, mark
   all-notification mirroring as not-feasible-on-iOS via the phone app, and ship
   only the watch→phone directions (media, health, dismiss).
   - *Pros:* lowest cost; fully honest.
   - *Cons:* abandons the headline feature. *Rejected.*

## Consequences

**Positive**
- A real path to "all notifications, filtered on-device" — the core promise.
- The iOS core stays platform-blind; it never reads notifications at all.
- Validated cheaply by a throwaway spike before any production code.

**Negative**
- The notification path uses the **reverse BLE role** from the FuseMind custom
  service (iPhone = ANCS GATT server / peripheral; watch = GATT client /
  central). The watch will run two logical roles. *Mitigation:* keep ANCS
  consumption isolated in the watch adapter; the `docs/ble-protocol.md` custom
  service is unaffected. **This worry has now partly materialised** — see *Open
  risk: link stability*; running both roles is the leading suspect for iOS
  tearing down the ANCS link.
- Classification moves watch-side for notifications. *Mitigation:* the agent is
  reachable over the network from the watch; local H/M/L heuristic is the
  fallback (consistent with golden rule #4).
- ~~**Risk the spike fails** (Wear OS may not bond to iPhone ANCS at all).~~
  **Resolved for parsing:** the Watch 6 bonds, discovers ANCS, subscribes, and
  decodes notifications correctly. **Not resolved for transport** — see below.

## Open risk: link stability (BLOCKS Phase 2)

The ANCS link does not stay up. Measured on the Watch 6 against the bonded
iPhone:

| Session | Subscribed | Dropped | Lifetime | Disconnect status |
|---|---|---|---|---|
| A | 22:53:38 | 22:54:21 | **43 s** | `status=0` (clean/local) |
| B | 22:59:16 | 22:59:38 | **22 s** | `status=19` = `GATT_CONN_TERMINATE_PEER_USER` — the **iPhone** terminated |
| C (Phase-1 GATT server stopped) | 23:00:50 | — | **> 48 s, no drop** | — |

Session A happened to receive one live notification 29 s in, which is what led
to the premature "confirmed" claim. In practice a consumer that dies inside a
minute sees only the **PreExisting replay backlog** and then goes silent — which
is exactly the user-visible symptom: "notifications never actually arrive."

**Leading hypothesis:** the watch running *both* GATT roles against the same
iPhone (Phase-1 FuseMind GATT server + ANCS GATT client) causes iOS to tear the
link down. Session C, with the Phase-1 server stopped, is the first that has
outlived the others — suggestive, not yet conclusive on that margin.

**This must be understood before the production consumer is written**, because
the answer changes the design:
- *If coexistence is the cause*, the two links must be sequenced, or share one
  connection, or the custom service must be reconsidered for notification-era
  use — a real architectural decision, possibly its own ADR.
- *If it is idle-timeout or power management*, the consumer needs reconnect with
  backoff and the design is otherwise unchanged.
- `status=19` specifically means the peer chose to disconnect, so this is iOS
  policy rather than a radio failure — worth chasing on that basis.

### Update — both hypotheses disproven on hardware

Tested and **ruled out**:

1. ~~Steady-state coexistence of both GATT roles kills ANCS.~~ With a healthy
   11-minute ANCS link, having the iPhone subscribe to the custom service did
   **not** drop it (120 s observed). The *Consequences* worry about reverse BLE
   roles does **not** materialise in steady state.
2. ~~Connection order matters.~~ ANCS connected *while* the iPhone was already
   subscribed and survived 105 s+.

Most likely remaining explanation, **unproven**: sessions A and B ran during
heavy BLE churn (repeated APK reinstalls and force-stops within minutes), and C
and D ran after things settled.

The stability question cannot be closed with the spike, which has no foreground
service and dozes at the screen timeout — the instrument cannot run a 30-minute
soak. The gate therefore moves into **P2-001's acceptance criteria**: build the
production consumer with a foreground service and reconnect-with-backoff, then
soak it. `status=19` proves iOS will hang up on its own, so reconnect logic is
mandatory regardless of the root cause.

Tracked in `docs/issues/phase-2-notifications.md` (P2-000 records the disproven
hypotheses; P2-001 carries the soak gate).

## ANCS reference (for implementers)

| Item | UUID |
|---|---|
| ANCS Service | `7905F431-B5CE-4E99-A40F-4B1E122D00D0` |
| Notification Source (Notify) | `9FBF120D-6301-42D9-8C58-25E699A21DBD` |
| Control Point (Write) | `69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9` |
| Data Source (Notify) | `22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB` |

ANCS characteristics require an **encrypted/bonded** link. Notification Source
pushes 8-byte tuples (EventID, EventFlags, CategoryID, CategoryCount,
NotificationUID[4]); attributes (app identifier, title, message) are fetched by
writing a *Get Notification Attributes* command to the Control Point and reading
the reply on the Data Source.

## Patterns referenced

- Spike/Tracer-bullet before committing to an uncertain integration.
- ANCS Notification Provider / Consumer roles (Apple).
- Graceful degradation + LLM-first-with-fallback (golden rules #3, #4).
