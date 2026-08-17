# NOTES — hardware test status

Updated 2026-08-16, after the first full bench session on real hardware:
**Galaxy Watch 6 Classic (SM-R965U)** + **iPhone 17 Pro Max (iOS 26)** + Mac.

This file records what is *actually verified on devices* versus what merely
compiles. Golden rule #6: a feature is not done until it works on real hardware.

---

## ✅ Verified on hardware

**P1-001 — watch advertises.** GATT server opens, advertises
`F0000000-0000-1000-8000-00805F9B34FB`, foreground service holds it up.
Clean start, no `Advertising failed: 3`.

**P1-002 — iPhone connects.** Discovers, connects, discovers services, and
subscribes. Capabilities handshake completes.

**Protocol amendment (Media → Notify).** Verified *on the wire*: the CCCD
subscribe count went **3 → 4** after the change, the phone picking up the newly
notifiable Media characteristic.

**ANCS parsing on the Watch 6.** Bonds, discovers ANCS, subscribes to both
Notification Source and Data Source, decodes app identifier / title / message.
MTU 517. Long bodies reassemble correctly from multi-packet Data Source replies.

---

## ❌ Not verified / broken

**P1-003 — auto-reconnect: NEVER TESTED.** Out-of-range recovery has not been
exercised once. A manual Disconnect → Connect is *not* this test. It also cannot
pass as written while the iOS app requires a button tap — P1-003 says "no user
action", P1-004 ships a Connect button. **That conflict is unresolved.**

**P1-005 — iOS reports `connected` against a dead GATT server.** New defect,
filed. The app reads Connected while zero traffic is possible. See the ticket.

**P1-004 watch-side UI.** Still a placeholder `TextView`; the Compose indicator
was never built. The iOS side is done.

**~~P2-000 — ANCS link stability.~~ RESOLVED by the production consumer.** The
spike died at 22 s and 43 s; the production consumer ran **32+ minutes under doze
with zero drops and zero watchdog interventions**, receiving live `Removed` events
23 minutes in. The early deaths were the spike's own fault — no foreground
service, no reconnect, and a self-inflicted disconnect storm. Still open: a
newly-*arriving* notification 10+ minutes after connect (needs a human to send
one), and a repeat with the iPhone subscribed to the custom service throughout.

**Background / screen-off / 30-min idle.** Not tested.

---

## Gotchas that cost real time this session

- **The APK on the watch was 21 minutes older than the source.** A fix had been
  written, built, and never installed — so the device was running code that
  didn't match the repo. Check `adb install` actually ran before debugging.
- **The iOS app does not auto-connect.** It sits at `disconnected` until you tap
  Connect; launching it does nothing. Easy to mistake for a BLE failure.
- **The spike has no foreground service**, so it dies silently when the watch
  screen sleeps — no disconnect event, just silence. Set
  `settings put system screen_off_timeout 600000` while bench-testing, and put it
  back to `15000` after.
- **`Central connected` fires when the GATT server opens** if an ACL link already
  exists. It does *not* mean the phone app connected. Count **CCCD subscribes**
  instead — that's the real signal.
- **Attribute fetches can duplicate** for one UID (retry re-firing after success).

## 🔒 Never log notification content

The spike logs titles and bodies to logcat. One session captured **one-time
passcodes, 2FA codes, caller numbers, and bank messages** in plaintext. Do not
carry this into production — see the hard rule in the Phase 2 spec.

---

## Useful commands

```bash
adb pair <watch-ip>:<pair-port>          # ports differ; connect port comes from mdns
adb logcat -s FuseMindWatch:V            # watch GATT server
adb logcat -s ANCSpike:V                 # ANCS spike
adb shell dumpsys activity services app.fusemind.wearos   # is the fg service up?
```

Wear OS builds without a `gradlew` wrapper by using the already-downloaded
distribution plus Android Studio's bundled JDK:

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
  ~/.gradle/wrapper/dists/gradle-8.7-bin/*/gradle-8.7/bin/gradle \
  -p watch-adapters/wear-os assembleDebug
```
