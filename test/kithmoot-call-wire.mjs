// KithMoot's own call codecs, run against what Kinclude sends, and making
// what KithMoot sends for Kinclude to read. Used by the Android interop test
// (`KithMootCallWireTest`); needs a built KithMoot checkout.
//
//   node test/kithmoot-call-wire.mjs <kithmoot dir> <request.json>
//
// The request names a room (its stable id, and the epoch the roster and
// bells ride under), Kinclude's events, and keys for a KithMoot device. The
// answer, on stdout, says what KithMoot made of each Kinclude event and
// carries events KithMoot made.
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import { join } from 'node:path'

const [dir, requestPath] = process.argv.slice(2)
const km = await import(pathToFileURL(join(dir, 'dist/src/index.js')).href)
const { hexToBytes, bytesToHex } = await import(pathToFileURL(join(dir, 'node_modules/@noble/hashes/utils.js')).href)
const { getPublicKey } = await import(pathToFileURL(join(dir, 'node_modules/nostr-tools/lib/esm/pure.js')).href)

const r = JSON.parse(readFileSync(requestPath, 'utf8'))
const epoch = { id: r.epochId, key: hexToBytes(r.epochKey) }
const now = r.now

const out = {}

const roster = km.decodeRosterEvent(r.kinclude.roster, { roomId: r.roomId, roomKey: hexToBytes(r.roomKey), now, epoch })
out.roster = roster ? { participant: roster.participant, device: roster.device, name: roster.name ?? null, call: roster.call ?? null,
  spryKey: roster.spryKey ?? null, tracks: roster.tracks } : null

const bell = km.decodeCallBellEvent(r.kinclude.bell, { roomId: r.roomId, key: epoch.key, now })
out.bell = bell ? { state: bell.state, call: bell.call, device: bell.device, participant: bell.participant ?? null } : null

const kmDeviceSk = hexToBytes(r.kithmoot.deviceSk)
const signal = km.unwrapSignal(r.kinclude.signal, { recipientSk: kmDeviceSk, roomId: r.roomId, now })
out.signal = signal ? { from: signal.from, type: signal.body.type, sdp: signal.body.sdp ?? null } : null

const descriptor = r.kinclude.descriptor ? km.decodeDescriptorEvent(r.kinclude.descriptor, { roomId: r.roomId, roomKey: hexToBytes(r.roomKey), now, epoch }) : null
out.descriptor = descriptor ? { participant: descriptor.participant, spry: descriptor.spry ?? null } : null

// What a KithMoot device sends: its roster entry on a call, a start bell, an offer to Kinclude.
const participantSk = hexToBytes(r.kithmoot.participantSk)
const device = getPublicKey(kmDeviceSk)
const credential = await km.createDeviceCredential({ identity: km.localIdentity(participantSk), devicePubkey: device, roomId: r.roomId, expiresAt: now + 86400, now: () => now })
const call = { id: r.kithmoot.callId, since: now - 5 }
out.kithmoot = {
  device,
  participant: getPublicKey(participantSk),
  roster: km.encodeRosterEvent({ participant: getPublicKey(participantSk), device, credential, name: 'Gran on KithMoot', tracks: [{ trackId: 'mic-1', role: 'mic' }],
    claims: {}, updatedAt: now, call, spryKey: r.kithmoot.spryKey }, { roomId: r.roomId, roomKey: hexToBytes(r.roomKey), deviceSk: kmDeviceSk, epoch }),
  bell: km.encodeCallBellEvent({ roomId: r.roomId, key: epoch.key, deviceSk: kmDeviceSk, state: 'start', call, createdAt: now, credential }),
  signal: km.wrapSignal({ type: 'offer', roomId: r.roomId, sdp: 'v=0\r\no=- 42 2 IN IP4 127.0.0.1\r\n' }, { senderSk: kmDeviceSk, recipientPubkey: r.kinclude.device }),
}
process.stdout.write(JSON.stringify(out) + '\n')
void bytesToHex
