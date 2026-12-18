# Store listing draft (Play Store / F-Droid)

Ready-to-paste listing text. Nothing here has been submitted anywhere;
publishing is the owner's decision. Honest permission note: the app
declares INTERNET only because Android requires it for the Wi-Fi Direct
phone-to-phone socket used for fast nearby photos/voice; there is no
server and the app makes no internet connection.

## App name

Mesh Messenger

## Short description (80 chars max)

Offline mesh messaging over Bluetooth. No internet, no server, no sign-up.

## Full description

Mesh Messenger is messaging for when there is no internet — shutdowns,
disasters, remote areas, crowded events, or simply places with no
signal.

There is no server, no account and no sign-up. Your phone creates its
own Mesh ID, and messages travel phone-to-phone over Bluetooth LE,
relaying through other Mesh Messenger phones nearby. The more people
around you have the app, the further messages can travel. A phone can
also carry a message in a pocket and deliver it hours later when it
meets the recipient or another relay (store-carry-forward).

Photos and voice notes to a nearby friend can travel over Wi-Fi
Direct, phone-to-phone with no hotspot or router. Android requires the
INTERNET permission for that local socket, so it appears in the app's
permission list — but there is no server and the app makes no internet
connection.

Features:

- End-to-end encrypted chats with forward secrecy (rotating ephemeral
  keys + a per-message key chain), group chats, broadcast channels
- Photos, voice notes, location sharing, polls, stickers, SOS
  broadcast, scheduled and disappearing messages
- QR-code contact exchange with safety-number verification
- Encrypted backup file (your passphrase, your file — no cloud)
- App lock, screenshot protection, panic wipe
- Adaptive battery duty cycling and a battery saver mode
- English, Myanmar, Urdu, Hindi, Bengali and Arabic
- Works on Android 8.0+; extended-advertising phones send larger
  fragments, older phones still work with smaller ones

Honest limits: messages only reach as far as nearby Mesh Messenger
phones can relay them. Bluetooth must stay on. There is nobody to
recover your account or chats for you — keep your encrypted backup
safe. Relay phones can see who is messaging whom, but not message
content.

## Category / tags

Communication; offline, mesh, bluetooth, encrypted, emergency

## Content rating notes

User-to-user messaging with no server and no content moderation
possible (there is no server to moderate on). Users can block contacts
and delete chats locally. No ads, no in-app purchases, no data
collection.

## Release notes (v7.0)

Phase 5 — battery, scale, release: adaptive duty cycling (scan bursts
when the screen is off and the mesh is quiet), battery saver mode,
per-device Bluetooth tuning with radio diagnostics, crash-safe message
queue with corruption recovery, version gossip over the mesh (a nearby
newer phone prompts you to ask for its APK), Urdu/Hindi/Bengali/Arabic
translations, Android 15 (targetSdk 35) support, and a unit-test gate
in CI.

## Assets still needed before submitting

- Feature graphic (1024×500) and phone screenshots (chats, nearby
  radar, settings battery/radio, onboarding)
- A public privacy-policy URL (draft in `docs/privacy-policy.md` —
  host it, e.g. in the GitHub repo, and link the raw/rendered page)
- Play: developer account, data-safety form (notes in
  `docs/data-safety.md`), target API compliance (targetSdk 35 ✓),
  closed-testing track requirements for new personal accounts
- F-Droid: metadata draft in `docs/fdroid-metadata.yml`; F-Droid builds
  from source, so the repo must build reproducibly with their toolchain
  (Gradle wrapper is not committed — CI pins Gradle 8.9; F-Droid
  submission would need the wrapper or a `gradle` build recipe entry)
