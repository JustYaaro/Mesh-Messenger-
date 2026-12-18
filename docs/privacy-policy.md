# Mesh Messenger — Privacy Policy (draft)

Last updated: v7.1. Host this file at a public URL before any store
submission and link it from the listing.

## The short version

Mesh Messenger has no server, no account and no internet connection.
Android requires the INTERNET permission for the Wi-Fi Direct
phone-to-phone socket used for fast nearby photos/voice notes, so the
permission is declared for that local socket only; the app sends
nothing to us or to anyone over the internet. We collect no data,
because there is nowhere for data to go.

## What stays on your phone

Your Mesh ID, display name, contacts, messages, group keys, encryption
keys and settings are stored only on your phone, encrypted at rest
with a key in the Android Keystore. Android cloud backup is disabled
for the app (`allowBackup=false`). Deleting the app, clearing its
data, or using the in-app panic wipe destroys this data on that phone.

## What travels over the mesh

Messages travel phone-to-phone over Bluetooth LE (and Wi-Fi Aware
discovery messages where supported). Photos and voice notes to a
nearby contact may also travel over a Wi-Fi Direct socket between the
two phones — the same end-to-end-encrypted packets, no hotspot, no
router, no internet. Chats are end-to-end encrypted
once keys are exchanged; group chats use a shared group key. Relay
phones that forward your packets can see sender/recipient Mesh IDs,
timing and packet size, but not encrypted content. Profile packets
(display name, about text, public keys, app version) are broadcast in
plaintext to contacts so key exchange can bootstrap — do not put
anything secret in your display name or about text. SOS broadcasts and
channel announcements are plaintext by design.

Copies of messages exist on the phones of the people you message and,
briefly, as carried relay packets on phones in between. We cannot
recall or delete copies on other people's phones.

## Permissions and why

- Bluetooth (scan/advertise/connect): the mesh radio itself. Scanning
  is declared `neverForLocation`.
- Nearby Wi-Fi devices / fine location (older Android): Wi-Fi Aware
  discovery; location is also read, only when you ask, for location
  sharing and SOS. It is read from GPS on the phone and sent only to
  the people you choose, over the mesh.
- Camera: scanning Mesh QR codes, only when you open the scanner.
- Microphone: voice notes, only while recording.
- Notifications: message alerts and the foreground-service notice.
- Vibrate: haptic feedback and the SOS pattern.

No advertising ID, no analytics, no crash reporting, no third-party
SDKs that phone home. The only libraries are AndroidX/Material and
ZXing (QR codes), all running locally.

## Backups

The optional backup is a single file encrypted with a passphrase you
choose. Anyone with the file and passphrase can restore it. We never
see it; there is no passphrase recovery.

## Children

The app is a general-purpose messenger with no server-side content.
Parents should supervise messaging as with any messenger.

## Contact

Via the project's GitHub repository issues page.
