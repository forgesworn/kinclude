# The Kinclude Android app

**Status:** being built, 2026-11-05. The Kotlin core (`android/core`) and
the relay pool (`android/net`) are built and tested here, against the
TypeScript library's vectors and scenarios and a real WebSocket relay. The
app (`android/app`) is built and its unit tests run on GitHub's runners by
`.github/workflows/android.yml`, which uploads the debug APK: the machine
this was written on cannot reach `dl.google.com`, which serves the Android
SDK and Google's Maven repository. Kinclude is app only: the web client in
`app/` is a test harness for the protocol, not a product.

## How it should feel

Like WhatsApp and Signal: one place for every conversation, a call a tap
away, and nothing to learn. What is different is shown where it matters,
in the same plain words as the site, and nowhere else.

### Three tabs

1. **Chats.** One row per room:
   - the room's name, the last message and its time;
   - an unread count;
   - a small "Call" mark while a call is on.

   Rooms with unread messages come first, then the newest. A floating
   button starts a new room (adults) or opens the family (children).
   Invitations and approvals waiting on you sit at the top of the list, as
   Signal shows message requests.
2. **Calls.** Recent calls by room, from the room's own history (who
   joined, when, voice or video), with a call-back button.
3. **Family.**
   - **For a parent:** each child, their oversight ("Growing up") and the
     "Ask to move" control; pairing a new child with a QR code; and the
     people you know (later filled from My Signet's kin and kith).
   - **For a child:** their guardians, their own oversight in their own
     words, and scanning a guardian's code.

### A conversation

- **Messages** are bubbles, with yours on the right and a time under each.
  Long-press a message to reply or withdraw it.
- **The top bar** shows the room's name, with voice and video call
  buttons on the right.
- **The oversight line.** A thin line under the top bar, for example
  "Dad can read this chat, and you'll see when he has". Tap it to see who
  is in the room and why. It is drawn from the room's signed state, never
  from a setting. It is there all the time, as Signal keeps its
  safety-number notice to hand.
- **Receipts and emergency openings** appear in the timeline as small
  centred notes ("Dad read this conversation · 19:42"), like WhatsApp's
  date separators.
- **For a guardian at Growing up,** the composer area shows "Read, and
  show that I did" until they tap it.
- **For a guardian at Nearly grown,** the conversation is shut, with
  "Open in an emergency" behind a confirmation that says who will be told.

### Calls

- **Ringing** goes through Android's own calling system (telecom
  `ConnectionService`), so an incoming call rings on the lock screen and
  shows in the system's call log, as WhatsApp's and Signal's do.
- **The call screen** is full screen: the other people's video in a
  grid, your own in a corner, and mute, camera, speaker and hang-up along
  the bottom.
- **With KithMoot.** Calls use KithMoot's roster, signals and call bells
  (protocol §8), so a family room's call reaches a KithMoot app in it, and
  a KithMoot room's call reaches Kinclude. A call answered in either app
  stops the person's other phones ringing.
- **Being in a room.** A phone shows as here only while the room is on
  screen with Kinclude in front, or while it is on the room's call. Then,
  as KithMoot's apps do, it keeps a silent connection to the others here:
  nothing is sent or played until both are on the call.
- **Call servers** are never a default. A person types one in, or pairs
  the phone with a Spry call server by the link its owner gives them
  (Family → Call servers). The room's own phone may share it with the room.
- **Implementation.** `RoomCall` in `android/core` keeps the rules; the
  app supplies WebRTC through `CallEnvironment`, using the maintained
  `io.github.webrtc-sdk:android` build KithMoot already pins.

### Background and notifications

- **No Google push.** A foreground service keeps the relay connections
  open and raises the notifications: KithMoot's `BackgroundCallListenerService`
  pattern.
- **Messages** notify per room.
- **An emergency opening** notifies the child at once, at high priority,
  and the notice cannot be silenced from inside Kinclude.

### Sign-in

- **My Signet** on the same phone, over NIP-55. The identity key is never
  on the phone. (The manifest asks to see `nostrsigner:` apps; without
  that, Android 11 and later hide them and the button never shows.)
- **A signer on another device**, over NIP-46: My Signet on another phone,
  a Heartwood, or any bunker. Paste its `bunker://` link, or show a
  `nostrconnect://` code for it to scan; the code is answered on this
  phone's relays. Only the phone's client key for the signer is kept, in
  the sealed identity file and in a backup. The person's own key is asked
  for rarely (a room credential, which lasts a year; sending or opening an
  invitation; a family relay's sign-in), so the signer must be reachable
  then, not all the time. A signer that answers `auth_url` has its page
  opened, https only.
- **A child's phone** signs with the child's dependant identity: My Signet
  on the child's phone, backed by the family Heartwood, over NIP-55, or any
  signer by its link or by scanning Kinclude's code. A child's signer is
  asked for signatures only (room credentials, statements, relay
  sign-in), never NIP-44 (`DependantSigner`); My Signet's gate may put a
  signature to a parent first. Pairing with a parent in Kinclude stays, as
  My Signet does not tell apps who a child's guardian is.

## What comes from KithMoot's Android client

The submodule `android/vendor/kithmoot-android` (pinned):

- `:protocol`, already used;
- from `:app`, to lift with attribution rather than depend on:
  - the OkHttp relay pool,
  - the WebRTC peer and video surfaces,
  - the telecom `ConnectionService`,
  - the background listener service.

Kinclude's screens are its own.

## Where it stands

- **Done and built in CI:**
  - the three tabs, chats and conversations, the oversight line, receipts
    and the read gate, the emergency opening;
  - pairing by QR code (shown, and scanned with the camera) and pasted
    code, people you know, settings;
  - voice and video calls over WebRTC;
  - the background service, message, call and emergency notifications,
    and ringing on the lock screen (a full-screen CallStyle notification);
  - sign-in with My Signet or another NIP-55 signer app, or with a signer
    on another device (NIP-46).
- **Tested on an Android 14 emulator in CI** (`app/src/androidTest`),
  against the offline relay:
  - setting up, making a room and sending a message;
  - two people, one the app driven through its screens and one a
    household running in the test: an invitation from somebody the app's
    person knows, accepted, and messages both ways.

  Each step is saved as a screenshot in the `emulator-screens-and-report`
  artifact.
- **On real phones (9 December 2026),** a Pixel 8 running GrapheneOS and a OnePlus 8T: pairing, a family room, messages both ways, a background notification, a voice call and a tier move by agreement. Family-test APKs are built and signed with `android/scripts/build-family-test.sh`.
- **Ready for family use (0.2.0):**
  - an encrypted backup and restore of each phone (key, rooms and settings, locked with PBKDF2-SHA256 and AES-256-GCM);
  - NIP-42 sign-in, so a family can run its own private relay;
  - calls start only from a phone with a TURN server of its own, while anyone can join;
  - a call no longer hangs up on someone whose presence is late but whose media is still flowing.
- **First public release (0.2.1):** on GitHub releases and Zapstore, signed with Kinclude's release key (`android/scripts/build-release.sh`). Builds signed with the family-test key can't be updated by it: back up, uninstall, install, restore.
  - KithMoot's Android protocol module at v0.6.227;
  - a live call takes fresh logins from a call server that hands out short ones;
  - a new invitation shows in the chats list at once.
- **Alongside the KithMoot app (unreleased):**
  - **KithMoot rooms.** An adult's phone joins a KithMoot group room from its link, such as a game's world chat, and reads and writes there. It is listed apart from the family rooms, and the screen says that Kinclude's approvals and oversight do not apply. A child's phone never joins one. Text and calls; no reactions or files yet.
  - **KithMoot users in a family room.** Once an adult is approved and invited, the room's own phone can send them a KithMoot link. Their KithMoot app opens it, and its key request counts as their arrival. The same approvals decide whether they are let in, and the link lets in nobody else. Only adults: a parent's own app must apply the oversight rules, and a child's signer cannot do what KithMoot asks.
  - **Bots.** A bot that carries KithMoot's ownership proof shows as its owner's ("Mum's bot"), in both kinds of room. In a family room a bot is approved like any other adult.
  - **Ringing** stops on a phone once its person has answered on another of their phones.
  - **Tested against the real KithMoot.** In CI, KithMoot's own agent, pinned, makes and joins rooms with Kinclude over the offline relay (`net/src/test/.../KithMootInteropTest.kt`).
  - **Calls between Kinclude and KithMoot.** Kinclude's calls now run on KithMoot's roster, signals and call bells, in family rooms and KithMoot rooms alike. Tested against KithMoot's own code in CI (`net/src/test/.../KithMootCallWireTest.kt`).
  - **A shared call server.** A phone pairs with a Spry call server the KithMoot way, from its owner's link, and the room's own phone may share it with the room. Never on by default.
- **Next:**
  - a child's phone signing through the guardian's My Signet (NIP-46);
  - Android telecom (`ConnectionService`) for calls;
  - an emulator test of a call between two phones.

## Order of work, as first planned

1. App shell: sign-in, the three tabs, the relay pool, the household on
   disk.
2. Chats and a conversation, with the oversight line, receipts and the
   Growing up gate.
3. Pairing by QR, invitations and approvals, the family tab.
4. Calls: WebRTC, the call screen, telecom ringing.
5. Background service and notifications; the emergency notification.
6. Instrumented tests on an emulator: two phones, a family room, a call.
