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

- **My Signet** on the same phone, over NIP-55, or over NIP-46. The
  identity key is never on the phone.
- **A child's phone** signs with the child's dependant identity, through
  the guardian's My Signet.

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
  - sign-in with My Signet or another NIP-55 signer app.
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
  - a call no longer hangs up on someone whose presence is late but whose media is still flowing.
- **Next:**
  - a child's phone signing through the guardian's My Signet (NIP-46);
  - Android telecom (`ConnectionService`) for calls;
  - an emulator test of a call between two phones.

### Shared call relay

Under **Family › This phone › Call servers**, a phone can use a TURN relay
with either a static login or an HTTPS login service. For the latter, enter
the operator's HTTPS address and access code. Kinclude asks the service for a
temporary login when the phone starts or joins a call. A static TURN login
takes precedence. The phone keeps the access code in encrypted device storage
and asks for a new login during a long call. Enter the access code again when
setting up another phone or restoring a backup there.

Ordinary calls can start and try a direct connection, including when the
login service cannot be reached. With **Always relay calls** enabled, a
working relay login is required. The service can also issue logins to
KithMoot using the same response format.
See [KithMoot's TURN issuer contract](https://github.com/forgesworn/kithmoot/blob/main/deploy/turn-credentials.md).

## Order of work, as first planned

1. App shell: sign-in, the three tabs, the relay pool, the household on
   disk.
2. Chats and a conversation, with the oversight line, receipts and the
   Growing up gate.
3. Pairing by QR, invitations and approvals, the family tab.
4. Calls: WebRTC, the call screen, telecom ringing.
5. Background service and notifications; the emergency notification.
6. Instrumented tests on an emulator: two phones, a family room, a call.
