# Call-server pairing: faults found in review, and what this branch does

**Status:** experimental, on the local branch `fix/call-server-faults`, cut
from `main` at `07e889d` (Kinclude 0.2.5). Nothing here is on `main`, pushed,
or released. Android only: the web app has no call-server client.

A review of the call-server pairing on `main` (the Spry pairing committed
there from 11 December 2026) found four faults and some smaller ones. Each
was checked against `main` and against the real node's code
(`spry-turn/crates/spry-access/src/lib.rs`) before anything was changed.
This note says, fault by fault, what was wrong, what changed and where, how
it was tested, and what was not tested. It is written so that the parts
that work can be lifted out one at a time.

Paths are under `android/`.

## 1. A shared call server was taken from anyone in the room

**Was:** any admitted member's descriptor was taken as the room's shared
server; the last offer replaced the one before; nobody was asked. Every
call then asked that member's node for a login, so its owner saw the
phone's internet address, "Always relay calls" or not. A child's phone did
the same.

**Now:**

- `core/.../Spry.kt`, `RoomSpry`: offers are kept per member
  (`offers`), and one is used only if `accepts(host, from)` says the
  phone's person agreed. An offer not agreed to is never contacted.
  `shared()` keeps the offer already in use while it stands, so a second
  member's offer cannot displace it. A removed member's offer is dropped.
  `offered()` lists what is on offer, for the screen.
- `core/.../Call.kt`, `onDescriptor`: passes on who made the offer.
- `app/.../AppGraph.kt`: `usesSharedCallServer`, `setUseSharedCallServer`.
  The answer is kept on the phone, per room and per host (`spry.use.<room>`).
- `app/.../ui/Chat.kt`, `SharedCallServers`: in the room's people list,
  "*Name* shares a call server here", with a switch and a plain statement
  that whoever runs it can see this phone's internet address.

**A child's phone: an open choice, marked as one.**
`ChildSharedServerRule` (in `Spry.kt`) has three rules; the one built in is
`AppGraph.CHILD_SHARED_CALL_SERVER = GUARDIAN_ONLY`: a child's phone uses
only a server one of its own guardians shares, without asking, and nobody
else's. The others are `NEVER` and `ASK_CHILD`. Which is right is for the
owner and KithMoot's maintainer to decide; changing it is that one constant.

**Tested** (fake node): `SpryTest.theMakerSharesAndAMemberWhoNeverPaired…`
(not used, and the node not asked, until agreed),
`anotherMembersOfferDoesNotDisplaceTheOneInUse` (second offer listed, its
node never contacted; a removed member's offer goes).
**Not tested:** the screen; the child rule in the app (it is a few lines in
`AppGraph`, with no unit test); two phones for real.

## 2. Withdrawing could report success when it had failed

**Was:** turning sharing off swallowed a failed removal and the screen still
promised access would end within five minutes. The phone then marked its
own grant as withdrawn, and since the node renews a room's grant in place,
could lose its own server in that room until restart. Unpairing deleted the
pairing's key even when the node had refused or not answered, and that key
is the only thing that can remove the pairing. "Forget this phone" never
told the node. Pairings left behind count against the node's limit of 16.

**Now:**

- `RoomSpry.stopSharing` throws, and changes nothing, when the node does
  not confirm. `AppGraph.setShareCallServer` leaves the switch on; the
  screen (`ShareCallServer` in `ui/Chat.kt`) says the server is still shared.
- `RoomSpry.maintainLocked`: a grant that comes back with a token withdrawn
  earlier is this phone's own again, so it cannot lock itself out.
- `SpryClient.unpair` throws unless the node confirmed; a 403 means the node
  no longer holds the pairing, which counts as done.
  `AppGraph.unpairCallServer` keeps the key and stays paired on failure.
  The settings screen (`CallServerPairing` in `ui/Family.kt`) says so, and
  then offers "Remove from this phone only", stating that the node keeps
  the pairing against its 16 until its owner removes it there.
- `AppGraph.forget` tells the node before the key is gone. It does not wait
  for the answer (15 second limit), so a node that cannot be reached still
  keeps the pairing; that is logged, not shown.
- `RoomSpry.leave` returns whether the node confirmed. **Nothing uses the
  answer yet:** leaving a room still does not say when the grant was left
  behind. It expires on its own.

**Tested** (fake node): `turningSharingOffIsNotDoneUntilTheNodeConfirms`,
`aPairingTheNodeDroppedIsSaidAndUnpairingWaitsForTheNode`,
`theNodesSixteenPairingsAreItsLimit`.
**Not tested:** the screens; `forget`; whether the real node gives the same
token when a grant is renewed (read from its code, not run).

## 3. Failures were silent

**Was:** `RoomSpry.problem` was recorded and never shown. The settings
screen said "Paired" from the stored file alone. When no call server
answered, a call fell back to the typed list, by default Cloudflare's STUN:
direct between the phones with "Always relay calls" off, and no route at
all, with nothing said, with it on. The call screen opened even when
joining had failed.

**Now:**

- `RoomSpry.maintainLocked`: a 403 to a grant request is the node saying it
  no longer holds the pairing (`SPRY_DROPPED`); `onDropped` tells the app.
  `AppGraph.spryDropped` is kept until the person unpairs or pairs again,
  and the settings screen says the node no longer knows this phone instead
  of "Paired".
- `RoomCall.join` (`Call.kt`): with "Always relay calls" on and no server
  that relays, the call is not started and `CallException` says why. With
  it off, `RoomCall.notice` says the call server could not be reached and
  that the call is going directly, so each phone can see the other's
  address; the call screen shows it.
- `rememberCall` (`ui/Chat.kt`): the call screen opens only for a call that
  was joined; a failure is shown in a dialog.
- `RoomSpry.prepare`/`renew`: the problem is cleared at the start of each,
  not midway, so one found while renewing the grant survives to be shown.

**Tested** (fake node): the dropped pairing, in
`aPairingTheNodeDroppedIsSaidAndUnpairingWaitsForTheNode`.
**Not tested:** `RoomCall.join`'s refusal and `notice` have no unit test;
none of the screens has been run. A problem that arises while a call is
already on (a renewal failing) is still not shown.

## 4. Tested only against a fake node

**Was:** the real node answers a used or expired pairing link with 401; the
app and its fake expected 403, so the person was told the server "could not
be reached".

**Now:** the app treats 401 and 403 alike for a link, and says the link was
used or expired or the node is at its 16 pairings (the node gives 401 for
all three). The fake (`FakeSpry` in `SpryTest.kt`) now answers as the real
node's code does: 401 for a link, 403 "no longer paired" for a grant, 403
for removing a pairing it does not hold, and the limit of 16.

**Not done:** a run against a real node. Everything above is against the
fake. Until that run, read "tested" as "the logic holds against a fake
written from the node's source".

## Smaller points

- **A restored phone went back to Cloudflare's STUN** even if its owner had
  removed every call server. `Backup.kt`: `callServers` is null in a backup
  from before they were kept and empty when the person removed them all;
  `AppGraph.restore` now brings an empty list back as empty. Not tested
  beyond the existing `BackupTest`.
- **TURN passwords in logs:** nothing on `main` logs an `IceServer`, and
  nothing here does. `IceServer` is still a data class whose `toString`
  would print the password; not changed.
- **Nodes in managed-rooms mode refusing this pairing:** not looked at.
- **Flaky tests on `main`:** `Nip46Test.anApprovalPageIsHandedOn…` and
  `CallTest.anOpenRoomConnectsSilently…` each failed once in CI and pass
  here. Not looked at.

## How often a phone asks the node (unchanged by this branch)

Read from the code, not measured.

- **No timer outside a call.** A room left open asks the node for nothing
  on a clock. `RoomSpry.maintain` runs when the room's call is first set
  up, when the room's roster of devices changes (`Call.kt`, `onRoster`),
  and when the person pairs or changes sharing. It asks for a grant only
  when the one held has under six minutes left (`SPRY_REGRANT_SECONDS`;
  a grant lasts about 30 days), and writes device keys only when there is
  a key to add, remove or seal.
- **During a call only**, each device on it checks every 30 seconds
  (`heartbeatMs`) and fetches a new login when the one held has under 90
  seconds left (`SPRY_RENEW_SECONDS`). A login lasts five minutes, so that
  is one credentials request about every three and a half minutes, per
  device, per call server it uses (its own, and a shared one it agreed to).
- Joining a call asks once (`prepare`): the grant if due, then a login.

## What was run

`./gradlew :core:test :net:test :app:compileDebugKotlin` with JDK 21: 77
tests, 5 skipped (they need a live relay or a KithMoot build), none failed;
the app compiles. No APK was built or installed, and no phone was used.
