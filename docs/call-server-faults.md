# Call-server pairing review for Kinclude 0.2.6

[PR #4](https://github.com/forgesworn/kinclude/pull/4) merged on 15 December
2026 at `076320d`. This is the Android work for 0.2.6 (build 10). The web
app has no call-server client. The [releases page](https://github.com/forgesworn/kinclude/releases)
lists the signed builds.

In the review below, “this branch” refers to the changes in #4 and “main”
to the version reviewed at `07e889d` (0.2.5).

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
| Per-host check | `media/SpryRoomAccess.kt:193` `mayUse(host)`, rule `media/SpryMemberRelay.kt:58` `memberRelayAllowed` | Same place: `RoomSpry(mayUse = …)`, also given the server's address. **Different rule** since the owner's decisions of 15 December: `mayUseCallServer`; see below |
| Where a choice is kept | On the device, once per host member, for every room (`SpryConsentStore`) | Same, plus a choice per address for a server nobody can be named for: `spry.consent`, entries `<me>:<host>` or `<me>:@<address>` |
| Who "host" is | The one member whose devices publish the offer unmarked (`spryOfferHost`, `SpryMemberRelay.kt:34`), not necessarily whoever runs the server; a marked copy names nobody | `spryOfferHost` in `Spry.kt`, the same, with no tie-break for a guardian (decided 15 December 2026) |
| Which descriptors count | The newest from each device, a tie to the larger event id, at most 256 (`session/RoomSession.kt` `onSpryDescriptor`) | Same: `RoomSpry.onSharedOffer` (until `e680213` it kept one per member) |
| Stop sharing | Off on the phone first, then the node; `false` if not confirmed; 403 counts as removed (`SpryRoomAccess.kt:444-466`) | Same order and answers: `RoomSpry.stopSharing`. Differs after an unconfirmed removal: see below |
| Unpair, node unreachable | Pairing kept, "could not be unpaired" (`ui/RoomViewModel.kt:2523-2540`) | Same: `AppGraph.unpairCallServer` |
| Which shared offer is used | The newest descriptor (`RoomSession.onSpryDescriptor`, `spryOffer`) | The one in use while its logins work, else the newest the phone may use: `RoomSpry.shared` |
| Leaving a room | Not read | Asks the node to drop the room's grant; the removal is written down first and settled before any new grant in that room |

**Where this branch differs from KithMoot, on purpose:**

- **A 403 on unpair counts as unpaired.** The node answers 403 when it no
  longer holds the pairing. KithMoot treats that as a failure.
- **A removal the node did not confirm is kept and asked again** before any
  new grant in that room, through a restart, and its token stays withdrawn
  while it stands. KithMoot marks the token withdrawn and asks for nothing
  more; this is what the shared-library plan settled on for the library.
- **Stop sharing with no grant in memory asks the node for it first**, and
  removes that; KithMoot answers as if there were nothing to remove. Only
  when this phone was handed a grant in that room under the same pairing
  (`spry.held.<room>`): otherwise it asks nothing, so no grant is made only
  to be removed.
- **A shared server in use is kept while its logins work**, as before;
  when a login fails, the newest other one the phone may use is tried in
  the same call. Earlier failures expire at the next login attempt. KithMoot uses the newest descriptor.
- **"Stop using".** A person can say no to a host they were using, and take
  it back (`spry.declined`). KithMoot keeps consents and has no way to
  withdraw one.
- **An adult's phone always asks** before using another member's server,
  or one nobody can be named for; KithMoot does not ask when "Always relay
  calls" is off. Decided by the owner, 15 December 2026.
- **A child's phone** does not use KithMoot's rule at all; see below.

## 1. A shared call server was taken from anyone in the room

**Was:** any admitted member's descriptor was taken as the room's shared
server; the last offer replaced the one before; nobody was asked. Every
call then asked that member's node for a login, so its owner saw the
phone's internet address. A child's phone did the same.

**Decided by the owner, 15 December 2026** (Kinclude's rules are the
owner's). These replace KithMoot's rule on an adult's phone and the working
rule on a child's phone that stood here before:

1. **Who a child's guardians are:** whoever the signed family links say
   (`FamilyGraph.guardiansOf`: both links signed, an unlink ends them), the
   same source the rooms' own rules read. Not the pairing list.
2. **A child's phone reaches no server a guardian does not run.** It uses a
   server one of its own guardians shares, without asking, whatever "Always
   relay calls" says; nothing else, and none nobody can be named for. Of
   typed servers it keeps only `stun:` lines, and says which lines it
   refused and why. It cannot pair; a pairing made before this is kept only
   so it can be removed, never used for a call, never put first, never
   shared.
3. **An adult's phone asks first.** Another member's server, or one nobody
   in the room can be named for, is used only after a one-time choice
   naming that member or that address, whatever "Always relay calls" says,
   in family rooms and KithMoot rooms alike. KithMoot uses a member's
   server without asking when "Always relay calls" is off; Kinclude no
   longer does, so the reviewer's third claim is closed for that case too.
4. **The direct-route notice** is shown whenever "Always relay calls" is
   off, not only after a call server failed.
5. **No tie-break for a guardian**, as in KithMoot: when more than one
   person publishes an offer unmarked, nobody is named, so a child's phone
   does not use it; it uses only a server one of its guardians alone
   publishes unmarked. The reason: a guardian's own offer cannot be told
   from their client's unmarked copy of another member's, so naming the
   guardian could put a child on a server no guardian runs, with nobody
   asked. The known cost: a child's phone loses a guardian's server while
   an older client republishes it unmarked. An adult's phone, with nobody
   named, keys its choice by the address and is still asked first. (A
   tie-break naming the guardian was built at `8ca096d` and taken out after
   the second review.)
6. **A backup keeps** "Always relay calls" and the servers the person said
   to stop using.
7. **Leaving a room** asks the node to drop that room's grant, and an
   unconfirmed removal is kept after the room is gone (see section 2).

What the phone does now:

- An offer the phone may not use is never contacted. A second offer does
  not displace the one in use while its logins work; when one fails, the
  newest other one the phone may use is tried. A removed member's offer goes with them.
- The person can stop using any server, and take that back. A child can
  stop using a guardian's server, and take that back; a child cannot say
  yes to anything else.
- Choices are kept on the phone, once per member, or per address when
  nobody can be named (`callServerChoice`: the member, or `@` and the host
  name), for every room.

A known difference, left for later and not this branch's: Kinclude's
messaging still reads a child's guardians from the pairing list
(`data.guardians`): whose messages are trusted (`Household.trusted`),
forwarded messages accepted, the child's family messages sent, and two
display names. Only call-server decisions use the signed family links.

Not built: a guardian approving another host for a child, and anything
particular to *Nearly grown*. Under the decisions above a child's phone,
at any tier, uses only a guardian's server.

Code: `core/.../Spry.kt` (`mayUseCallServer`, `callServerChoice`,
`spryOfferHost`, `childTypedServers`, `RoomSpry` `ownForCalls`); `core/.../Call.kt` (the notice); `core/.../Backup.kt`;
`app/.../AppGraph.kt` (`myGuardians`, `mayUseCallServer`,
`setUseCallServer`, `saveIceServers`, `leaveRoom`);
`app/.../ui/Chat.kt` and `ui/KithMootChat.kt` (`SharedCallServers`);
`ui/Family.kt` (the typed servers).

**Tested** (fake node and pure functions):
`anAdultsPhoneAsksBeforeUsingAnyoneElsesServer`, `stopUsingOverridesAConsent`,
`aChildsPhoneUsesOnlyAGuardiansServer`, `aPhoneNotKnownToBeAnAdultsIsAChilds`,
`aGuardianAndAnotherMemberPublishingOneOfferUnmarkedNameNobody`,
`aChildsPhoneKeepsOnlyStunLinesTyped`,
`aPairingOnAChildsPhoneIsKeptOnlySoItCanBeRemoved`,
`theMakerSharesAndAMemberWhoNeverPaired…`,
`anotherMembersOfferDoesNotDisplaceTheOneInUse`,
`aSharedServerThatStopsWorkingGivesWayToAnother`,
`aMarkedCopyNamesNobodyAndTwoUnmarkedPublishersNameNobody`,
`offersAreKeptPerDeviceSoAPersonsTwoPhonesNeitherHideNorUnnameTheirServer`,
`BackupTest.alwaysRelayAndTheServersStoppedComeBack`.

**Which phones count as an adult's.** A household file with its kind
missing reads as an adult's (`HouseholdJson.kt`, `kind == "child"`), which
would not fail safe. So a phone is an adult's only when the saved identity
and the household both say so; anything unknown or disputed is a child's
(`knownAdult` in `Spry.kt`, tested in `onlyAPhoneBothRecordsCallAnAdultsIsOne`).
The rule does not depend on the oversight tier.

**Not tested:** the lines in `AppGraph` that read the two records, the
family links and the person's choices and hand them to the rule; the
screens; two phones for real.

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
  others may still be able to call through it until it does.
- **A removal owed** (after the review at `dc8779f`). The node renews a
  room's grant in place for 30 days with the others' keys still on it, so
  asking for a grant straight after an unconfirmed removal gave them
  another 30 days. Now the removal is kept per room in the phone's
  preferences (`SpryRemovalOwed`), so it outlives a restart, and is asked
  again before the phone asks that node for anything new in that room. The
  token is never taken back while it stands. When the phone could not even
  learn its grant's token, the removal is kept with the token unknown, and
  the grant is fetched and removed as soon as the node answers. The share
  switch says while one is owed.
- `stopSharing` with no grant in memory (after a restart, before the room's
  first maintain, or after a grant request failed) used to answer true
  without asking the node. It now asks for the room's grant (the node hands
  back the one it has) and removes it.
- `SpryClient.unpair` throws unless the node confirmed; a 403 counts as
  done. `AppGraph.unpairCallServer` keeps the key and stays paired on
  failure, and the settings screen says so. **There is no way to drop a
  pairing whose node is gone for good**, as in KithMoot; the first commit's
  "remove from this phone only" was taken out.
- Forgetting the phone tells the node first and waits for it (15 second
  limit). If it cannot be reached, the dialog says the server may still list
  this phone until it is removed there, and offers to forget anyway.
- **Leaving a room** (a family room or a KithMoot room) asks the node to
  drop the room's grant, asking for it first when none is in memory and
  this phone was handed one there. What is owed is written down
  (`spry.left.<room>`, the token empty when it is not known) before the
  node is asked, and the leave runs to the end even when the screen that
  asked closes. The room's call server stops for good: nothing more is
  asked of the node for that room in this run, by it or by a screen still
  open on the room. A removal owed is settled at every start and before
  any new grant, and while one is owed for a room no grant is asked for
  there (`SpryLeftRooms.clearFor`), so the node never renews the old grant
  in place and a later settlement never removes a grant the room is using
  (`AppGraph.leaveRoom`, `SpryLeftRooms`, `settleRoomRemoval`). Unpairing
  clears it, since the node drops every grant with the pairing. Added after
  the review at `4da30b5`; decided 15 December 2026; tightened after the
  second review at `6024ea7`.
- **Stopping sharing** writes the removal owed before the node is asked,
  and runs to the end even when the screen that asked closes, so a
  cancelled request leaves it owed, not forgotten.

Both Stop and Leave wait for a successful preference write before asking
the node. A failed write or clear holds back new grants until it succeeds.
`RoomCalls` closes the room locally in the same run, including when the
creator is offline and the chat still shows the old membership.

**Phone checks to repeat on this revision**

1. Take the creator offline. With another parent in a call, leave on the
   child's phone with chat open. Check that Join, voice and video stay
   unavailable after resuming the chat and returning from a permission prompt.
2. Stop sharing while offline and close the screen. Reopen the app, restore
   connectivity and check the old grant is removed before a new one appears.
3. With two permitted servers, fail the first login, then recover that server
   and fail the second. Check that the next renewal returns to the first.

**Tested** (fake node): `turningSharingOffIsNotDoneUntilTheNodeConfirms`
(off at once, not confirmed, the removal owed settled before the next
grant), `aRemovalOwedOutlivesARestart`,
`aStopCancelledMidRequestStillOwesTheRemoval`,
`leavingARoomRemovesItsGrantOrKeepsTheRemovalOwed`,
`aRoomLeftAsksTheNodeForNothingMore`,
`aRoomStillOwingARemovalGetsNoNewGrantUntilItIsSettled` (left with the
node away, back in the room: no grant while owed; then the old grant
removed, a new one made, and a later settlement leaves it alone),
`aPhoneThatNeverHeldAGrantHereAsksNothingWhenItStopsOrLeaves`,
`stoppingSharingWithNoGrantInHandStillRemovesTheOneTheNodeHolds`,
`aPairingTheNodeDroppedIsSaidAndUnpairingWaitsForTheNode`,
`theNodesSixteenPairingsAreItsLimit`, `theFakeRemovesAsTheRealNodeDoes`.
Against the real node: `RealSpryNodeTest` (a member refused once sharing
is off and confirmed; the removal owed settled when the node is back).
**Not tested:** the screens; `forget`; `AppGraph.leaveRoom` itself (its
records and the screen that stays open on a room left), which the phones
can show.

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
- **Test relay timing.** In `facf566` the in-memory relay starts listening
  when a subscription is made. Live events received during replay wait for
  the stored events and end-of-stored-events marker. The regression test
  in `78442b8` publishes an ephemeral event before replay starts.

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
   app restarts. That is the reviewer's fault 2 in KithMoot. Kinclude now
   keeps the removal owed and asks again before any new grant there.
4. **No question with relay-only off.** With "Hide my IP address" off,
   KithMoot uses any member's relay without asking
   (`media/SpryMemberRelay.kt:58`), so that member's node sees the phone's
   address on every login. That is the reviewer's claim 3 with relay-only
   off. **Answered for Kinclude:** the owner decided on 15 December 2026
   that Kinclude always asks. Whether KithMoot should is KithMoot's.
5. **The child rule.** **Answered for Kinclude** by the owner's decisions
   of 15 December 2026: a child's phone uses only a guardian's server, so
   there is no approval of another host to count, nor anything to report.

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

- **Final review.** At `a4ff601`, 105 local core and network tests passed
  with JDK 21. The public relay test was skipped. The app and its Android
  tests compiled. At `c46ef74` the release build produced an unsigned 0.2.6
  APK. One emulator run saw the sent message in the chat but “No messages
  yet” in the list. The parallel run and the rerun on the same commit
  passed. Check the chat list on a phone when testing the signed build.

- **At the commit that drops the guardian tie-break (after the second review), the full run:**
  `./gradlew --rerun-tasks :core:test :net:test :app:compileDebugKotlin
  :app:compileDebugAndroidTestKotlin`, with `KITHMOOT_DIR` (a KithMoot
  build at `b8cb4d95`), `KINCLUDE_SPRY_NODE` and `KINCLUDE_SPRY_RELAY` set
  (spry-turn at `b026973`, on this machine's loopback). 102 tests: 101
  passed, none failed, 1 skipped. `KithMootCallWireTest` (1),
  `KithMootInteropTest` (3) and `RealSpryNodeTest` (1) ran and passed. The
  one skipped is `PairingOverSocketsTest`, which needs a live relay named.
  The app and its device tests compiled.
- **Earlier, at `866768c`:** two full runs each had one failure,
  `Nip46Test.anApprovalPageIsHandedOnAndTheRequestWaitsForTheRealAnswer`
  ("Your signer did not answer"), the timing test that also failed once in
  CI on `main`. Before the relay fix, it passed in every other
  full run, including the one above; the machine's load average was about
  9 when it failed and about 3.5 when it passed. Read as flaky under load,
  not proved.
- A test build of `335d04a` (package `app.kinclude.callfix`, version 0.2.5)
  was tried on two phones without a call server: a child's phone refused a
  `turn:` server, the direct-route notice showed and a call connected, and
  a child left a room. Not shown there: asking first, the shared list,
  pairing, restoring. Builds since need trying again.
