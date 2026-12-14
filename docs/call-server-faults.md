# Call-server pairing: faults found in review, and what this branch does

**Status:** experimental, on the local branch `fix/call-server-faults`, cut
from `main` at `07e889d` (Kinclude 0.2.5). Nothing here is on `main`, pushed,
or released. Android only: the web app has no call-server client.

Commits: `002ff8d` (the fixes), `a30f411` (a note), then the rework to
follow KithMoot. This note describes the branch as it now stands.

A review of the call-server pairing on `main` (the Spry pairing committed
there from 11 December 2026) found four faults and some smaller ones. Each
was checked against `main` and against the real node's code
(`spry-turn/crates/spry-access/src/lib.rs`) before anything was changed.
This note says, fault by fault, what was wrong, what changed and where, how
it was tested, and what was not tested. It is written so that the parts
that work can be lifted out one at a time.

Paths are under `android/`.

## Following KithMoot

KithMoot's maintainer asked (14 December 2026) that these fixes behave as KithMoot already
does, since he means this code to move into a shared library. The first
commit on this branch (`002ff8d`) did not; the second reworked it. Where
each part stands, against kithmoot-android `main` at `83733c1d` (read, not
run; paths under `app/src/main/kotlin/dev/forgesworn/kithmoot/`):

| Part | KithMoot | This branch |
|---|---|---|
| Per-host check | `media/SpryRoomAccess.kt:193` `mayUse(host)`, rule `media/SpryMemberRelay.kt:58` `memberRelayAllowed` | Same shape: `RoomSpry(mayUse = …)`; the rule is copied unchanged as `memberRelayAllowed` in `Spry.kt` |
| Who "host" is | The member who runs the server: the one unmarked publisher of the offer (`spryOfferHost`, `SpryMemberRelay.kt:34`); a marked copy names nobody | Same: `spryOfferHost` in `Spry.kt` |
| Where a choice is kept | On the device, once per host member, for every room (`SpryConsentStore`) | Same: `spry.consent`, entries `<me>:<host>` |
| Stop sharing | Off on the phone first, then the node; `false` if not confirmed; 403 counts as removed (`SpryRoomAccess.kt:444-466`) | Same: `RoomSpry.stopSharing` |
| Unpair, node unreachable | Pairing kept, "could not be unpaired" (`ui/RoomViewModel.kt:2523-2540`) | Same: `AppGraph.unpairCallServer` |

**Where this branch differs from KithMoot, on purpose:**

- **A 403 on unpair counts as unpaired.** The node answers 403 when it no
  longer holds the pairing. KithMoot treats that as a failure.
- **A withdrawn token that comes back as the phone's own is un-withdrawn**
  (`RoomSpry.maintainLocked`).
- **"Stop using".** A person can say no to a host they were using, and take
  it back (`spry.declined`). KithMoot keeps consents and has no way to
  withdraw one.
- **A child's phone** does not use KithMoot's rule at all; see below.

## 1. A shared call server was taken from anyone in the room

**Was:** any admitted member's descriptor was taken as the room's shared
server; the last offer replaced the one before; nobody was asked. Every
call then asked that member's node for a login, so its owner saw the
phone's internet address. A child's phone did the same.

**Now, on an adult's phone, KithMoot's rule:**

- With "Always relay calls" **off**, a member's server is used without
  asking: the phone's address is in the call's candidates anyway. **This is
  the reviewer's claim 3 still standing for that case**, by the KithMoot maintainer's
  request to match KithMoot; see the questions below.
- With it **on**, a member's server is used only after a one-time choice
  naming that member, kept on the phone for every room.
- A server the room cannot attribute to one member (only a marked copy has
  arrived, or two members publish it unmarked) is not used with it on.
- An offer the phone may not use is never contacted. A second offer does
  not displace the one in use. A removed member's offer goes with them.

Code: `core/.../Spry.kt` (`RoomSpry.onSharedOffer`, `live`, `shared`,
`offered`, `spryOfferHost`, `memberRelayAllowed`); `core/.../Call.kt`
(`onDescriptor` passes on who published); `app/.../AppGraph.kt`
(`mayUseCallServer`, `setUseCallServer`); `app/.../ui/Chat.kt`
(`SharedCallServers`, in the room's people list).

**A child's phone: the KithMoot maintainer's view of 14 December 2026; the owner, asked the
same day, said to go with a clear line of direction, and this is being
built as the working rule. Not yet a decision with both names.** His rule: a guardian's own server without asking; any
other member's only after a guardian approves that host, sent privately to
the child's phone; the child can always stop using or sharing, but cannot
pair a node or start sharing; at *Nearly grown* the child decides like an
adult, with guardians told.

Built now (`AppGraph.mayUseCallServer`, and the screens):

- a server one of the child's own guardians runs is used without asking,
  whatever "Always relay calls" says;
- any other host is refused. **There is no way yet for a guardian to
  approve one**, so a child's phone simply cannot use a non-guardian's
  server;
- the child can stop using a guardian's server, and take that back;
- a child's phone shows no pairing box; one already paired can only unpair.
  It does not share in rooms it made, and the share switch shows only when
  sharing is already on, to turn it off.

Not built, waiting on the owner and KithMoot's maintainer agreeing the rule: the
guardian's approval and *Nearly grown*. The private path exists: a
guardian's phone already sends a child's phone gift wraps addressed to the
child phone's own inbox key (`Household.onWrap`, `FORWARD_RUMOR_KIND`), and
the child's signer is never asked for NIP-44. It would take a new message
of that kind carrying the guardian's whole list of approved hosts, a list
per guardian on the child's phone, a guardian's screen, and a second
message the other way so a guardian learns what is on offer.

**Tested** (fake node): `theMakerSharesAndAMemberWhoNeverPaired…`,
`anotherMembersOfferDoesNotDisplaceTheOneInUse`,
`aMarkedCopyNamesNobodyAndTwoUnmarkedPublishersNameNobody`,
`theHostCheckIsKithMootsRule`.
The rule itself is a pure function, `mayUseCallServer(CallServerChooser,
host)` in `Spry.kt`, tested case by case: `anAdultsPhoneFollowsKithMootsRule`,
`stopUsingOverridesAConsentAndTheNoQuestionCase`,
`aChildsPhoneUsesOnlyAGuardiansServer` (a guardian's yes; anyone else's no,
relay-only on or off, even if consented; a guardian's the child stopped
using, no; no guardian, none), `aPhoneNotKnownToBeAnAdultsIsAChilds`.

**Which phones count as an adult's.** A household file with its kind
missing reads as an adult's (`HouseholdJson.kt`, `kind == "child"`), which
would not fail safe. So a phone is an adult's only when the saved identity
and the household both say so; anything unknown or disputed is a child's
(`knownAdult` in `Spry.kt`, tested in `onlyAPhoneBothRecordsCallAnAdultsIsOne`).
The rule does not depend on the oversight tier.

**Not tested:** the lines in `AppGraph` that read the two records and the
person's choices and hand them to the rule; the screens; two phones for
real.

## 2. Withdrawing could report success when it had failed

**Was:** turning sharing off swallowed a failed removal and the screen still
promised access would end within five minutes. The phone then marked its
own grant as withdrawn, and since the node renews a room's grant in place,
could lose its own server in that room until restart. Unpairing deleted the
pairing's key even when the node had refused or not answered, and that key
is the only thing that can remove the pairing. "Forget this phone" never
told the node. Pairings left behind count against the node's limit of 16.

**Now:**

- `RoomSpry.stopSharing`, in KithMoot's order: sharing is off on the phone
  at once, then the node is asked. It returns false when the node did not
  confirm, and the screen (`ShareCallServer` in `ui/Chat.kt`) says the
  others may still be able to call through it until their access runs out.
- `RoomSpry.maintainLocked`: a grant that comes back with a token withdrawn
  earlier is this phone's own again, so it cannot lock itself out.
- `SpryClient.unpair` throws unless the node confirmed; a 403 counts as
  done. `AppGraph.unpairCallServer` keeps the key and stays paired on
  failure, and the settings screen says so. **There is no way to drop a
  pairing whose node is gone for good**, as in KithMoot; the first commit's
  "remove from this phone only" was taken out.
- `AppGraph.forget` tells the node before the key is gone. It does not wait
  for the answer (15 second limit), so a node that cannot be reached still
  keeps the pairing; that is logged, not shown.
- `RoomSpry.leave` returns whether the node confirmed. **Nothing uses the
  answer yet:** leaving a room still does not say when the grant was left
  behind. It expires on its own.

**Tested** (fake node): `turningSharingOffIsNotDoneUntilTheNodeConfirms`
(off at once, not confirmed, not locked out, then confirmed),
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
`CallTest.alwaysRelayCallsRefusesACallWithNothingToRelayThrough`: refused
with only an address-lookup server, the microphone never opened; started
with a relay typed in.
**Not tested:** `RoomCall.notice` (the direct-route warning) has no unit
test; none of the screens has been run. A problem that arises while a call is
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

**A run against the real node, on this machine.**
`RealSpryNodeTest` (in `android/net`) starts the real `spry-node` and its
relay `spry-turn`, built from forgesworn/spry-turn at `b026973`, on
loopback, and drives Kinclude's client at it through Kinclude's own
`SpryHttpClient`. It passed. It covers: a link claimed, and 401 for the
same link again; a room grant, both phones' keys registered and sealed, the
offer published, a login; a member who never paired refused until the phone
may use the maker's server, then given a login; a key nobody registered
refused; stop sharing with the node away (not confirmed) and then there
(confirmed), with the phone's own server working after both; unpair refused
while the node is away; the owner removing the pairing at the node, the
phone told it was dropped (403) and able to unpair; a second phone pairing
and unpairing itself, the node's count back to nought.

**What that run is not.** No TLS and no DNS: the node is told it is
`https://node.example.org` and each request is handed to its loopback port,
as a reverse proxy would. No phone. No call: logins were issued, and no
media was relayed through them. No screen. It is skipped unless
`KINCLUDE_SPRY_NODE` and `KINCLUDE_SPRY_RELAY` name the two programs, so it
does not run in CI as it stands.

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

## Against the shared-library plan

KithMoot's maintainer's plan (kithmoot-private, `docs/plans/2026-12-14-shared-call-server-libraries.md`,
`58c5bd1`) lists what should happen now, before any code moves.

| Stage 0 item | In this branch? |
|---|---|
| The four reported problems, behaving as KithMoot does | Yes; the table above says where it follows KithMoot and where it does not |
| One run against a real node | Yes for the protocol, on this machine; not on a phone, not over TLS, no media |
| From kinclude#2: join errors shown | Yes (`rememberCall`), written independently |
| From kinclude#2: relay-only failing with a message | Yes (`RoomCall.join`, `CallException`), tested |
| From kinclude#2: credentials kept out of logs | Nothing logs a credential on `main` or here; `IceServer` is still a data class that would print one. Not changed |
| From kinclude#3: the backup fix | Yes (`Backup.kt`, `AppGraph.restore`), written independently |
| kithmoot-android submodule brought up to date | **No.** A separate change: see below |

**The submodule.** Kinclude pins kithmoot-android at `bc1520cd`. Against the
copy of its `main` on this machine (`83733c1d`) that is 181 commits behind;
`protocol/` differs in 10 files (689 lines added, 7 removed), none of them
the Spry files, with small changes to `CallBell.kt`, `Room.kt` and
`Roster.kt` that Kinclude uses. It has not been tried. It belongs in its
own change, since it can break things this branch does not touch.

**The plan's "to verify" items about Kinclude,** read, and the second now
fixed:

- *Kinclude keeps `:443` in node addresses while offers drop it.* True:
  `spryHttpsEndpoint` keeps whatever port the address names, 443 included.
  **Not changed here.** A stored pairing's address is compared with a
  grant's, so normalising it is a change to what is stored; left for the
  library, which the plan says will normalise addresses.
- *A request timeout may surface as a cancellation instead of a failure.*
  True: `SpryHttpClient` wraps each request in `withTimeout`, whose timeout
  is a `CancellationException`, and `SpryClient.request` passed those on.
  **Fixed here**, since it is a silent failure: a timeout is now a
  `SpryException` (`aRequestThatTimesOutIsAFailureNotACancellation`).

**What the library will give Kinclude that this branch does not:**
public-only DNS (Kinclude checks the shape of a host name, never what it
resolves to); normalised node addresses; typed errors (`SpryException`
carries only a status and a sentence).

**One reason from the plan worth keeping with the child rule:** a guardian's
approval of a host travels privately "because a hostname shows which node a
family uses". Whether a child at *Nearly grown* decides like an adult is
listed there as still open.

## Questions for KithMoot's maintainer

Found while matching KithMoot. All read from the code, none run. KithMoot
paths are under `app/src/main/kotlin/dev/forgesworn/kithmoot/` at
kithmoot-android `main` `83733c1d`; the node is
`spry-turn/crates/spry-access/src/lib.rs`.

1. **A pairing whose node is gone for good.** KithMoot has no way to drop
   one (`ui/RoomViewModel.kt:2523-2540`: any failure keeps it). What should
   a phone do then?
2. **403 on unpair.** KithMoot treats it as a failure
   (`media/SpryClient.kt:325`, `revoke`, with the catch-all at
   `ui/RoomViewModel.kt:2539`). The node answers 403 when it no longer
   holds the pairing (`lib.rs:887-892`), so a phone whose pairing was
   removed at the node can never unpair. Kinclude treats 403 as done. Which
   should the shared code do?
3. **Losing its own server after an unconfirmed withdrawal.** KithMoot marks
   its token withdrawn even when the node kept the grant
   (`media/SpryRoomAccess.kt:457`, before the request at `:461`). The node
   renews a room's grant in place, and its token is derived from the
   pairing and scope (`lib.rs:525`, `grant_token`; `lib.rs:950-955`), so the
   next grant looks to be the same token, still marked withdrawn until the
   app restarts. That is the reviewer's fault 2 in KithMoot. Kinclude
   un-withdraws a token that comes back as its own.
4. **No question with relay-only off.** With "Hide my IP address" off,
   KithMoot uses any member's relay without asking
   (`media/SpryMemberRelay.kt:58`), so that member's node sees the phone's
   address on every login. That is the reviewer's claim 3 with relay-only
   off. Kinclude matches KithMoot on an adult's phone, as asked. Should
   either app always ask?
5. **The child rule.** With two guardians, is one approval enough? And does
   a child's phone report to its guardians each server offered to it? Both
   "a guardian approves that host first" and "guardians told" need that.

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

All on one machine, with JDK 21.

- `./gradlew :core:test :net:test :app:compileDebugKotlin` at `866768c`:
  85 tests, 5 skipped (they need a live relay or a KithMoot build). 84
  passed and one failed, in two full runs:
  `Nip46Test.anApprovalPageIsHandedOnAndTheRequestWaitsForTheRealAnswer`,
  the timing test that also failed once in CI on `main`. This branch does
  not touch it; it passed in every earlier full run here, and passed when
  run with `SpryTest` on their own straight after. The machine was under
  load (load average about 9). Read as the known flaky test, not proved.
- After that commit, only the affected suites were run, because memory on
  the machine was short: `SpryTest` (20) and `CallTest` (15), all passed;
  `RealSpryNodeTest` (1), passed against the real node. **The full suite
  has not been run at the head of the branch.**
- The app compiled at `866768c`; not compiled again since (the later
  changes are in `core` and in tests).
- A test build (package `app.kinclude.callfix`, version 0.2.5) was made at
  `24476f6` and not installed. It is stale and must be rebuilt before any
  phone test.

No phone was used and no screen was opened.
