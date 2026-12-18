# Mesh Messenger

<p align="center"><img src="docs/logo.svg" width="120" alt="Mesh Messenger logo"></p>

An offline messenger for internet-shutdown situations. **No internet, no
WiFi, no hotspot, no login, no server, no pairing.** Phones pass text
messages to each other over Bluetooth LE broadcast, relaying phone-to-phone
like a mesh — so the more people nearby have the app, the further a message
can travel.

The app does not even declare the `INTERNET` permission: it cannot use the
internet if it wanted to.

## Download

**[Download Mesh Messenger (APK)](https://github.com/JustYaaro/Mesh-Messenger-/releases/latest/download/MeshMessenger.apk)**

That link always serves the newest release — share it as-is. Installing a
newer APK over the existing app updates it in place, keeping your Mesh ID,
contacts and messages.

## Language

English and Myanmar (မြန်မာ) are built in. Settings → Language switches
the whole app immediately; by default the app follows the phone
(Myanmar system language → Myanmar, otherwise English).

## Design (v5.0 — Liquid Glass)

The whole UI uses an iOS 26-style Liquid Glass system: translucent glass
cards, bubbles and sheets with a specular rim over an ambient aurora
gradient, a floating glass tab bar with a sliding capsule, glossy
gradient bubbles, and springy press/entrance motion. On Android 12+
(API 31) glass sheets get a real backdrop blur; on older versions the
same translucent material sits over the dimmed backdrop. Visual only —
IDs, contacts, messages, keys and the wire protocol are untouched.

## App flow (iOS-style UI)

First launch shows an iOS-style welcome page, then profile setup: pick a
display name and see your Mesh ID (copy/share it from there). After that
the app opens to an iMessage-style Messages list with search and a bottom
tab bar — **Chats** and **Profile**. Tap the compose icon to add a contact
by ID; the Profile tab shows your display name, Mesh ID and mesh status in
Settings-style grouped cards. Light and dark mode follow the phone.
Existing installs keep their ID, contacts and messages; the welcome page
is only for new phones.

## How IDs work

There is no registration. The first time you open the app, your phone
generates its own random ID, like `K7X2-9QPD`, and keeps it forever. That
ID is your account — share it (copy/share buttons in the app) so people can
add you as a contact and message you.

IDs use 32 unambiguous characters (no `0/O/1/I`), so there are about
1.1 trillion possible IDs. Two phones generating the same ID by chance is
effectively impossible, which is what makes server-free IDs work at country
scale: nobody has to hand them out, and nobody can run out.

## How the mesh works

- Each phone continuously **scans** for Mesh Messenger Bluetooth
  advertisements and **broadcasts** packets it needs to send or relay.
  There is no connection and no pairing — a phone "shouts" a packet and
  every nearby phone hears it.
- A packet carries: sender ID, recipient ID, a message ID, a hop counter
  (TTL, starting at 5), and a fragment of the message text. Long messages
  are split into numbered fragments and reassembled by the receiver.
- If a phone hears a packet addressed to someone else, it re-broadcasts it
  once with one hop used up. That relaying is the mesh: a message can hop
  through up to 5 phones, reaching far beyond one phone's Bluetooth range.
- Every phone remembers packets it has already handled, so relays don't
  loop forever.
- A foreground service (with the persistent "Mesh Messenger is active"
  notification) keeps scanning and broadcasting while the app is in the
  background.

Phones with Bluetooth **extended advertising** (most modern phones) send
large fragments; older phones fall back to legacy advertisements with very
small fragments, so their maximum message length is much shorter.

## Honest limits (v1)

- **It only works when other Mesh Messenger phones are nearby.** One phone
  alone can reach nobody. Range grows with user density — a crowded street
  or neighbourhood works far better than an empty road.
- **The Bluetooth radio must stay on.** "No connection" means no pairing
  and nothing for the user to connect — but the message still travels as a
  Bluetooth signal. There is no way around that; it is physics, not an app
  limitation.
- **Text only.** No voice, photos, or files yet.
- **Delivery is best-effort.** If no chain of phones connects sender and
  recipient, the message waits: undelivered messages keep retrying for
  24 hours (store-and-forward on the sender's phone), but there is no
  server to hold them forever.
- Battery: continuous Bluetooth scanning/broadcasting uses noticeable
  battery. That is the price of always listening during a shutdown.

## Building

Requirements: JDK 17, Android SDK (compileSdk 34), Gradle 8.9.

```bash
gradle assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Every push to `main` also builds a signed release APK on GitHub Actions,
publishes it as a GitHub Release (`MeshMessenger.apk`), and uploads it as
the `MeshMessenger-apk` workflow artifact.

Tech: native Android, Kotlin, plain Views, Material 3. minSdk 26,
targetSdk 34. Contacts and messages are stored locally as JSON — no Room,
no analytics, no tracking, no network calls of any kind.

## Encryption (Phase 2)

Chats are end-to-end encrypted once both phones hold each other's public
key — exchanged automatically in profile packets, or instantly by scanning
a QR code (Profile → My QR Code / Scan QR Code).

- Each install generates a long-term **EC P-256** identity keypair. The
  private key lives in the **Android Keystore** (hardware-backed where
  supported) and never leaves the phone; a software-key fallback in
  app-private storage covers devices without Keystore EC agreement.
- Pairwise secret = **ECDH**, then **HKDF-SHA256** (info
  `mesh-messenger-e2e-v1`) → AES-256 key. Every payload (messages,
  reactions, edits, deletes, acks, read receipts, typing) is
  **AES-256-GCM** with a random 12-byte IV. Relay phones forward
  ciphertext only.
- **Group chats** use a random 256-bit group key, distributed to each
  member inside the pairwise-encrypted channel (invites queue until the
  member's key is known — the key is never sent in plaintext). Removing
  a member rotates the group key.
- Each chat shows its honest state: 🔒 encrypted, or "not yet encrypted"
  before keys arrive. Contact info shows a **safety number** to compare
  in person; a changed key raises a visible warning.

Limitations, honestly: **no forward secrecy / ratchet yet** — if a
long-term private key were extracted, past messages to that contact could
be decrypted. **Metadata is visible** to relay phones (sender/recipient
Mesh IDs, timing, size); only content is encrypted. Profile packets
(name, about, public key) are plaintext by design.

## Speed (v4.1)

Fast mode (Settings → Speed, **on by default**) keeps the radio at full
speed: 100ms advertising interval, low-latency aggressive scanning, and a
priority airtime queue — acks and fresh messages air first (120ms per
fragment), relays next, profile/typing last and never blocking a message.
Fragments grew from 120 to 220 payload bytes on extended-advertising
phones, so long/encrypted messages need far fewer fragments. Undelivered
messages retry after 15s/30s/60s (backing off to 3 min) instead of a flat
2 minutes. Trade-off: Fast mode uses noticeably more battery; turn it off
for Balanced mode (250ms advertising, balanced scanning, 300ms rotation).

## Core mesh (v6.0 — Phase 1)

- **Wi-Fi Aware second radio.** Where the phone supports it, packets also
  travel as Wi-Fi Aware (NAN) discovery messages — longer range and faster
  through a crowd than BLE. No socket is opened and the app still does not
  declare the `INTERNET` permission; BLE always keeps running as fallback.
  Toggle: Settings → Wi-Fi radio. (Wi-Fi Direct sockets were rejected for
  this because Android requires the INTERNET permission for sockets.)
- **Smart routing.** Relaying is no longer blind flooding. Each phone
  tracks how many mesh phones are around and how strongly it hears a
  packet: sparse areas and the weak-signal frontier always relay, packets
  heading toward a recipient we can hear always relay, and in a dense
  crowd only a deterministic subset relays (with a small jitter delay), so
  dozens of phones stop shouting the same fragment at once. Starting TTL
  adapts too: 8 hops in a sparse mesh, 4 in a dense crowd.
- **Store-carry-forward.** Relay phones keep packets on disk for 72 hours
  and re-broadcast them on a backing-off schedule — and immediately when
  the recipient (or a fresh chain) appears nearby. A message can now be
  carried in a pocket across town and delivered hours later. A skipped
  smart-routing relay is therefore only a delay, never a loss. Undelivered
  outgoing messages likewise retry for 72 hours.
- **Delivery proof.** Acks keep a fixed TTL, so the sender can show
  "Delivered · via N relay phone(s)" instead of a bare guess.
- Backups are disabled (`allowBackup=false`) so chats/keys cannot be
  extracted through Android backup.
- IDs, contacts, messages, keys, group keys and the wire format are
  unchanged: v6.0 installs over v5.3 as an update and still talks to
  older phones (they simply relay the old way).

Honest limits remain: Wi-Fi Aware needs hardware support and the nearby-
devices/location permission, and no radio means no message — country-wide
reach still needs user density.
