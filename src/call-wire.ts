import { finalizeEvent, generateSecretKey, getPublicKey, verifyEvent, type Event } from 'nostr-tools/pure'
import { nip44 } from 'nostr-tools'
import { hkdf } from '@noble/hashes/hkdf'
import { hmac } from '@noble/hashes/hmac'
import { sha256 } from '@noble/hashes/sha2'
import { bytesToHex, hexToBytes } from '@noble/hashes/utils'
import { schnorr } from '@noble/curves/secp256k1.js'
import { verifyDeviceCredential, type DeviceCredential } from '@forgesworn/fold-kit'

/**
 * Call signalling: KithMoot's call signalling profile 1, unchanged.
 *
 * An offer, answer or ICE candidate is a kind 20462 event signed by the
 * room device key, tagged `p` = recipient device, `call-id` = room id,
 * `alt` and `kithmoot` = `1`, and NIP-44 encrypted, whole, from a key made
 * for that one wrap to the recipient device, inside a kind 21059 tagged
 * only `p` and a NIP-40 `expiration` 60 seconds on. A reader accepts it
 * within 20 seconds of its inner time.
 *
 * `roomId` is the room's stable id. KithMoot's Android app writes and reads
 * the current epoch id instead, so a reader accepts either, and a writer
 * names the epoch to a device whose roster says it speaks profile 2.
 */
export const SIGNAL_KIND = 20462
export const SIGNAL_WRAP_KIND = 21059
export const SIGNAL_EXPIRY_SECONDS = 60
export const SIGNAL_STALE_SECONDS = 20
export const MAX_SIGNAL_CONTENT = 131_072

export type SignalType = 'offer' | 'answer' | 'ice'

export interface SignalBody {
  type: SignalType
  roomId: string
  sdp?: string
  /** An RTCIceCandidateInit, as a JSON string. */
  candidate?: string
}

const CALL_ID = /^[0-9a-f]{32}$/

export function isCallId(v: unknown): v is string {
  return typeof v === 'string' && CALL_ID.test(v)
}

export function encodeSignal(opts: { deviceSk: Uint8Array; recipient: string; body: SignalBody; now: number }): Event {
  const inner = finalizeEvent({
    kind: SIGNAL_KIND,
    created_at: opts.now,
    tags: [['p', opts.recipient], ['call-id', opts.body.roomId], ['alt', 'KithMoot call signalling'], ['kithmoot', '1']],
    content: JSON.stringify(opts.body),
  }, opts.deviceSk)
  const throwaway = generateSecretKey()
  try {
    return finalizeEvent({
      kind: SIGNAL_WRAP_KIND,
      created_at: opts.now,
      tags: [['p', opts.recipient], ['expiration', String(opts.now + SIGNAL_EXPIRY_SECONDS)]],
      content: nip44.v2.encrypt(JSON.stringify(inner), nip44.v2.utils.getConversationKey(throwaway, opts.recipient)),
    }, throwaway)
  } finally {
    throwaway.fill(0)
  }
}

export interface ReceivedSignal {
  /** The device that signed it. */
  from: string
  /** The inner event's id, for deduplication across rewraps. */
  id: string
  body: SignalBody
}

export function decodeSignal(wrap: Event, opts: { deviceSk: Uint8Array; roomIds: string[]; now: number }): ReceivedSignal | null {
  try {
    if (wrap.kind !== SIGNAL_WRAP_KIND || wrap.content.length > MAX_SIGNAL_CONTENT || wrap.tags.length > 16) return null
    const me = getPublicKey(opts.deviceSk)
    if (wrap.tags.find((t) => t[0] === 'p')?.[1] !== me) return null
    if (!verifyEvent(wrap)) return null
    const inner = JSON.parse(nip44.v2.decrypt(wrap.content, nip44.v2.utils.getConversationKey(opts.deviceSk, wrap.pubkey))) as Event
    if (inner.kind !== SIGNAL_KIND || !verifyEvent(inner)) return null
    if (Math.abs(inner.created_at - opts.now) > SIGNAL_STALE_SECONDS) return null
    if (inner.tags.find((t) => t[0] === 'p')?.[1] !== me) return null
    const body = JSON.parse(inner.content) as Record<string, unknown>
    const roomId = typeof body.roomId === 'string' ? body.roomId.toLowerCase() : undefined
    if (!roomId || !opts.roomIds.includes(roomId)) return null
    const callIds = inner.tags.filter((t) => t[0] === 'call-id')
    if (callIds.length > 1 || (callIds.length === 1 && callIds[0]![1]?.toLowerCase() !== roomId)) return null
    if (body.type !== 'offer' && body.type !== 'answer' && body.type !== 'ice') return null
    if (body.sdp !== undefined && (typeof body.sdp !== 'string' || body.sdp.length > 65_536)) return null
    if (body.candidate !== undefined && (typeof body.candidate !== 'string' || body.candidate.length > 4_096)) return null
    if ((body.type === 'offer' || body.type === 'answer') && typeof body.sdp !== 'string') return null
    if (body.type === 'ice' && typeof body.candidate !== 'string') return null
    return {
      from: inner.pubkey,
      id: inner.id,
      body: {
        type: body.type, roomId,
        ...(typeof body.sdp === 'string' ? { sdp: body.sdp } : {}),
        ...(typeof body.candidate === 'string' ? { candidate: body.candidate } : {}),
      },
    }
  } catch {
    return null
  }
}

/** The `o=` session id of a description: a new one means the other phone started afresh. */
export function sdpSession(sdp: string | undefined): string | undefined {
  return sdp?.split(/\r?\n/).find((l) => l.startsWith('o='))?.split(' ')[1]
}

// ---------------------------------------------------------------- bells

/**
 * KithMoot's call bells (kind 1464): how a phone with a room closed learns a
 * call started, was answered or ended. Tagged by the day under a key from the
 * current epoch, sealed under another, signed by a throwaway key, with the
 * ringing device's own signature inside.
 */
export const CALL_BELL_KIND = 1464
export const CALL_BELL_TTL_SECONDS = 120
export const CALL_BELL_FUTURE_SKEW_SECONDS = 60
export const CALL_BELL_MAX_CALL_SECONDS = 30 * 86_400
export type CallBellState = 'start' | 'end' | 'answer' | 'decline'

export interface CallMembership { id: string; since: number }

export interface CallBell {
  state: CallBellState
  call: CallMembership
  device: string
  createdAt: number
  /** Whose device rang, when the bell carried that device's credential. */
  participant?: string
}

export function callBellDay(unixSeconds: number): string {
  return new Date(Math.floor(unixSeconds) * 1000).toISOString().slice(0, 10)
}

export function callBellTag(key: Uint8Array, unixSeconds: number): string {
  const tagKey = hkdf(sha256, key, undefined, 'kithmoot/v1/call-bell-tag', 32)
  return bytesToHex(hmac(sha256, tagKey, new TextEncoder().encode('kithmoot-call-bell-v1|' + callBellDay(unixSeconds)))).slice(0, 32)
}

export function callBellListenTags(key: Uint8Array, now: number): string[] {
  return [...new Set([now - CALL_BELL_TTL_SECONDS, now, now + CALL_BELL_FUTURE_SKEW_SECONDS].map((t) => callBellTag(key, t)))]
}

function callBellContentKey(key: Uint8Array): Uint8Array {
  return hkdf(sha256, key, undefined, 'kithmoot/v1/call-bell-key', 32)
}

function callBellMessage(roomId: string, state: CallBellState, call: CallMembership, createdAt: number): Uint8Array {
  return sha256(new TextEncoder().encode(`kithmoot/v1/call-bell:${roomId.toLowerCase()}:${state}:${call.id}:${call.since}:${createdAt}`))
}

export function encodeCallBell(opts: {
  roomId: string; key: Uint8Array; deviceSk: Uint8Array; state: CallBellState; call: CallMembership; createdAt: number; credential?: DeviceCredential
}): Event {
  const call = { id: opts.call.id.toLowerCase(), since: Math.floor(opts.call.since) }
  const createdAt = Math.floor(opts.createdAt)
  const sig = bytesToHex(schnorr.sign(callBellMessage(opts.roomId, opts.state, call, createdAt), opts.deviceSk))
  const plaintext = JSON.stringify({ v: 1, state: opts.state, call, device: getPublicKey(opts.deviceSk), sig, ...(opts.credential ? { credential: opts.credential } : {}) })
  const throwaway = generateSecretKey()
  try {
    return finalizeEvent({
      kind: CALL_BELL_KIND, created_at: createdAt,
      tags: [['d', callBellTag(opts.key, createdAt)], ['expiration', String(createdAt + CALL_BELL_TTL_SECONDS)]],
      content: nip44.v2.encrypt(plaintext, callBellContentKey(opts.key)),
    }, throwaway)
  } finally {
    throwaway.fill(0)
  }
}

export function decodeCallBell(event: Event, opts: { roomId: string; key: Uint8Array; now: number }): CallBell | null {
  try {
    if (event.kind !== CALL_BELL_KIND) return null
    const createdAt = event.created_at
    if (opts.now - createdAt > CALL_BELL_TTL_SECONDS || createdAt - opts.now > CALL_BELL_FUTURE_SKEW_SECONDS) return null
    const d = event.tags.find((t) => t[0] === 'd')?.[1]
    if (d === undefined || d.toLowerCase() !== callBellTag(opts.key, createdAt)) return null
    if (!verifyEvent(event)) return null
    const body = JSON.parse(nip44.v2.decrypt(event.content, callBellContentKey(opts.key))) as Record<string, unknown>
    if (body.v !== 1) return null
    const state = body.state
    if (state !== 'start' && state !== 'end' && state !== 'answer' && state !== 'decline') return null
    const raw = body.call as { id?: unknown; since?: unknown } | undefined
    if (!raw || typeof raw.id !== 'string' || !CALL_ID.test(raw.id)) return null
    if (typeof raw.since !== 'number' || !Number.isSafeInteger(raw.since) || raw.since < 0) return null
    const call = { id: raw.id, since: raw.since }
    if (call.since > createdAt + CALL_BELL_FUTURE_SKEW_SECONDS) return null
    if (call.since < createdAt - (state === 'end' ? CALL_BELL_MAX_CALL_SECONDS : CALL_BELL_TTL_SECONDS)) return null
    if (typeof body.device !== 'string' || !/^[0-9a-f]{64}$/.test(body.device.toLowerCase())) return null
    if (typeof body.sig !== 'string' || !/^[0-9a-f]{128}$/.test(body.sig.toLowerCase())) return null
    const device = body.device.toLowerCase()
    if (!schnorr.verify(hexToBytes(body.sig.toLowerCase()), callBellMessage(opts.roomId, state, call, createdAt), hexToBytes(device))) return null
    let participant: string | undefined
    if (body.credential && typeof body.credential === 'object') {
      try {
        const v = verifyDeviceCredential(body.credential as DeviceCredential, { roomId: opts.roomId, now: opts.now })
        if (v.ok && v.device.toLowerCase() === device) participant = v.participant.toLowerCase()
      } catch { /* a bell without a good credential is still a bell */ }
    }
    return participant ? { state, call, device, createdAt, participant } : { state, call, device, createdAt }
  } catch {
    return null
  }
}

/** A call somebody else rang for here, and still rings. */
export interface Ring { call: string; from: string; since: number }

/** How long after a call begins a phone still rings for it. */
export const RING_SECONDS = 60

/**
 * Whether a room's bells still ring: somebody else's `start` within the
 * last minute, with no `end`, and no `answer` from this person on any of
 * their devices, in either app.
 */
export function ringFromBells(bells: CallBell[], me: string, now: number, participantOf: (device: string) => string | undefined): Ring | undefined {
  const who = (b: CallBell) => b.participant ?? participantOf(b.device)
  const byCall = new Map<string, CallBell[]>()
  for (const b of bells) byCall.set(b.call.id, [...(byCall.get(b.call.id) ?? []), b])
  let best: Ring | undefined
  for (const [id, list] of byCall) {
    if (list.some((b) => b.state === 'end')) continue
    if (list.some((b) => b.state === 'answer' && who(b) === me)) continue
    const starts = list.filter((b) => b.state === 'start' && who(b) && who(b) !== me).sort((a, b) => a.call.since - b.call.since)
    const first = starts[0]
    if (!first || now - first.call.since > RING_SECONDS) continue
    if (!best || first.call.since > best.since) best = { call: id, from: who(first)!, since: first.call.since }
  }
  return best
}
