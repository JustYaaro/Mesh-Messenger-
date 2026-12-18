# Play Data safety form — draft answers

For the owner's Play Console submission. Every answer follows from one
fact: no server, no SDKs that collect data, and no internet
connection (INTERNET is declared only because Android requires it for
the Wi-Fi Direct phone-to-phone socket).

- Does your app collect or share any of the required user data types?
  **No.** Nothing leaves the phone except mesh packets to nearby
  phones chosen by the user, which is user-to-user communication the
  user initiates, not collection by the developer. (Play's guidance:
  data processed only on-device and data the user sends to other users
  is not "collected" by the developer.)
- Is all user data encrypted in transit? Chats are end-to-end
  encrypted over the mesh; profile/SOS/channel packets are plaintext
  by design (disclose in listing + privacy policy). If the form asks,
  answer honestly rather than claiming universal encryption.
- Can users request data deletion? Data is local: delete chats, clear
  app data, panic wipe, or uninstall. No account exists to delete.
- Data types to declare if Play insists on the messaging category:
  messages (shared with other users, not collected), approximate/
  precise location only when the user shares it (shared with chosen
  recipients, not collected), photos/voice only when the user sends
  them. Mark "not collected", "shared only at user direction",
  "encrypted in transit" for chats.
- No ads, no advertising ID, no analytics, no crash reporting.

## Permissions declaration notes (Play review)

- `BLUETOOTH_SCAN` with `neverForLocation`: mesh discovery only.
- `ACCESS_FINE_LOCATION`: Wi-Fi Aware on Android ≤12 plus user-initiated
  location sharing/SOS. Expect Play to ask for a prominent disclosure
  and a demo video; the in-context permission rationale strings in the
  app already explain it.
- Foreground service type `connectedDevice`: keeps BLE mesh alive;
  declare the use case (peer-to-peer messaging relay) in Play Console.
- No `QUERY_ALL_PACKAGES`, no accessibility, no SMS/call-log access.

## F-Droid notes

- No proprietary dependencies; ZXing + AndroidX are FOSS.
- Anti-features: none expected (no tracking, no non-free network
  services — there is no network at all).
- F-Droid builds from source and signs with their key, so F-Droid
  builds will not install over the GitHub-signed APK (different
  signature) — users must pick one source. Say so in the listing.
