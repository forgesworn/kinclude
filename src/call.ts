import type { Event } from 'nostr-tools/pure'
import { bytesToHex, randomBytes } from '@noble/hashes/utils'
import { decodeSignal, encodeSignal, sdpSession, SIGNAL_STALE_SECONDS, SIGNAL_WRAP_KIND, type CallMembership, type SignalBody } from './call-wire.js'
import type { Present, TrackAdvert } from './roster.js'
import type { CallContext, KincludeRoom } from './room.js'

/**
 * Voice and video calls in a room on KithMoot's call model, so a call
 * crosses between Kinclude and KithMoot (protocol §8). The Kotlin twin is
 * `RoomCall` in `android/core/.../Call.kt`.
 *
 * - **Who is on a call** is the roster's `call` field (`roster.ts`).
 * - **Ringing** is KithMoot's call bells: `start`, `answer`, `end`.
 * - **Signals** are KithMoot's call signalling profile 1.
 * - **Negotiation** is "perfect negotiation": the lower device key is polite.
 *
 * Kinclude's rules stay on top:
 *
 * 1. **Joining is said first.** A device publishes a durable "joined the
 *    call" message into the room, and waits for the relay to acknowledge
 *    it, before its roster says it is on the call, before bells, signals or
 *    media. The room's history says who was on every call.
 * 2. **Your phone only connects to people it shows.** A device negotiates
 *    only with devices the roster shows on this call whose person the room's
 *    state lists as a reader. Media goes to nobody else (design §7.2).
 * 3. **The room's key set is the call's.** When somebody stops being a
 *    reader every phone drops its connection to them; a phone that can no
 *    longer read leaves the call.
 * 4. **One call per room.** Two calls started at once become the one
 *    KithMoot would pick: most on it, then the oldest, then the lowest id.
 */

/** A bell answers a call that began no longer ago than this. */
export const ANSWER_WINDOW_SECONDS = 120

export interface TrackLike {
  kind: string
  enabled: boolean
  stop(): void
}

export interface StreamLike {
  getTracks(): TrackLike[]
}

export interface PeerConnectionLike {
  addTrack(track: TrackLike, stream: StreamLike): unknown
  createOffer(): Promise<{ type: string; sdp?: string }>
  createAnswer(): Promise<{ type: string; sdp?: string }>
  setLocalDescription(d: { type: string; sdp?: string }): Promise<void>
  setRemoteDescription(d: { type: string; sdp?: string }): Promise<void>
  addIceCandidate(c: unknown): Promise<void>
  close(): void
  readonly localDescription: { type: string; sdp: string } | null
  readonly remoteDescription: unknown
  readonly connectionState: string
  onicecandidate: ((e: { candidate: { toJSON(): unknown } | null }) => void) | null
  ontrack: ((e: { track: TrackLike; streams: readonly StreamLike[] }) => void) | null
  onconnectionstatechange: (() => void) | null
}

export interface CallEnvironment {
  createPeerConnection(config: { iceServers: Array<{ urls: string | string[]; username?: string; credential?: string }> }): PeerConnectionLike
  getUserMedia(constraints: { audio: boolean; video: boolean }): Promise<StreamLike>
}

export interface CallPeer {
  device: string
  participant: string
  video: boolean
  connection: string
  stream: StreamLike | undefined
}

export interface CallOptions {
  iceServers?: Array<{ urls: string | string[]; username?: string; credential?: string }>
  /** How often a live call looks again. */
  heartbeatMs?: number
  /** How long a roster only just held is given to hear who is on a call. */
  lookMs?: number
  /** The polite side offers too, if nothing came from the other in this time. */
  politeOfferMs?: number
  onChange?: () => void
}

export interface LiveCall { id: string; devices: number; since: number }

/** The room's calls in KithMoot's order: most on it, then oldest, then lowest id. */
export function liveCalls(entries: Array<[string, CallMembership]>): LiveCall[] {
  const by = new Map<string, Array<[string, CallMembership]>>()
  for (const e of entries) by.set(e[1].id, [...(by.get(e[1].id) ?? []), e])
  return [...by].map(([id, l]) => ({ id, devices: new Set(l.map((x) => x[0])).size, since: Math.min(...l.map((x) => x[1].since)) }))
    .sort((a, b) => b.devices - a.devices || a.since - b.since || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0))
}

interface Peer {
  device: string
  participant: string
  pc: PeerConnectionLike
  stream: StreamLike | undefined
  pendingIce: unknown[]
  offered: boolean
  offerIn?: string
  answerOut?: string
  offerOut?: string
  resend?: ReturnType<typeof setTimeout>
  politeWait?: ReturnType<typeof setTimeout>
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms))

export class RoomCall {
  status: 'idle' | 'joining' | 'on' = 'idle'
  id: string | undefined
  video = false
  muted = false
  cameraOff = false
  local: StreamLike | undefined
  /** Why the call ended without being asked to, if it did. */
  ended: string | undefined

  private readonly room: KincludeRoom
  private readonly env: CallEnvironment
  private readonly opts: CallOptions
  private readonly peerMap = new Map<string, Peer>()
  private readonly pendingOffers = new Map<string, { body: SignalBody; at: number }>()
  private readonly seenSignals = new Set<string>()
  private since = 0
  private unwatchSignals: (() => void) | undefined
  private unwatchRoom: (() => void) | undefined
  private releaseRoster: (() => void) | undefined
  private timer: ReturnType<typeof setInterval> | undefined

  constructor(room: KincludeRoom, env: CallEnvironment, opts: CallOptions = {}) {
    this.room = room
    this.env = env
    this.opts = opts
  }

  private ctx(): CallContext {
    return this.room.callContext()
  }

  private changed(): void {
    this.opts.onChange?.()
  }

  /** Start following the room, without joining. */
  watch(): void {
    if (!this.unwatchRoom) this.unwatchRoom = this.room.subscribe(() => this.onRoomChange())
  }

  /** Devices on calls here now, as the roster shows them, readers only. */
  private onCalls(): Present[] {
    const readers = this.ctx().readers
    return this.room.roster.present().filter((p) => p.entry.call && readers.includes(p.entry.participant))
  }

  /** Everyone the room's call shows, except this device. */
  onCall(): Array<{ participant: string; device: string; video: boolean; call: string }> {
    const live = this.onCalls()
    const which = this.id ?? liveCalls(live.map((p) => [p.entry.device, p.entry.call!]))[0]?.id
    return live.filter((p) => p.entry.call!.id === which).map((p) => ({
      participant: p.entry.participant, device: p.entry.device, call: p.entry.call!.id, video: p.entry.tracks.some((t) => t.role === 'camera'),
    }))
  }

  peers(): CallPeer[] {
    const present = new Map(this.room.roster.present().map((p) => [p.entry.device, p]))
    return [...this.peerMap.values()].map((p) => ({
      device: p.device, participant: p.participant, connection: p.pc.connectionState, stream: p.stream,
      video: present.get(p.device)?.entry.tracks.some((t) => t.role === 'camera') ?? false,
    }))
  }

  private tracks(): TrackAdvert[] {
    const out: TrackAdvert[] = []
    for (const t of this.local?.getTracks() ?? []) {
      const id = (t as TrackLike & { id?: string }).id ?? (t.kind === 'audio' ? 'kinclude-mic' : 'kinclude-camera')
      if (t.kind === 'audio') out.push({ trackId: id, role: 'mic', ...(this.muted ? { muted: true as const } : {}) })
      else if (t.kind === 'video') out.push({ trackId: id, role: 'camera' })
    }
    return out
  }

  /**
   * Join the room's call, or start one.
   *
   * Refused when this device cannot read the room. The join is recorded in
   * the room, and acknowledged, before anything says this device is on it.
   */
  async join(opts: { video: boolean }): Promise<void> {
    if (this.status !== 'idle') return
    if (!this.ctx().epoch) throw new Error('You cannot join this call: you cannot read this room at the moment.')
    this.watch()
    this.status = 'joining'
    this.ended = undefined
    this.changed()
    const fresh = !this.room.roster.held()
    this.releaseRoster = this.room.roster.hold()
    try {
      this.local = await this.env.getUserMedia({ audio: true, video: opts.video })
      this.video = opts.video
      if (fresh) {
        const until = Date.now() + (this.opts.lookMs ?? 2_500)
        while (this.onCalls().length === 0 && Date.now() < until) await sleep(50)
      }
      const live = liveCalls(this.onCalls().map((p) => [p.entry.device, p.entry.call!]))[0]?.id
      this.id = live ?? this.room.view().call?.id ?? bytesToHex(randomBytes(16))
      this.since = this.ctx().now()
      await this.room.postCall(this.id, 'join', opts.video)
    } catch (err) {
      this.stopLocal()
      this.status = 'idle'
      this.id = undefined
      this.releaseRoster?.(); this.releaseRoster = undefined
      this.changed()
      throw err
    }
    this.status = 'on'
    const ctx = this.ctx()
    this.unwatchSignals = ctx.transport.subscribe([{ kinds: [SIGNAL_WRAP_KIND], '#p': [ctx.device] }], (e) => void this.onSignal(e))
    await this.room.roster.set({ id: this.id, since: this.since }, this.tracks())
    await this.bell(true)
    this.timer = setInterval(() => { void this.reconcile(); this.changed() }, this.opts.heartbeatMs ?? 30_000)
    await this.reconcile()
    this.changed()
  }

  /** `start` for a call nobody else here carries, `answer` for one that began in the last two minutes, `end` for the last one out. */
  private async bell(joining: boolean): Promise<void> {
    const call = this.id
    if (!call) return
    const others = this.onCalls().filter((p) => p.entry.call!.id === call)
    let state: 'start' | 'answer' | 'end' | undefined
    if (joining && others.length === 0) state = 'start'
    else if (joining && this.ctx().now() - Math.min(...others.map((p) => p.entry.call!.since)) <= ANSWER_WINDOW_SECONDS) state = 'answer'
    else if (!joining && others.length === 0) state = 'end'
    if (state) await this.room.ringBell(state, { id: call, since: this.since }).catch(() => {})
  }

  private async switchTo(call: string): Promise<void> {
    if (this.status !== 'on' || call === this.id) return
    for (const p of this.peerMap.values()) this.closePeer(p)
    this.peerMap.clear()
    this.id = call
    await this.room.postCall(call, 'join', this.video)
    await this.room.roster.set({ id: call, since: this.since }, this.tracks())
    await this.reconcile()
    this.changed()
  }

  /** Who this device may be connected to now. */
  private allowed(): Map<string, Present> {
    const out = new Map<string, Present>()
    if (this.status !== 'on' || !this.id || !this.ctx().epoch) return out
    for (const p of this.onCalls()) if (p.entry.call!.id === this.id) out.set(p.entry.device, p)
    return out
  }

  private closePeer(p: Peer): void {
    if (p.resend) clearTimeout(p.resend)
    if (p.politeWait) clearTimeout(p.politeWait)
    p.pc.close()
  }

  private async reconcile(): Promise<void> {
    if (this.status === 'on' && this.id) {
      const top = liveCalls([...this.onCalls().map((p): [string, CallMembership] => [p.entry.device, p.entry.call!]), [this.ctx().device, { id: this.id, since: this.since }]])[0]!
      if (top.id !== this.id) { await this.switchTo(top.id); return }
    }
    const allowed = this.allowed()
    for (const [device, peer] of this.peerMap) {
      if (!allowed.has(device)) {
        this.closePeer(peer)
        this.peerMap.delete(device)
      }
    }
    if (this.status !== 'on') return
    const me = this.ctx().device
    const now = this.ctx().now()
    for (const [d, w] of this.pendingOffers) if (now - w.at > SIGNAL_STALE_SECONDS) this.pendingOffers.delete(d)
    for (const [device, p] of allowed) {
      if (this.peerMap.has(device)) continue
      const peer = this.makePeer(device, p.entry.participant)
      const waiting = this.pendingOffers.get(device)
      if (waiting) {
        this.pendingOffers.delete(device)
        void this.onOffer(peer, waiting.body.sdp!)
        continue
      }
      if (me > device) void this.offer(peer)
      else peer.politeWait = setTimeout(() => { if (!peer.pc.remoteDescription && !peer.offered) void this.offer(peer) }, this.opts.politeOfferMs ?? 3_000)
    }
  }

  private makePeer(device: string, participant: string): Peer {
    const pc = this.env.createPeerConnection({ iceServers: this.opts.iceServers ?? [] })
    const peer: Peer = { device, participant, pc, stream: undefined, pendingIce: [], offered: false }
    for (const track of this.local?.getTracks() ?? []) pc.addTrack(track, this.local!)
    pc.onicecandidate = (e) => {
      if (e.candidate) void this.send(device, { type: 'ice', candidate: JSON.stringify(e.candidate.toJSON()) })
    }
    pc.ontrack = (e) => {
      peer.stream = e.streams[0] ?? peer.stream
      this.changed()
    }
    pc.onconnectionstatechange = () => this.changed()
    this.peerMap.set(device, peer)
    return peer
  }

  /** The stable room id, or the epoch id for a device that speaks profile 2
   *  (KithMoot's Android app reads that one). */
  private signalRoom(device: string): string {
    const ctx = this.ctx()
    const entry = this.room.roster.present().find((p) => p.entry.device === device)?.entry
    return entry?.callProfile === 2 && ctx.epoch ? ctx.epoch.id : ctx.roomId
  }

  private async send(device: string, body: Omit<SignalBody, 'roomId'>): Promise<void> {
    const ctx = this.ctx()
    await ctx.transport.publish(encodeSignal({ deviceSk: ctx.deviceSk, recipient: device, now: ctx.now(), body: { ...body, roomId: this.signalRoom(device) } }))
  }

  private async offer(peer: Peer): Promise<void> {
    if (peer.offered) return
    peer.offered = true
    const offer = await peer.pc.createOffer()
    await peer.pc.setLocalDescription(offer)
    const sdp = peer.pc.localDescription?.sdp ?? offer.sdp ?? ''
    peer.offerOut = sdp
    await this.send(peer.device, { type: 'offer', sdp })
    // Again at 1, 2, 4 and 8 seconds, then every 8, until it is answered.
    let wait = 1_000
    const again = () => {
      peer.resend = setTimeout(() => {
        if (peer.pc.localDescription?.type !== 'offer' || peer.pc.remoteDescription || peer.offerOut !== sdp || this.peerMap.get(peer.device) !== peer) return
        void this.send(peer.device, { type: 'offer', sdp })
        wait = Math.min(wait * 2, 8_000)
        again()
      }, wait)
    }
    again()
  }

  private async onOffer(start: Peer, sdp: string): Promise<void> {
    let peer = start
    // The same offer again: the answer was lost; send it again.
    if (sdp === peer.offerIn && peer.answerOut) { await this.send(peer.device, { type: 'answer', sdp: peer.answerOut }); return }
    // A new session from the other device: it started afresh, so does this one.
    const before = sdpSession((peer.pc.remoteDescription as { sdp?: string } | null)?.sdp)
    if (before && before !== sdpSession(sdp)) {
      this.closePeer(peer)
      this.peerMap.delete(peer.device)
      peer = this.makePeer(peer.device, peer.participant)
    }
    if (peer.pc.localDescription?.type === 'offer' && !peer.pc.remoteDescription) {
      // Offers crossed: the lower device is polite and gives way; the other keeps its own.
      if (this.ctx().device > peer.device) return
      this.closePeer(peer)
      this.peerMap.delete(peer.device)
      peer = this.makePeer(peer.device, peer.participant)
    }
    if (peer.politeWait) clearTimeout(peer.politeWait)
    await peer.pc.setRemoteDescription({ type: 'offer', sdp })
    await this.flushIce(peer)
    const answer = await peer.pc.createAnswer()
    await peer.pc.setLocalDescription(answer)
    const out = peer.pc.localDescription?.sdp ?? answer.sdp ?? ''
    peer.offerIn = sdp
    peer.answerOut = out
    await this.send(peer.device, { type: 'answer', sdp: out })
  }

  private async flushIce(peer: Peer): Promise<void> {
    for (const c of peer.pendingIce.splice(0)) await peer.pc.addIceCandidate(c).catch(() => {})
  }

  private async onSignal(event: Event): Promise<void> {
    const ctx = this.ctx()
    const roomIds = [ctx.roomId, ...(ctx.epoch ? [ctx.epoch.id] : [])]
    const s = decodeSignal(event, { deviceSk: ctx.deviceSk, roomIds, now: ctx.now() })
    if (!s || this.seenSignals.has(s.id)) return
    this.seenSignals.add(s.id)
    const peer = this.peerMap.get(s.from)
    if (!peer) {
      // An offer can beat its sender's roster entry. Keep it until the roster
      // says who it is from; never answer a device this phone does not show.
      if (s.body.type === 'offer') this.pendingOffers.set(s.from, { body: s.body, at: ctx.now() })
      return
    }
    try {
      if (s.body.type === 'offer') await this.onOffer(peer, s.body.sdp!)
      else if (s.body.type === 'answer') {
        if (peer.pc.localDescription?.type !== 'offer' || peer.pc.remoteDescription) return
        if (peer.resend) clearTimeout(peer.resend)
        await peer.pc.setRemoteDescription({ type: 'answer', sdp: s.body.sdp! })
        await this.flushIce(peer)
      } else if (s.body.type === 'ice') {
        const candidate = JSON.parse(s.body.candidate!) as unknown
        if (peer.pc.remoteDescription) await peer.pc.addIceCandidate(candidate).catch(() => {})
        else peer.pendingIce.push(candidate)
      }
    } catch (err) {
      console.error('kinclude: call signal failed', err)
    }
    this.changed()
  }

  private onRoomChange(): void {
    const ctx = this.ctx()
    if (this.status !== 'idle' && !ctx.epoch) {
      void this.leave('You can no longer read this room, so you left its call.')
      return
    }
    void this.reconcile()
    this.changed()
  }

  setMuted(muted: boolean): void {
    this.muted = muted
    for (const t of this.local?.getTracks() ?? []) if (t.kind === 'audio') t.enabled = !muted
    if (this.status === 'on' && this.id) void this.room.roster.set({ id: this.id, since: this.since }, this.tracks())
    this.changed()
  }

  setCameraOff(off: boolean): void {
    this.cameraOff = off
    for (const t of this.local?.getTracks() ?? []) if (t.kind === 'video') t.enabled = !off
    this.changed()
  }

  private stopLocal(): void {
    for (const t of this.local?.getTracks() ?? []) t.stop()
    this.local = undefined
  }

  async leave(reason?: string): Promise<void> {
    if (this.status === 'idle') return
    const call = this.id
    if (this.timer) clearInterval(this.timer)
    this.timer = undefined
    this.unwatchSignals?.()
    this.unwatchSignals = undefined
    for (const p of this.peerMap.values()) this.closePeer(p)
    this.peerMap.clear()
    this.pendingOffers.clear()
    this.stopLocal()
    const wasOn = this.status === 'on'
    this.status = 'idle'
    this.ended = reason
    this.changed()
    if (wasOn && call) {
      await this.room.roster.set(undefined, []).catch(() => {})
      await this.bell(false)
      if (this.ctx().epoch) await this.room.postCall(call, 'leave', this.video).catch(() => {})
    }
    this.releaseRoster?.()
    this.releaseRoster = undefined
    this.id = undefined
  }

  /** Stop listening altogether: leave the call if on it. */
  async close(): Promise<void> {
    await this.leave()
    this.unwatchRoom?.()
    this.unwatchRoom = undefined
  }
}
