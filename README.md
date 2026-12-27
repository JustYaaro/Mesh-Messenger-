# Mesh Messenger

<p align="center"><img src="docs/logo.svg" width="120" alt="Mesh Messenger logo"></p>

An offline messenger for internet-shutdown situations. **No internet, no
hotspot, no login, no server.** Phones pass messages to each other over
Bluetooth LE broadcast, relaying phone-to-phone like a mesh — so the more
people nearby have the app, the further a message can travel. Photos and
voice notes to a nearby friend can also travel over Wi-Fi Direct,
phone-to-phone with no hotspot or router.

Android requires the `INTERNET` permission for any socket, even a
phone-to-phone Wi-Fi Direct one, so the app declares it for that local
socket only. There is still no server and the app makes no internet
connection.

## Download

**[Download Mesh Messenger (APK)](https://github.com/JustYaaro/Mesh-Messenger-/releases/latest/download/MeshMessenger.apk)**

That link always serves the newest release — share it as-is. Installing a
newer APK over the existing app updates it in place, keeping your Mesh ID,
contacts and messages.

## WhatsApp-iOS-style redesign (v7.3)

Every page now follows the WhatsApp iOS look (clean-room UX patterns,
Mesh Messenger's own logo and identity): white chat list with flat
rows and green unread badges, pale-green filter chips, beige chat
wallpaper with a faint mesh-node motif, light-green outgoing and
white incoming bubbles with small tails, green send/mic button, and
the matching dark theme (deep teal-black, dark-green outgoing
bubbles). Mesh functionality, signing key and update-in-place
behaviour are unchanged.

## QR-add one-way chat fix (v7.2)

Scanning a friend's QR gave the scanner their key, so the scanner
encrypted immediately — but if the scanner's own profile packet
(carrying their key back) was missed, or could not fragment at all
on a small-payload phone, the friend never learned the scanner's
key and silently dropped every message from them, while their own
messages arrived fine. Now: profile packets air longer and at relay
priority, repeat after a QR scan, re-air alongside undelivered
message retries, fall back to a compact key encoding that fits even
legacy Bluetooth payloads, and a phone that cannot decrypt a message
asks the sender for their profile instead of just dropping it.
Both phones should update; chats heal on the next retry once the
key lands.

## Wi-Fi Direct fast lane (v7.1)

A 48 KB photo is ~440 Bluetooth advertisement fragments — minutes over
BLE. When the recipient is nearby, photos and voice notes now also
travel over a **Wi-Fi Direct** socket: the two phones form their own
Wi-Fi group (no hotspot, no router, no internet) and exchange the same
end-to-end-encrypted mesh packets in seconds. Discovery advertises each
phone's Mesh ID as a Wi-Fi Direct service, a connection is only started
for media to a direct contact (never for text), and Android may ask the
other phone to accept the first connection. Bluetooth mesh keeps
running the whole time as fallback — if Wi-Fi Direct is declined, off,
or the friend walks away, delivery continues over BLE with the normal
ack/retry rules. Toggle: Settings → Wi-Fi Direct fast lane. The Nearby
tab shows whether it is searching, how many mesh phones are in Wi-Fi
range, or who it is connected to.

## Language

English, Myanmar (မြန်မာ), Urdu (اردو), Hindi (हिन्दी), Bengali (বাংলা)
and Arabic (العربية) are built in — core UI translated, anything not
yet translated falls back to English. Urdu and Arabic are
right-to-left and the layout mirrors. Settings → Language switches the
whole app immediately; by default the app follows the phone when its
language is one of these, otherwise English.

## Design (unified Liquid Glass v4)

One rule everywhere: glass is only for floating chrome that sits over
scrolling content — chat header, composer pill, floating tab bar with
its spring-sliding capsule, sheets/dialogs, circular chrome buttons,
date and reaction chips. The glass material is two layers only
(translucent fill, one top sheen, 1dp rim), identical on every chrome
surface. Everything that is content — chat rows, settings cards,
search, chips, buttons, icon tiles, avatars, radar card — is a flat
solid surface with one hairline stroke and one radius scale, over a
quiet ambient aurora. Dialog text fields are flat pills on the glass
sheet. The QR code itself stays on plain white so it scans reliably,
and the Solid bubble style stays flat as chosen; Glass/Gradient bubble
styles keep their fill but carry no extra glass stack. On Android 12+
(API 31) glass sheets get a real window blur-behind (28dp); Android
Views expose no true in-window backdrop blur for the tab/nav bars, so
those keep the translucent material over the aurora. On older
versions the same material sits over the dimmed backdrop — nothing
breaks.

Phase 4 adds, all visual/tactile only (IDs, contacts, messages, keys
and the wire protocol are untouched, and there is still no INTERNET
permission):

- **Spring physics motion** — a damped-spring interpolator drives the
  tab capsule, staggered list entrances, and directional bubble
  entrances (outgoing from the right, incoming from the left). Opening
  a chat zooms from the tapped row. System animations-off is honored.
- **Haptics** — distinct taps for send, receive, reaction, long-press,
  tab switch and a stronger SOS pattern. Settings toggle; the phone's
  own touch-feedback setting is always respected.
- **Living aurora** — the background blobs drift slowly and brighten
  with real mesh activity (phones nearby + packets heard). It pauses
  when the app is hidden, calms down in Balanced mode, and can be
  turned off in Settings → Design.
- **Per-chat themes & bubble styles** — seven wallpaper/accent presets
  (Aurora, Ocean, Sunset, Forest, Violet, Rose, Mono) per chat from
  the palette button in the chat header, plus global Glass / Gradient
  / Solid bubble material. Stored on this phone only; your friend
  keeps their own look.
- **App icon variants** — blue (default), green, purple and dark
  launcher icons via activity-aliases, switchable in Settings.
- **Mesh radar** — the Nearby tab shows nearby phones as orbs on
  signal-strength rings (closer = stronger signal; Bluetooth cannot
  tell direction, so each phone keeps a fixed spot), with a blue pulse
  when a packet arrives and a green hop dot when your phone relays
  one onward.
- **Onboarding** — first launch walks through how messages hop phone
  to phone (animated), what the permissions are for, and inviting
  friends by sharing the app's own APK file over Bluetooth — no
  internet needed. Reopen it any time from Settings → "How Mesh
  Messenger works"; existing installs are never forced through it.

## App flow (iOS-style UI)

First launch shows the animated how-it-works onboarding, then profile
setup: pick a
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
- **Media is small and slow.** Photos/voice notes exist since v6.2 but are
  heavily compressed and can take minutes over Bluetooth (see Phase 3).
- **Delivery is best-effort.** If no chain of phones connects sender and
  recipient, the message waits: undelivered messages keep retrying for
  24 hours (store-and-forward on the sender's phone), but there is no
  server to hold them forever.
- Battery: Fast mode scanning/broadcasting uses noticeable battery.
  Adaptive duty cycling (v7.0, on by default) rests the radio between
  listening bursts when the screen is off and the mesh is quiet, but
  always-listening still costs more than a normal messenger.

## Building

Requirements: JDK 17, Android SDK (compileSdk 35), Gradle 8.9.
Unit tests: `gradle testReleaseUnitTest` (CI runs them as a gate
before building the APK; instrumented tests in `androidTest` are
compile-checked in CI and need a device/emulator to run).

```bash
gradle assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Every push to `main` also builds a signed release APK on GitHub Actions,
publishes it as a GitHub Release (`MeshMessenger.apk`), and uploads it as
the `MeshMessenger-apk` workflow artifact.

Tech: native Android, Kotlin, plain Views, Material 3. minSdk 26,
targetSdk 35 (Android 15, edge-to-edge handled in `SecureActivity`).
Contacts and messages are stored locally as vault-encrypted JSON — no
Room (see the v7.0 storage decision below), no analytics, no tracking,
no network calls of any kind.

## Security (v6.1 — Phase 2)

Chats are end-to-end encrypted once both phones hold each other's public
key — exchanged automatically in profile packets, or instantly by scanning
a QR code (Profile → My QR Code / Scan QR Code). IDs, contacts, messages
and keys carry over from earlier versions; v6.1 still talks to older
phones, which simply use the legacy encryption form below.

- Each install generates a long-term **EC P-256** identity keypair. The
  private key lives in the **Android Keystore** (hardware-backed where
  supported) and never leaves the phone; a software-key fallback in
  encrypted app-private storage covers devices without Keystore EC
  agreement.
- **Forward secrecy (pairwise).** Each phone also keeps a rotating
  ephemeral keypair (new epoch about every 7 days, or on demand in
  Settings → Security → Rotate encryption keys now; the previous epoch
  is kept about 7 more days so carried messages still arrive, then
  deleted). Message-bearing payloads to a v2 contact are encrypted with
  a per-direction symmetric hash-chain ratchet seeded from an epoch root
  that mixes long-term and ephemeral ECDH (X3DH-style), so every payload
  gets a fresh AES-256-GCM key and old keys are deleted as the chain
  advances. Short payloads are padded to a 128-byte size bucket.
  Honest guarantee: a past message stays protected even if both
  long-term keys are later extracted, **once** the chain has advanced
  past it and both sides' ephemeral keys for its epoch have been
  rotated away and deleted. Before that deletion, a full device
  compromise can still recompute the current epoch. Healing after a
  compromise happens at epoch rotation (both sides), not per message —
  there is no per-message DH ratchet. Typing/ack/read payloads and
  chats with older versions use the legacy static ECDH + HKDF +
  AES-256-GCM form and do not get forward secrecy.
- **Group chats** use a random 256-bit group key, distributed to each
  member inside the pairwise-encrypted channel (invites queue until the
  member's key is known — the key is never sent in plaintext). Removing
  a member rotates the group key. When every member runs v6.1+, each
  group payload also derives a per-sender, per-message key from the
  group key. That is key separation, **not** group forward secrecy: any
  holder of the group key can re-derive past group message keys. Real
  group forward secrecy needs sender-key distribution/rotation to
  possibly-offline members and is deferred rather than faked.
- **Encrypted local storage.** Contacts, messages, groups, group keys,
  ratchet state, identity, carried packets and the app-lock PIN hash
  are stored AES-256-GCM-encrypted under an Android Keystore key
  (`allowBackup=false` as before). Existing plaintext data migrates
  automatically on first launch. If a phone's Keystore is unavailable,
  storage falls back to the previous plaintext form so data is never
  lost — at-rest encryption then does not apply on that phone. The
  local profile photo file is not encrypted.
- **App lock** (Settings → Security): PIN (salted PBKDF2 hash) and/or
  the phone's device credential, locking after a chosen time away.
  With the lock on, notifications hide sender and content. It is a UI
  gate, not PIN-based encryption, and there is no in-app PIN recovery.
- **Screenshot protection** (optional, off by default): blocks
  screenshots/recording and blanks the Recents preview.
- **Disappearing messages:** per-chat timer (5 minutes – 7 days) set
  from chat info or the chat-list long-press menu, carried with every
  message so both phones delete their copy. The receiver's timer
  starts at receipt; copies already carried by relay phones cannot be
  recalled, and an older version on the other phone will not expire
  its copy.
- **Verified contacts:** contact info shows a **safety number** to
  compare in person and lets you mark the contact verified. If a
  contact's long-term key changes, the chat shows a warning and the
  verified mark is cleared until you acknowledge/re-verify. Ephemeral
  rotation alone raises no warning.
- **Panic wipe** (Settings → Danger zone, double confirmation):
  destroys messages, contacts, groups, keys, ratchet state, settings
  and the Mesh ID itself, deletes the Keystore keys so leftover
  ciphertext is dead, and returns to the welcome screen. Copies on
  other phones cannot be recalled.

Limitations, honestly: **metadata is still visible** to relay phones
(sender/recipient Mesh IDs, timing, size bucket) and profile packets
(name, about, public + ephemeral keys) are plaintext bootstrap.
**Sealed sender is deferred**: the packet header's sender/recipient IDs
are what relay dedup, smart routing and store-carry-forward key on, and
sealing the sender without a server would need rotating pseudonyms plus
trial decryption that would break those mechanisms as built. Partial
mitigations in place: random packet/message IDs on every send and
retry, and size-bucket padding. New security strings are English-only
for now; Myanmar falls back to English for them until translated.


## Messenger complete (v6.2 — Phase 3)

Everything below works offline over the same mesh, installs over v6.1
keeping the Mesh ID, contacts, messages and keys, and still declares no
`INTERNET` permission. Older phones ignore the new payload types and
keep relaying/carrying them for newer phones.

- **Photos.** Picked via the system photo picker (no storage
  permission), downscaled to at most 640px and JPEG-compressed to at
  most **48 KB**, with an optional caption. A tiny preview rides in the
  first chunk so the receiver sees something while the rest arrives,
  with "receiving n of m parts" progress. **Honest transfer reality:**
  one wire payload fragments into at most 16 BLE advertisements
  (~220 payload bytes each on extended-advertising phones), so a photo
  is sent as ~30–40 separately encrypted chunk messages, paced onto
  the air. Expect **minutes over Bluetooth**, longer through relays or
  retries; Wi-Fi Aware peers make it much faster. Phones without BLE
  extended advertising cannot send media at all (the app says so);
  text still works there. Direct/group media is end-to-end encrypted
  like text; the receiver acks only the completed file and the sender
  re-sends chunks on a slow retry until then.
- **Voice notes.** Recorded in-app (microphone permission asked only
  when recording), AMR-NB speech codec, **20 seconds / 40 KB max**,
  played back by tapping the bubble. Same chunking and timing as
  photos.
- **Stickers.** Built-in offline emoji sticker packs rendered large.
  Nothing is transferred but the emoji itself.
- **Polls.** Question plus 2–6 options in direct/group chats; tap to
  vote, one vote per person, changing your vote moves it, results
  tally live as votes arrive over the mesh.
- **Location sharing.** GPS fix from the phone (fine-location
  permission asked in-context; no internet, no map tiles). The bubble
  shows coordinates, tap copies them and offers a maps app if one is
  installed.
- **Contact cards.** Send your own card or a contact's (name, Mesh ID,
  public key); tapping a received card adds that contact, encrypted
  from the first message when the card carried a key.
- **Channels / broadcast announcements.** One owner posts **signed**
  announcements (separate EC signing key, pinned by receivers on first
  sight; announcements signed by another key are dropped) to a
  mesh-wide broadcast address every phone relays. Anyone who hears a
  channel can subscribe for notifications; unsubscribed channels still
  collect announcements silently and can be archived/deleted. Channel
  posts are **not encrypted** — they are public announcements — and
  show "Sent", never "Delivered" (no ack storm). Text announcements
  also get a copy addressed to each of the owner's contacts for
  store-carry-forward; media announcements are broadcast-only and are
  not retried, so a photo announcement can be missed by phones that
  were away.
- **SOS / emergency.** One tap (compose menu, Nearby tab, or chat
  attachment) sends an emergency message to every contact (encrypted
  where a key is held, retried until acked) **and** a plaintext
  broadcast every nearby phone hears and relays at once. A recent
  last-known location is attached when location permission was already
  granted; SOS never waits on a permission dialog or GPS fix, so it
  may go out without location. Receivers see it in the sender's chat
  with an SOS notification; unknown senders are added as contacts.
- **Drafts** are saved per chat as you type and shown in the chat
  list. **Starred messages**: long-press to star; a Starred filter
  chip and a starred-messages list (compose menu) collect them.
  **Scheduled messages** send at the chosen time from the mesh
  service loop (checked every 15 seconds) while the app/service runs;
  if the phone was off, they send late on next start, never silently
  dropped. Long-press a scheduled message to send now or cancel.
- **Chat folders / filters.** Filter chips above the chat list:
  All / Unread / Groups / Starred, plus custom folders (long-press a
  chat → Move to folder). **Global search** matches message text
  across chats and understands `from:name`, `type:photo|voice|poll|
  location|sticker|contact|sos|text`, `after:YYYY-MM-DD` and
  `before:YYYY-MM-DD` filters.
- **Encrypted backup export/import** (Settings → Backup). One file
  via the system file picker, encrypted with a user passphrase
  (PBKDF2-HMAC-SHA256, 210k iterations → AES-256-GCM). It contains the
  **Mesh ID**, name/about, contacts, groups including group keys,
  channels, messages (including media, starred and scheduled), drafts
  and settings — restoring keeps the same Mesh ID. Anyone with the
  file **and** passphrase can restore that history; there is no
  passphrase recovery. Not included: the app-lock PIN, ratchet/
  ephemeral state (chats re-key from fresh profiles after restore),
  and the Android Keystore identity private key, which is
  non-exportable by design — restoring such a backup on another phone
  keeps the Mesh ID but generates a fresh identity key, so contacts
  see the normal key-change warning and should re-verify safety
  numbers. A software-fallback identity key, when one exists, does
  travel inside the encrypted backup. Channel signing keys travel
  too when present; if they cannot, subscribers will drop new
  announcements signed by the replacement key.
- New permissions, both in-context only: `RECORD_AUDIO` (voice notes)
  and uncapped `ACCESS_FINE_LOCATION` (location/SOS on Android 13+;
  previously capped at Android 12 for Wi-Fi Aware). Denying either
  disables only that feature.
- New Phase 3 strings are English-only for now; Myanmar falls back to
  English for them until translated.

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

## Battery, scale, release (v7.0 — Phase 5)

All five phases complete. IDs, contacts, messages, keys and the wire
protocol are unchanged (profile packets gained one trailing
app-version field older versions ignore); v7.0 installs over v6.3 as
an update and still talks to older phones.

- **Adaptive duty cycling** (Settings → Battery, on by default). The
  radio plan follows permission-free signals only — screen on/off,
  charging, battery level, time of day, recent packets addressed to
  this phone, neighbour density, unsent mail waiting. No
  activity-recognition or motion permission. Screen on / charging /
  live conversation = Fast or Balanced exactly as before. Screen off
  and idle = **Saver** (10s listening / 20s asleep, low-power scan,
  ~1s advertising interval). Night + long idle, or battery ≤15% =
  **Deep saver** (8s / 52s, Wi-Fi Aware rested too). Unsent mail never
  deep-sleeps except on a dying battery, and any send or packet for
  you wakes the radio immediately. Honest trade-off: in saver modes
  an incoming message can wait for the next listening burst (up to
  ~20s in Saver, ~52s in Deep saver) — that delay is the battery
  saving. Relay traffic for other people does not count as activity,
  so a busy crowd cannot keep your radio awake all night.
- **Battery saver toggle** forces Saver even with the screen on.
  Settings shows the current radio mode and battery level live.
- **Per-device BLE tuning.** Fragment size now respects a conservative
  vendor quirk table (some Xiaomi/Huawei/Oppo-class stacks and
  pre-Android-9 extended advertising get smaller fragments up front),
  and if advertising actually fails with DATA_TOO_LARGE /
  INTERNAL_ERROR the cap steps down a tier (220→180→160→120→60→legacy
  8) and is remembered for that phone. Settings → Radio shows the
  phone's real capabilities (extended advertising, max data length,
  fragment size, multiple advertisements, offloaded scan
  filtering/batching, 2M/Coded PHY) and a reset for learned tuning.
- **Crash-safe queue.** Own message payloads are committed to a
  vault-encrypted outbox on disk *before* going on air; after a crash
  or kill they re-broadcast once on next start (receivers dedupe by
  message uid). All store/carry writes now `commit()` instead of
  async `apply()`, and each committed value keeps its previous copy:
  if a stored JSON value is ever corrupt, startup recovers the
  previous copy instead of treating it as empty and overwriting it.
- **Version gossip, no internet update check.** Profile packets carry
  the app version; Nearby shows each contact's version and, when a
  nearby phone runs a newer Mesh Messenger, prompts you to ask them
  to share the APK file (it installs as an update, keeping your ID
  and chats). There is deliberately no online update check — the app
  still has no INTERNET permission.
- **Languages.** Urdu, Hindi, Bengali and Arabic core UI added
  (93 strings each; the rest fall back to English), RTL mirroring for
  Urdu/Arabic, language picker extended.
- **Android 15.** compileSdk/targetSdk 35, AGP 8.7.3, CI installs
  android-35/build-tools 35. Edge-to-edge insets (system bars, cutout,
  keyboard) are applied in `SecureActivity`. targetSdk 36 is deferred:
  it would also need 16 KB page-size verification of native libraries
  (ZXing is pure Java; AndroidX/Material ship .so files) on a real
  device, which cannot be verified from CI alone.
- **Tests.** New unit tests for duty-cycle decisions, BLE caps,
  version compare, wire framing and packet fragmentation join the
  existing crypto/ratchet/backup/routing suites; CI runs
  `testReleaseUnitTest` as a gate before assembling the APK and
  compile-checks the new instrumented tests (`androidTest`, including
  a no-INTERNET-permission assertion) via `assembleReleaseAndroidTest`.
  Crypto tests use the pure cores (`Ratchet`, `BackupCrypto`,
  `ChannelSigning`) — `Crypto.kt` itself uses `android.util.Base64`
  and Keystore, so it is covered on-device, not on the JVM.
- **Store readiness (not submitted).** `docs/store-listing.md`,
  `docs/privacy-policy.md`, `docs/data-safety.md` and
  `docs/fdroid-metadata.yml` are ready-to-use drafts. Blockers that
  are the owner's call: a LICENSE file (repo has none; F-Droid
  requires a FOSS license), store screenshots/feature graphic, a
  hosted privacy-policy URL, Play developer account + testing track,
  and a Gradle wrapper or pinned recipe for F-Droid's source build.
  F-Droid-signed builds would not install over the GitHub-signed APK
  (different signature) — pick one source per phone.
- **Room migration: deliberately deferred.** The vault-encrypted JSON
  store works, survives upgrades, and is now crash-safe with
  previous-copy recovery. Room would need kapt/ksp code generation
  and a full data migration of every store key (contacts, messages,
  groups, channels, ratchet-adjacent state) with no compiler available
  during development to verify it — a botched migration risks the
  exact data (Mesh ID, keys, chats) this app promises to preserve,
  for a query-performance benefit the current data sizes (whole-JSON
  reads, throttled writes) do not need yet. Revisit if message counts
  grow to where whole-file JSON rewrites measurably jank; the
  migration path then is: add Room beside the JSON store, dual-write,
  verify counts, then cut over — never a flag-day replace.
