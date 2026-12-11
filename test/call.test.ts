import { describe, expect, it } from 'vitest'
import { liveCalls, RoomCall, type CallEnvironment, type CallOptions, type PeerConnectionLike, type StreamLike, type TrackLike, type TransceiverLike } from '../src/call.js'
import { CALL_BELL_KIND, decodeCallBell, decodeSignal, encodeCallBell, encodeSignal, ringFromBells, SIGNAL_WRAP_KIND } from '../src/call-wire.js'
import { decodeRosterEntry, encodeRosterEntry, ROSTER_KIND } from '../src/roster.js'
import { KINDS } from '@forgesworn/fold-kit'
import type { KincludeRoom } from '../src/room.js'
import { household, moveTier, now, quiet } from './rooms.js'
import type { MemoryRelay } from '../src/memory-relay.js'

/**
 * A stand-in for WebRTC: an offer names its connection, the answer links
 * the pair, and once linked each side gets the other's local stream as its
 * remote track. Enough to check who connects to whom, and when.
 */
class FakeStream implements StreamLike {
  constructor(readonly owner: string, readonly tracks: TrackLike[]) {}
  getTracks() { return this.tracks }
}

const registry = new Map<string, FakePC>()
let nextId = 0

class FakeTransceiver implements TransceiverLike {
  track: TrackLike | null = null
  constructor(readonly kind: string, public direction: string) {}
  readonly sender = { replaceTrack: async (t: TrackLike | null) => { this.track = t } }
  get receiver() { return { track: { kind: this.kind } } }
}

class FakePC implements PeerConnectionLike {
  readonly id = `pc${nextId++}`
  localDescription: { type: string; sdp: string } | null = null
  remoteDescription: { type: string; sdp?: string } | null = null
  signalingState = 'stable'
  connectionState = 'new'
  onicecandidate: PeerConnectionLike['onicecandidate'] = null
  ontrack: PeerConnectionLike['ontrack'] = null
  onconnectionstatechange: (() => void) | null = null
  transceivers: FakeTransceiver[] = []
  /** What this side's last offer or answer said it sends. */
  committed: StreamLike | undefined
  other: FakePC | undefined
  closed = false
  private made = 0
  private shown: StreamLike | undefined
  constructor() { registry.set(this.id, this) }
  addTransceiver(kind: 'audio' | 'video', init: { direction: string }) { const t = new FakeTransceiver(kind, init.direction); this.transceivers.push(t); return t }
  getTransceivers() { return this.transceivers }
  private sends(): StreamLike | undefined {
    const t = this.transceivers.filter((x) => x.track && x.direction === 'sendrecv')
    return t.length ? new FakeStream((t[0]!.track as TrackLike & { owner?: string }).owner ?? '?', t.map((x) => x.track!)) : undefined
  }
  async createOffer() { this.committed = this.sends(); return { type: 'offer', sdp: `offer:${this.id}:${this.made++}` } }
  async createAnswer() { this.committed = this.sends(); return { type: 'answer', sdp: `answer:${this.id}:${this.made++}` } }
  async setLocalDescription(d: { type: string; sdp?: string }) {
    if (d.type === 'rollback') { this.signalingState = 'stable'; this.localDescription = null; return }
    this.localDescription = { type: d.type, sdp: d.sdp! }
    this.signalingState = d.type === 'offer' ? 'have-local-offer' : 'stable'
    queueMicrotask(() => this.onicecandidate?.({ candidate: { toJSON: () => ({ candidate: `cand:${this.id}` }) } }))
  }
  async setRemoteDescription(d: { type: string; sdp?: string }) {
    if (d.type === 'offer' && this.signalingState !== 'stable') throw new Error('an offer while one of ours is out')
    if (d.type === 'answer' && this.signalingState !== 'have-local-offer') throw new Error('an answer with no offer out')
    this.remoteDescription = d
    const other = registry.get(d.sdp!.split(':')[1]!)
    if (!other) throw new Error('unknown sdp')
    this.other = other
    // An answerer takes the offerer's sections, as a real connection does.
    if (d.type === 'offer') for (const t of other.transceivers) if (!this.transceivers.some((x) => x.kind === t.kind)) this.transceivers.push(new FakeTransceiver(t.kind, 'recvonly'))
    this.signalingState = d.type === 'offer' ? 'have-remote-offer' : 'stable'
    if (d.type === 'answer') { this.link(); other.link() }
  }
  async addIceCandidate() {}
  /** Connected once an answer lands; media flows only while both ends' descriptions send it. */
  link() {
    const o = this.other!
    const media = this.committed && o.committed ? o.committed : undefined
    if (media !== this.shown) { this.shown = media; if (media) this.ontrack?.({ track: media.getTracks()[0]!, streams: [media] }) }
    if (this.connectionState !== 'connected') { this.connectionState = 'connected'; this.onconnectionstatechange?.() }
  }
  close() { this.closed = true; this.connectionState = 'closed' }
}

function env(owner: string): CallEnvironment & { asked: Array<{ audio: boolean; video: boolean }>; pcs: FakePC[] } {
  const asked: Array<{ audio: boolean; video: boolean }> = []
  const pcs: FakePC[] = []
  return {
    asked,
    pcs,
    createPeerConnection: () => { const pc = new FakePC(); pcs.push(pc); return pc },
    async getUserMedia(c) {
      asked.push(c)
      const tracks = [{ kind: 'audio', enabled: true, owner, stop() {} }] as Array<TrackLike & { owner: string }>
      if (c.video) tracks.push({ kind: 'video', enabled: true, owner, stop() {} })
      return new FakeStream(owner, tracks)
    },
  }
}

async function settle(relay: MemoryRelay, rooms: KincludeRoom[]) {
  await quiet(relay, rooms)
  for (let i = 0; i < 20; i++) await new Promise((r) => setTimeout(r, 2))
  await quiet(relay, rooms)
}

/** Quick to look and quick to offer, so the tests do not wait on real-world timings. */
function call(room: KincludeRoom, owner: string, opts: CallOptions = {}): RoomCall {
  return new RoomCall(room, env(owner), { lookMs: 200, politeOfferMs: 300, ...opts })
}

function bells(relay: MemoryRelay, room: KincludeRoom) {
  const ctx = room.callContext()
  return relay.log.filter((e) => e.kind === CALL_BELL_KIND)
    .map((e) => decodeCallBell(e, { roomId: ctx.roomId, key: ctx.epoch!.key, now: ctx.now() }))
    .filter((b) => b !== null)
}

/** Settle until both calls show each other, or give up: a first silent contact renegotiates once it carries a call. */
async function both(relay: MemoryRelay, rooms: KincludeRoom[], a: RoomCall, b: RoomCall) {
  for (let i = 0; i < 40 && !(remoteOwners(a).length === 1 && remoteOwners(b).length === 1); i++) await settle(relay, rooms)
}

function remoteOwners(call: RoomCall): string[] {
  return call.peers().filter((p) => p.connection === 'connected' && p.stream).map((p) => (p.stream as FakeStream).owner).sort()
}

describe('calls', () => {
  it('two people in a room call each other, and each join is recorded before anything else goes out', async () => {
    const h = await household(1)
    const samCall = call(h.samRoom, 'Sam')
    const dadCall = call(h.dadRoom, 'Dad')
    const before = h.relay.log.length
    await samCall.join({ video: true })
    await settle(h.relay, h.rooms)
    // The durable record goes out before anything that says Sam is on the
    // call: a roster entry with a call in it, a bell or a signal.
    const ctx = h.samRoom.callContext()
    const saysOn = (e: (typeof h.relay.log)[number]) => e.kind === SIGNAL_WRAP_KIND || e.kind === CALL_BELL_KIND ||
      (e.kind === ROSTER_KIND && !!decodeRosterEntry(e, { epoch: { id: ctx.epoch!.id, key: ctx.epoch!.key }, roomId: ctx.roomId, now: now() })?.call)
    const since = h.relay.log.slice(before)
    const record = since.findIndex((e) => e.kind === KINDS.CHAT)
    expect(record).toBeGreaterThanOrEqual(0)
    expect(since.findIndex(saysOn)).toBeGreaterThan(record)
    expect(bells(h.relay, h.dadRoom).map((b) => b.state)).toEqual(['start'])
    expect(h.dadRoom.view().call).toMatchObject({ on: [{ participant: h.sam.pk, video: true }] })
    expect(h.dadRoom.view().messages.map((m) => m.text)).toEqual([])
    expect(h.dadRoom.view().callLog.map((c) => c.state)).toEqual(['join'])

    dadCall.watch()
    await dadCall.join({ video: true })
    await both(h.relay, h.rooms, samCall, dadCall)
    expect(dadCall.id).toBe(samCall.id)
    expect(remoteOwners(samCall)).toEqual(['Dad'])
    expect(remoteOwners(dadCall)).toEqual(['Sam'])
    // Dad answered within two minutes: an answer bell, which stops his other phones ringing.
    expect(bells(h.relay, h.dadRoom).map((b) => b.state)).toEqual(['start', 'answer'])

    await dadCall.leave()
    await settle(h.relay, h.rooms)
    expect(h.samRoom.view().callLog.map((c) => c.state)).toEqual(['join', 'join', 'leave'])
    expect(bells(h.relay, h.dadRoom).map((b) => b.state)).toEqual(['start', 'answer'])
    await samCall.close()
    await settle(h.relay, h.rooms)
    // The last one out rings the end.
    expect(bells(h.relay, h.dadRoom).map((b) => b.state)).toEqual(['start', 'answer', 'end'])
  })

  it('a bell rings the others until somebody of theirs answers or the call ends', async () => {
    const h = await household(1)
    const samCall = call(h.samRoom, 'Sam')
    await samCall.join({ video: false })
    await settle(h.relay, h.rooms)
    expect(h.dadRoom.view().ringing).toMatchObject({ call: samCall.id, from: h.sam.pk })
    expect(h.samRoom.view().ringing).toBeUndefined()
    expect(h.dadRoom.view().belled).toEqual([samCall.id])
    const dadCall = call(h.dadRoom, 'Dad')
    await dadCall.join({ video: false })
    await settle(h.relay, h.rooms)
    expect(h.dadRoom.view().ringing).toBeUndefined()
    expect(h.mumRoom.view().ringing).toMatchObject({ call: samCall.id })
    await dadCall.close()
    await samCall.close()
    await settle(h.relay, h.rooms)
    expect(h.mumRoom.view().ringing).toBeUndefined()
  })

  it('an offer that beats its sender\'s roster entry waits for it', async () => {
    const h = await household(1)
    const samCall = call(h.samRoom, 'Sam')
    await samCall.join({ video: false })
    await settle(h.relay, h.rooms)
    // Dad's phone sends Sam an offer before Sam's phone has seen Dad in the roster.
    const dad = h.dadRoom.callContext()
    const pc = new FakePC()
    const mic = pc.addTransceiver('audio', { direction: 'sendrecv' })
    await mic.sender.replaceTrack({ kind: 'audio', enabled: true, owner: 'Dad', stop() {} } as TrackLike)
    await pc.createOffer()
    await dad.transport.publish(encodeSignal({ deviceSk: dad.deviceSk, recipient: h.samRoom.device, now: now(), body: { type: 'offer', roomId: dad.roomId, sdp: `offer:${pc.id}` } }))
    await settle(h.relay, h.rooms)
    expect(samCall.peers()).toEqual([])
    await dad.transport.publish(encodeRosterEntry({
      participant: h.dad.pk, device: dad.device, credential: dad.credential, tracks: [], claims: {}, updatedAt: now(),
      call: { id: samCall.id!, since: now() },
    }, { epoch: { id: dad.epoch!.id, key: dad.epoch!.key }, deviceSk: dad.deviceSk }))
    await settle(h.relay, h.rooms)
    expect(samCall.peers().map((p) => p.participant)).toEqual([h.dad.pk])
    expect(h.relay.log.some((e) => e.kind === SIGNAL_WRAP_KIND && decodeSignal(e, { deviceSk: dad.deviceSk, roomIds: [dad.roomId], now: now() })?.body.type === 'answer')).toBe(true)
    await samCall.close()
  })

  it('a guardian at Nearly grown cannot join, and no phone connects to them', async () => {
    const h = await household(3)
    const samCall = call(h.samRoom, 'Sam')
    const mumCall = call(h.mumRoom, 'Mum')
    await samCall.join({ video: false })
    await settle(h.relay, h.rooms)
    const mumEnv = (mumCall as unknown as { env: ReturnType<typeof env> }).env
    await expect(mumCall.join({ video: false })).rejects.toThrow('cannot read this room')
    // Refused before the camera or microphone was even asked for.
    expect(mumEnv.asked).toEqual([])
    expect(samCall.onCall()).toEqual([])
    await samCall.close()
  })

  it('a guardian at First messages joins in sight of everyone, and steps off when the child moves to Nearly grown', async () => {
    const h = await household(1)
    const samCall = call(h.samRoom, 'Sam')
    const mumCall = call(h.mumRoom, 'Mum')
    await samCall.join({ video: true })
    await settle(h.relay, h.rooms)
    await mumCall.join({ video: false })
    await both(h.relay, h.rooms, samCall, mumCall)
    expect(samCall.onCall().map((p) => p.participant)).toEqual([h.mum.pk])
    expect(remoteOwners(samCall)).toEqual(['Mum'])
    expect(h.samRoom.view().call?.on.map((o) => o.participant).sort()).toEqual([h.mum.pk, h.sam.pk].sort())

    await moveTier(h, 3, 1, h.fam.digest)
    await settle(h.relay, h.rooms)
    expect(h.mumRoom.view().reading).toBe(false)
    expect(mumCall.status).toBe('idle')
    expect(mumCall.ended).toContain('can no longer read this room')
    expect(samCall.peers()).toEqual([])
    await samCall.close()
  })

  it('an open room connects silently, as KithMoot does, and carries media only on the call', async () => {
    const h = await household(1)
    const samEnv = env('Sam'), dadEnv = env('Dad')
    const samCall = new RoomCall(h.samRoom, samEnv, { lookMs: 200, politeOfferMs: 300 })
    const dadCall = new RoomCall(h.dadRoom, dadEnv, { lookMs: 200, politeOfferMs: 300 })
    const closeSam = samCall.open()
    const closeDad = dadCall.open()
    const until = async (done: () => boolean) => { for (let i = 0; i < 40 && !done(); i++) await settle(h.relay, h.rooms) }
    await until(() => samEnv.pcs.some((p) => p.connectionState === 'connected'))
    expect(samEnv.pcs.filter((p) => p.connectionState === 'connected')).toHaveLength(1)
    expect([...samEnv.pcs, ...dadEnv.pcs].every((p) => !p.committed)).toBe(true)
    expect(samCall.peers()).toEqual([])

    await samCall.join({ video: false })
    await settle(h.relay, h.rooms)
    // Sam is on the call and Dad is not: nothing goes to Dad.
    expect(dadEnv.pcs.every((p) => !p.committed)).toBe(true)

    await dadCall.join({ video: false })
    await both(h.relay, h.rooms, samCall, dadCall)
    expect(remoteOwners(samCall)).toEqual(['Dad'])
    expect(remoteOwners(dadCall)).toEqual(['Sam'])

    await dadCall.leave()
    await until(() => remoteOwners(samCall).length === 0)
    expect(remoteOwners(samCall)).toEqual([])
    expect(dadEnv.pcs.filter((p) => !p.closed).every((p) => !p.committed)).toBe(true)
    expect(dadEnv.pcs.filter((p) => p.connectionState === 'connected')).toHaveLength(1)

    closeDad()
    expect(dadEnv.pcs.every((p) => p.closed)).toBe(true)
    closeSam()
    await samCall.close()
    await dadCall.close()
  })

  it('two people starting at once end up on one call', async () => {
    const h = await household(1)
    const samCall = call(h.samRoom, 'Sam')
    const dadCall = call(h.dadRoom, 'Dad')
    await Promise.all([samCall.join({ video: false }), dadCall.join({ video: false })])
    await both(h.relay, h.rooms, samCall, dadCall)
    expect(samCall.id).toBe(dadCall.id)
    expect(remoteOwners(samCall)).toEqual(['Dad'])
    expect(remoteOwners(dadCall)).toEqual(['Sam'])
    await samCall.close()
    await dadCall.close()
  })
})

describe('call wire', () => {
  it('the call KithMoot would pick: most on it, then the oldest, then the lowest id', () => {
    const a = 'aa'.repeat(16), b = 'bb'.repeat(16), c = 'cc'.repeat(16)
    expect(liveCalls([['d1', { id: b, since: 5 }], ['d2', { id: b, since: 9 }], ['d3', { id: a, since: 1 }]]).map((x) => x.id)).toEqual([b, a])
    expect(liveCalls([['d1', { id: c, since: 5 }], ['d2', { id: a, since: 9 }]])[0]!.id).toBe(c)
    expect(liveCalls([['d1', { id: c, since: 5 }], ['d2', { id: a, since: 5 }]])[0]!.id).toBe(a)
  })

  it('a bell opens in its room only, names its person, and stops ringing on an answer from them', async () => {
    const h = await household(1)
    const sam = h.samRoom.callContext()
    const call = { id: 'ab'.repeat(16), since: now() }
    const start = encodeCallBell({ roomId: sam.roomId, key: sam.epoch!.key, deviceSk: sam.deviceSk, state: 'start', call, createdAt: now(), credential: sam.credential })
    const opened = decodeCallBell(start, { roomId: sam.roomId, key: sam.epoch!.key, now: now() })
    expect(opened).toMatchObject({ state: 'start', call, device: sam.device, participant: h.sam.pk })
    expect(start.pubkey).not.toBe(sam.device)
    expect(decodeCallBell(start, { roomId: 'cd'.repeat(32), key: sam.epoch!.key, now: now() })).toBeNull()
    expect(decodeCallBell(start, { roomId: sam.roomId, key: sam.epoch!.key, now: now() + 121 })).toBeNull()
    const ring = ringFromBells([opened!], h.dad.pk, now(), () => undefined)
    expect(ring).toMatchObject({ call: call.id, from: h.sam.pk })
    const answer = { ...opened!, state: 'answer' as const, participant: h.dad.pk, device: 'ee'.repeat(32) }
    expect(ringFromBells([opened!, answer], h.dad.pk, now(), () => undefined)).toBeUndefined()
    expect(ringFromBells([opened!, answer], h.mum.pk, now(), () => undefined)).toBeDefined()
    expect(ringFromBells([opened!], h.dad.pk, now() + 61, () => undefined)).toBeUndefined()
  })

  it('a signal opens only for its recipient, in its room, while fresh', async () => {
    const h = await household(1)
    const sam = h.samRoom.callContext()
    const dad = h.dadRoom.callContext()
    const ids = [dad.roomId, dad.epoch!.id]
    const wrap = encodeSignal({ deviceSk: sam.deviceSk, recipient: dad.device, now: now(), body: { type: 'offer', roomId: sam.roomId, sdp: 'v=0' } })
    expect(wrap.kind).toBe(21059)
    expect(wrap.tags.map((t) => t[0])).toEqual(['p', 'expiration'])
    expect(decodeSignal(wrap, { deviceSk: dad.deviceSk, roomIds: ids, now: now() })).toMatchObject({ from: sam.device, body: { type: 'offer', sdp: 'v=0' } })
    expect(decodeSignal(wrap, { deviceSk: sam.deviceSk, roomIds: ids, now: now() })).toBeNull()
    expect(decodeSignal(wrap, { deviceSk: dad.deviceSk, roomIds: ['cd'.repeat(32)], now: now() })).toBeNull()
    expect(decodeSignal(wrap, { deviceSk: dad.deviceSk, roomIds: ids, now: now() + 21 })).toBeNull()
    // KithMoot's Android app names the epoch instead; that is accepted too.
    const byEpoch = encodeSignal({ deviceSk: sam.deviceSk, recipient: dad.device, now: now(), body: { type: 'answer', roomId: sam.epoch!.id, sdp: 'v=0' } })
    expect(decodeSignal(byEpoch, { deviceSk: dad.deviceSk, roomIds: ids, now: now() })?.body.roomId).toBe(dad.epoch!.id)
  })

  it('a roster entry from a device whose credential is for another participant is refused', async () => {
    const h = await household(1)
    const sam = h.samRoom.callContext()
    const epoch = { id: sam.epoch!.id, key: sam.epoch!.key }
    const entry = { participant: h.sam.pk, device: sam.device, credential: sam.credential, tracks: [], claims: {}, updatedAt: now(), call: { id: 'ab'.repeat(16), since: now() } }
    expect(decodeRosterEntry(encodeRosterEntry(entry, { epoch, deviceSk: sam.deviceSk }), { epoch, roomId: sam.roomId, now: now() })?.call).toEqual(entry.call)
    const forged = encodeRosterEntry({ ...entry, participant: h.dad.pk }, { epoch, deviceSk: sam.deviceSk })
    expect(decodeRosterEntry(forged, { epoch, roomId: sam.roomId, now: now() })).toBeNull()
  })
})
