# Mesh Messenger

An offline messenger for internet-shutdown situations. **No internet, no
WiFi, no hotspot, no login, no server, no pairing.** Phones pass text
messages to each other over Bluetooth LE broadcast, relaying phone-to-phone
like a mesh — so the more people nearby have the app, the further a message
can travel.

The app does not even declare the `INTERNET` permission: it cannot use the
internet if it wanted to.

## App flow (v2.0 — iOS-style UI)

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
- **No encryption yet.** Packets are addressed by ID and other phones
  ignore messages not meant for them, but a determined listener with the
  right tools could read broadcast text. Do not send secrets in v1.
  End-to-end encryption is planned future work.
- **No delivery guarantee.** If no chain of phones connects sender and
  recipient, the message simply never arrives. There is no server to hold
  it. (Store-and-forward — phones carrying messages and delivering them
  later when they meet the recipient — is planned future work.)
- Battery: continuous Bluetooth scanning/broadcasting uses noticeable
  battery. That is the price of always listening during a shutdown.

## Building

Requirements: JDK 17, Android SDK (compileSdk 34), Gradle 8.9.

```bash
gradle assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Every push to `main` also builds a debug APK on GitHub Actions and uploads
it as the `MeshMessenger-debug-apk` workflow artifact.

Tech: native Android, Kotlin, plain Views, Material 3. minSdk 26,
targetSdk 34. Contacts and messages are stored locally as JSON — no Room,
no analytics, no tracking, no network calls of any kind.
