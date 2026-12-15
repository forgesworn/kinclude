# Kinclude protocol

**Status:** v1, as implemented in `src/` (2026-11-05). Kind numbers Kinclude
adds are provisional. Wire examples are in `vectors/kinclude-vectors.json`,
checked by `vectors/vectors.test.ts`. The design and its reasons are in
[`design.md`](design.md); this note is what goes on the wire.

A Kinclude room is a KithMoot group: fold-kit 0.17.0's group invitation,
epochs and rekeys, and KithMoot's chat envelope. Nothing on a relay
distinguishes it from any other KithMoot room. Kinclude adds three things,
all inside room ciphertext or inside a seal:

1. **Statements** people sign with their identity (§2).
2. **Room state** the room's authority signs (§4).
3. **Rules** every device applies to both (§5).

## 1. Keys and kinds

| Key | Held by | Used for |
|---|---|---|
| Identity | My Signet (or the phone, for testing) | Statements; room credentials; the seal of an invitation |
| Phone secret | The phone | Derives the keys below; never leaves the phone |
| Room device key | The phone | `HKDF-SHA256(phoneSecret, salt ∅, "kinclude/v1/room-device:" + roomId)`; signs everything the phone writes in that room |
| Inbox key | The phone | `HKDF-SHA256(phoneSecret, salt ∅, "kinclude/v1/inbox")`; a child's phone receives forwarded invitations on it and seals family updates from it |
| Room authority | The room creator's phone | The root inviter of the room's group invitations; signs rekeys, epoch grants, retirements and room state |
| Epoch secrets | Every reader's phone | fold-kit epochs; epoch 0 is the room secret |

A room device key is per room, so relays cannot link one person's rooms by
signing key. Each device holds a **room-scoped** fold-kit device credential
(kind 20460, inside messages), signed by the identity, valid for a year:
fold-kit's epoch desk accepts only room-scoped credentials.

| Kind | Use | Published |
|---|---|---|
| 1460 | KithMoot chat, envelope 1: every Kinclude message | Regular |
| 1461 / 1462 / 1463 | fold-kit invitation retirement, rekey, group invitation | Regular |
| 20468 / 20469 | fold-kit epoch request / grant | Ephemeral |
| 30078 | Statements (§2) and room state (§4) | **Never bare**: inside 1460 ciphertext only |
| 1059 / 13 | NIP-59 gift wrap and seal, for invitations and family updates | 1059 regular |
| 1480 | Rumor: an invitation envelope (§6) | Never; inside a seal |
| 1481 | Rumor: a guardian forwarding a child's invitation (§6) | Never; inside a seal |
| 1482 | Rumor: a child's phone telling its guardians the family (§7) | Never; inside a seal |
| 20480 | Pairing exchange (§7) | Ephemeral |
| 20462 / 21059 | KithMoot call signal, and its wrap (§8) | 21059 ephemeral, NIP-40 expiry 60 s |
| 20461 | KithMoot roster: who is in a room, and on its call (§8) | Ephemeral |
| 1464 | KithMoot call bell (§8) | Regular, NIP-40 expiry 120 s |
| 20465 | KithMoot room descriptor: a shared call server (§8) | Ephemeral |

## 2. Statements

Kind 30078, signed by an identity. Data in tags; content is a sentence a
person reads in My Signet before signing. A reader checks the signature,
the kind, that the `d` tag matches the other tags, and that no tag it does
not know is present (approvals). The readers are in `src/statements.ts`.

**Guardian link** (Kindependence's format, unchanged):

| Statement | Signed by | Tags |
|---|---|---|
| guardian-of | guardian | `d` = `kindependence/dependant/<child>`, `p` = child |
| dependant-of | child | `d` = `kindependence/guardian/<guardian>`, `p` = guardian |
| unlink | either | `d` = `kindependence/unlink/<other>`, `p` = other |

A link holds when both halves exist and both are newer than every unlink
either side signed naming the other. A link to oneself is refused.

**Approval**: one person's yes to one newcomer joining one room, for one
child in it.

```
d        kinclude/approval/<room>/<invitee>/<child>
p        <invitee>
room     <room id>
child    <child>
role     adult | child
guardian <pk>        (one per guardian of a child invitee, sorted; none for an adult)
expires  <unix seconds>
```

A **pair** is the same approval (equal on room, invitee, child, role,
guardians and expires) signed by the child and by a guardian linked to the
child. It admits until `expires` (the app uses seven days).

**Tier statement**:

```
d     kinclude/tier/<child>
p     <child>
tier  1 | 2 | 3
seq   0, 1, 2, …
prev  genesis (seq 0) | digest of the statement it replaces
```

`digest = hex(SHA-256(UTF-8 "kinclude/v1/tier:<child>:<seq>:<tier>:<prev>"))`.
A statement counts once the child and a linked guardian have both signed it.
The chain starts at the complete `seq 0` and follows complete statements
whose `prev` is the one before; of two complete statements on one `prev`,
the lower digest wins. A child with no chain is read as tier 1.

**Emergency notice**, signed by a guardian:

```
d      kinclude/emergency/<room>/<child>/<epoch>
p      <child>
room   <room id>
epoch  <the epoch being opened, ≥ 1>
```

Content is what the guardian wants the child told (control and bidi
characters stripped, at most 280 characters).

## 3. Messages

Every message is a KithMoot envelope-1 chat event: kind 1460, one `d` tag
naming the stream, content NIP-44 v2 under the stream key, signed by the
device key, `created_at` equal to `sentAt`. The plaintext is KithMoot's
message JSON (`id`, `participant`, `device`, `credential`, `name`, `text`,
`sentAt`, `sentAtMs`, `retracts`) plus one optional field:

```
"kinclude": { "t": "<type>", … }
```

`text` is always present and reads sensibly alone. A reader verifies the
event, that `device` is its signer, and the credential for this room at
`sentAt`; a malformed `kinclude` field drops the message.

Two streams:

- **Lobby**: `deriveChannel(roomId, roomKey, "kinclude-lobby")` under
  epoch 0. Every device ever admitted can read it.
- **Main**: each epoch's `deriveEpoch` id and key. Only readers.

| `t` | Fields | Stream | From |
|---|---|---|---|
| `hello` | `events` (0–64 statements) | lobby | A newcomer's device, with its family statements and, for a child, its own approval pair |
| `statements` | `events` (1–64) | lobby; approvals in main | Anyone |
| `propose` | `invitee`, `role`, `guardians`, `name?`, `expires` | main | A member in their own right |
| `state` | `event` (§4) | lobby | The authority |
| `read` | `child`, `upTo` (message id), `at` | main | A guardian, before reading (§5.3) |
| `escrow` | `epoch`, `copies[] {guardian, ct}` | lobby | A tier-3 child's device (§5.4) |
| `emergency` | `event` (an emergency notice) | lobby | A guardian, before opening (§5.4) |
| `remove` | `target` | main | A member asking the authority |
| `call` | `call` (32 hex), `state` join\|leave, `video` | main | A device joining or leaving the room's call (§8) |

Links and tier statements ride in the lobby because a guardian who cannot
read (tier 3) still has to see the child's tier change.

## 4. Room state

Kind 30078 signed by the room authority, carried in a `state` message:

```
d    kinclude/state/<room>
seq  <n>
content: {
  "v": 1, "room", "seq", "prev": <id of the state it replaces | null>,
  "name", "epoch": <the epoch readers hold>,
  "members": [{ "pk", "role": adult|child|guardian, "name?", "by", "at",
                "approvals": [events], "links": [events] }],
  "readers": [pk],     // who the current epoch was sealed to, by participant
  "removed": [pk]      // dropped from the key set and not let back
}
```

A `guardian` member is in the room only because a child in it is theirs. A
member keeps the newest state whose `seq` and `prev` follow the one it
holds and which passes `checkTransition` (§5.1); a state that does not is
ignored and the room shows that it is in a state the phone could not check.

## 5. Rules

### 5.1 Admission

A newcomer (adult or child) needs a pair (§2) for every child already in
the room, and a child newcomer also needs its own pair (`child` =
`invitee`, signed by the newcomer and their guardian). A child newcomer's
approvals name exactly the guardians its links show, and those guardians
join as `guardian` members. Somebody with a guardian link joins only as a
child. The genesis state has the creator alone, as an adult. The creator
is never removed.

The authority does the following:

1. Holds a proposal until the pairs for the children already in the room
   are complete.
2. Mints a bearer for that invitee alone, publishes a fold-kit 1463, and
   delivers the invitation (§6).
3. Admits the invitee once their `hello` arrives with what is missing.
   An adult invitee whose app is KithMoot sends no `hello`. Its epoch
   request (20468) under the issued invitation stands in for one, and the
   same approvals decide. Once that adult is a reader, the authority
   answers the held request with the new epoch, if the request is under
   90 seconds old. The authority hands such an invitee the invitation as a
   KithMoot v3 link (`https://kithmoot.app/j/#…`).

Every member's device checks the same rule against each new state.

### 5.2 Who reads

`readers` = every adult and child member, plus every `guardian` member
with a child in the room at tier 1 or 2. Whenever `readers` or membership
changes, the authority rekeys (fold-kit 1462, `removed` = readers dropped,
`commit` set) and publishes the next state at the new epoch. A newcomer,
or a guardian let back in, therefore reads only from the epoch they were
admitted in.

The authority's desk answers an epoch request (20468) with the current
epoch only (no earlier epochs) to a participant in `readers`, refuses
`removed`, and stays silent to anybody else.

### 5.3 Receipts

A device whose person is a `guardian` member, for a child past tier 1,
shows no message until it has published a `read` naming the newest message
and the relay has acknowledged it. Messages arriving later stay hidden
until the next receipt. This holds at tier 3 too, for messages the
guardian's device still holds from tier 2.

### 5.4 Escrow and emergency opening

At tier 3, the child's device seals each epoch it holds to each `guardian`
member who is not a reader:

```
ct = NIP-44 v2 (conversation key of child's room device key and guardian's identity) of hex(epoch secret)
```

and posts it as `escrow` in the lobby. To open, the guardian's device:

1. Publishes an `emergency` message carrying the signed notice, and waits
   for the relay's acknowledgement.
2. Only then asks the identity (My Signet: `nip44_decrypt`, with a tap and
   an activity-log entry) to open its copy.

It reads that one epoch. On a notice for the current epoch the authority
rekeys, so the opening does not last.

### 5.5 Removal

The authority removes a member when the request comes from the member
themself, whoever proposed them, the creator, or any guardian of a child
in the room. A `guardian` member with no child left is removed with them.
Removal rekeys, retires the member's bearer (1461), and a later return
needs a proposal made after the removal.

## 6. Invitations

An **envelope** (rumor 1480):

```
{ "v": 1, "room": <room id>, "name", "bearer": <32-byte hex>, "authority",
  "invitee", "role", "guardians": [pk], "fromName?", "relays?" }
```

It is gift-wrapped (NIP-59) from the authority's person to the invitee
(an adult) or to each guardian named (a child). The joiner opens the
fold-kit group invitation from `bearer` and `authority`, and refuses it
unless the room secret derives `room`.

An adult's phone keeps an invitation only from its kin and kith, its own
guardians or children, or itself; anything else is dropped unread.

A guardian who accepts a child's invitation:

1. Signs their half of the child's own pair.
2. Forwards both the envelope and that half (rumor 1481, `{ envelope,
   approvals }`) to the child's inbox key.
3. Joins as a guardian member.

The child's phone takes forwards only from its guardians, signs its own
half, and joins.

## 7. Pairing

The guardian's phone shows `kinclude-pair:` followed by base64url JSON
`{ g: guardian, s: 16-byte hex secret, t: tier, n?: child name, m?: guardian name }`.

Messages are kind 20480:

- tag `d` = `HKDF(secret, ∅, "kinclude/v1/pairing-tag")`;
- content NIP-44 v2 under `HKDF(secret, ∅, "kinclude/v1/pairing-key")` of
  `{ from: child|guardian, pk, name?, inbox?, events }`.

The exchange runs like this:

1. The child's phone sends its dependant-of half and either a new genesis
   half at the offered tier, or the chain it already has.
2. The guardian's phone checks those, then answers with guardian-of and,
   for a new child, its genesis half.
3. The child's phone then gift-wraps its full family statements (rumor
   1482) from its inbox key to each guardian, so every guardian knows every
   other one before proposing the child anywhere.

## 8. Calls

A call is a mesh: one WebRTC peer connection per pair of devices on it. It
is KithMoot's call model, so a Kinclude phone and a KithMoot app in the same
room are on the same call. The code is `src/call-wire.ts`, `src/roster.ts`
and `src/call.ts`; on Android, `Call.kt`, `Roster.kt` and `Spry.kt`.

**The roster** says who is here, and who is on a call. It is KithMoot's
kind 20461, signed by the room device key, tagged `d` = the current epoch
id, its content NIP-44 under the epoch key as the conversation key:
`{ participant, device, credential, name?, tracks, claims, updatedAt,
reply?, left?, spryKey, call? }`.

- `call` is `{ id, since }`: the call this device is on (32 hex) and when
  it joined. Leaving the call is a new entry without `call`; `left` means
  leaving the room.
- `tracks` names the device's media as `{ trackId, role: mic|camera }`.
- A device publishes every 20 seconds while the room is open (its screen
  showing, with Kinclude in front) or it is on a call, and answers a
  newcomer at once with `reply`. Each entry is stamped at least a second
  after the device's last, so two in one second cannot arrive the wrong
  way round. A reader drops an entry after 100 seconds, and one whose
  credential is not this device's for this room and participant.

**Signalling** is KithMoot's call signalling profile 1:

1. An `offer`, `answer` or `ice` body `{ type, roomId, sdp?, candidate? }`
   is the content of a kind 20462 event signed by the room device key. Its
   tags are `p` (recipient device), `call-id` (= `roomId`), `alt` and
   `kithmoot` = `1`.
2. The signed event is NIP-44 encrypted, whole, from a throwaway key to the
   recipient device.
3. The result goes inside a kind 21059 tagged only `p` and
   `expiration` = inner time + 60.

`roomId` is the stable room id. KithMoot's Android app writes and reads the
current epoch id instead, so a reader accepts either, and a writer uses the
epoch id for a device whose roster entry has `callProfile` 2. A reader
drops anything more than 20 seconds from its inner time, or addressed
elsewhere.

Negotiation is KithMoot's: the device with the lower key is polite. The
other offers at once; the polite one offers too if nothing has come in
three seconds. An unanswered offer is sent again at 1, 2, 4 and 8 seconds,
then every 8. Crossed offers: the polite side gives way. An offer with a
new SDP `o=` session means the other phone started afresh, and so does
this one.

**Bells** ring the room's other phones, closed apps included. A bell is
KithMoot's kind 1464, signed by a throwaway key, tagged `d` = the first
32 hex of `HMAC-SHA256(HKDF(epochKey, ∅, "kithmoot/v1/call-bell-tag"),
"kithmoot-call-bell-v1|" + UTC day)` and `expiration` = +120 s. Its content,
NIP-44 under `HKDF(epochKey, ∅, "kithmoot/v1/call-bell-key")`, is
`{ v: 1, state, call, device, sig, credential }`, where `sig` is the device
key's Schnorr signature over the SHA-256 of
`kithmoot/v1/call-bell:<roomId>:<state>:<call id>:<since>:<created_at>`.

- `start`: joining a call nobody else here is on.
- `answer`: joining a call that began in the last two minutes.
- `end`: the last one out.

A phone rings for somebody else's `start` for up to 60 seconds. It stops
on that call's `end`, or on an `answer` from any device of the same person.

**A call server** (TURN) is never a default. A person may type one in, or
pair a phone with a Spry call server the KithMoot way, by a pairing link
its owner gives them. A paired phone that made a room may share its server
with that room: it publishes the server's address in a kind 20465
descriptor (`d` = epoch id, NIP-44 under the epoch key), takes a grant for
the room (scope `HMAC-SHA256(pairingKey, "spry-scope-v1:" + roomId)`), and
registers the others' `spryKey`s, at most two per person, sealing the grant
once everyone present has one. Every request is NIP-98 (kind 27235).
Credentials are fetched only for a call, renewed when 90 seconds remain,
and only from the host that granted them; the address must be public HTTPS.
Unpairing asks the node to drop the pairing, which drops every grant made
with it; the phone keeps the pairing, and its key, until the node confirms.
Leaving a room asks the node to drop that room's grant. The removal is
written down on the phone before the node is asked, so a leave cancelled
or cut short still owes it, and the phone asks for no grant in that room
again until it is settled; it is asked again at every start and before any
new grant. A phone that was never handed a grant in a room asks the node
nothing when it leaves it or stops sharing there.

Whoever runs a call server sees the internet address of every phone that
uses it: on each login, and as the relay. The member a shared server is
named for is the one person whose devices publish the offer unmarked (a
copy marked `relayed` names nobody; the newest descriptor from each device
counts); when more than one person publishes it unmarked, nobody is
named, as in KithMoot. That is not necessarily whoever runs it, who may be
outside the call and the room, and sees the phone's address all the same.
An adult's phone uses another member's server, or one nobody can be named
for, only after a one-time choice naming that member or that address, kept
on the phone, whatever "Always relay calls" says, in family rooms and
KithMoot rooms alike. A child's phone uses only a server one of its own
guardians alone publishes unmarked, by the signed family links, without
asking; nothing else, and none nobody can be named for. There is no
tie-break for a guardian: a guardian's own offer cannot be told from
their client's unmarked copy of another member's, so naming the guardian
could put a child on a server no guardian runs, with nobody asked. The
cost is that a child's phone loses a guardian's server while an older
client republishes it unmarked. It never pairs with a server of
its own (one paired before is kept only to be removed), and of typed
servers it keeps only `stun:` lines. An offer the phone may not use is
never contacted, and a later offer does not displace the one in use while
its logins work; when one fails, the newest other offer the phone may use
is tried within the same call. Each renewal can try a recovered server again.
When
"Always relay calls" is off, the call screen says the call can go directly
between the phones. A backup keeps "Always relay calls" and the servers the
person stopped using.

Leaving closes calls for that room on this phone for the rest of the run.
Even when the room creator is offline and the chat is still readable,
a screen left open cannot start or join a call or renew a login.

Stopping sharing takes effect on the phone at once. Both Stop and Leave
save the outstanding removal to disk before contacting the node. If the
write fails, the phone holds the request back and shows a warning. If the
node does not confirm, others may keep access until the grant runs out.
The phone retries the removal before asking for another grant in that room.
This matters because the node renews a room's grant in place, with the others'
keys still on it, so asking for a fresh one first would give their access
another 30 days. A phone stays paired, key kept, when the
node did not confirm its removal. A node that answers a grant request with
403 no longer holds the pairing, and the phone says so.

**Rules**, each a test in `test/call.test.ts` and `CallTest.kt`:

1. **Joining is said first.** A device publishes a `call` join message in
   the main stream, and waits for the relay to acknowledge it, before its
   roster says it is on the call, before a bell, a signal or media. It
   records a `leave` when it leaves. The room's history therefore shows who
   was on every call.
2. **Media goes only to people on the call.** KithMoot's clients keep a
   connection to every device present in a room, on a call or not, and
   keep retrying one that stops answering. So while a room is open a
   Kinclude device does the same, but only with devices the roster shows
   whose person is in the room state's `readers`, and with every media
   section `inactive`: nothing is sent or received. A connection carries
   media only while both devices are on the same call; joining or leaving
   renegotiates it. An offer that arrives before its sender's roster entry
   waits for it; it is never answered blind. (Until December 2026 a device
   connected only to devices on its call; the KithMoot apps could not live
   with that.)
3. **The call follows the key set.** When the state stops listing
   somebody as a reader, every phone closes its connection to them. A phone
   that can no longer read the room leaves the call.
4. **One call per room.** A device joins the call KithMoot would pick: the
   one with most devices on it, then the oldest, then the lowest id; else
   the newest in the room's history; else a new random id. Two calls
   started at once become that one.

So a guardian at tier 3 cannot be on the call: they hold no key. A guardian
at tiers 1 and 2 can, and shows on it like anybody else. There is no
listening in.

## 9. What this protects, and what it does not

- **A stranger cannot get in.**
  - There is no discovery. An invitation needs a bearer minted for one
    person, after the dual approvals.
  - A leaked bearer opens only epoch 0. The desk never hands the current
    epoch to somebody the state does not list (`test/scenario.test.ts`, "a
    stranger…").
- **Relays see** what they see for any KithMoot room: opaque ids, device
  pubkeys, timing and volume. They never see names, membership, tiers or
  family links.
- **The lobby is readable by everyone ever admitted**, including people
  since removed, for as long as they keep the room secret. Through it they
  see:
  - later room states: membership, approvals and links;
  - tier changes;
  - that escrows exist;
  - emergency notices.

  They see no messages.
- **Banners trust the authority.** `readers` is the authority's word. A
  creator's phone could seal keys to someone and not list them; the room's
  creator is trusted with its key set, as in KithMoot.
- **Receipts and emergency notices are enforced by the guardian's client**
  (design §7.2–7.3). The emergency opening is also recorded independently
  in My Signet's activity log. A modified client could read without a
  receipt at tier 2. At tier 3 it could not read without the escrow, and it
  could not get the escrow without its identity decrypting it.
- **Calls are peer to peer.** Media goes straight between phones,
  encrypted by WebRTC (DTLS-SRTP), unless a TURN server relays it; a TURN
  server carries ciphertext but sees both ends' addresses. The STUN server
  (the app defaults to Cloudflare's) sees each phone's address when a call
  starts.
- **Room members can copy what they read.** Kinclude decides who is in the
  room, not what they do with it.
