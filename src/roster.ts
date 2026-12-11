import { finalizeEvent, getPublicKey, verifyEvent, type Event } from 'nostr-tools/pure'
import { nip44 } from 'nostr-tools'
import { hmac } from '@noble/hashes/hmac'
import { sha256 } from '@noble/hashes/sha2'
import { verifyDeviceCredential, type DeviceCredential } from '@forgesworn/fold-kit'
import type { CallMembership } from './call-wire.js'
import type { RelayTransport } from '@forgesworn/fold-kit'

/**
 * Who is in a room right now: KithMoot's roster (kind 20461), so Kinclude and
 * KithMoot see each other. `d` = the current epoch id, NIP-44 under the epoch
 * key, signed by the device; every 20 seconds while present, lapsing after
 * 100. The Kotlin twin is `RoomRoster` in `android/core/.../Roster.kt`.
 */
export const ROSTER_KIND = 20461
export const ROSTER_EVERY_MS = 20_000
export const ROSTER_STALE_SECONDS = 100
const FUTURE_SKEW_SECONDS = 60

export interface TrackAdvert { trackId: string; role: string; muted?: true }

export interface RosterEntry {
  participant: string
  device: string
  credential: DeviceCredential
  name?: string
  tracks: TrackAdvert[]
  claims: Record<string, number>
  updatedAt: number
  reply?: true
  left?: true
  agent?: true
  callProfile?: number
  spryKey?: string
  call?: CallMembership
}

export interface EpochKeys { id: string; key: Uint8Array }

/** The device's Spry signing key for a room, public half: KithMoot's `spryKey`. */
export function spryPublicKey(deviceSk: Uint8Array): string {
  return getPublicKey(hmac(sha256, deviceSk, new TextEncoder().encode('spry-device-v1')))
}

export function encodeRosterEntry(entry: RosterEntry, opts: { epoch: EpochKeys; deviceSk: Uint8Array }): Event {
  const body: Record<string, unknown> = {
    participant: entry.participant, device: entry.device, credential: entry.credential,
    ...(entry.name ? { name: entry.name.slice(0, 64) } : {}),
    tracks: entry.tracks, claims: entry.claims, updatedAt: entry.updatedAt,
    ...(entry.reply ? { reply: true } : {}), ...(entry.left ? { left: true } : {}),
    ...(entry.spryKey ? { spryKey: entry.spryKey } : {}), ...(entry.call && !entry.left ? { call: entry.call } : {}),
  }
  return finalizeEvent({
    kind: ROSTER_KIND, created_at: entry.updatedAt, tags: [['d', opts.epoch.id]],
    content: nip44.v2.encrypt(JSON.stringify(body), opts.epoch.key),
  }, opts.deviceSk)
}

/** A roster entry signed by the device it names, whose credential is for this room and that participant. */
export function decodeRosterEntry(event: Event, opts: { epoch: EpochKeys; roomId: string; now: number }): RosterEntry | null {
  try {
    if (event.kind !== ROSTER_KIND || event.tags.find((t) => t[0] === 'd')?.[1]?.toLowerCase() !== opts.epoch.id) return null
    if (!verifyEvent(event)) return null
    const raw = JSON.parse(nip44.v2.decrypt(event.content, opts.epoch.key)) as Record<string, unknown>
    if (typeof raw.participant !== 'string' || typeof raw.device !== 'string' || typeof raw.updatedAt !== 'number') return null
    const device = raw.device.toLowerCase()
    const participant = raw.participant.toLowerCase()
    if (device !== event.pubkey.toLowerCase() || raw.updatedAt > opts.now + FUTURE_SKEW_SECONDS) return null
    const v = verifyDeviceCredential(raw.credential as DeviceCredential, { roomId: opts.roomId, now: opts.now })
    if (!v.ok || v.device.toLowerCase() !== device || v.participant.toLowerCase() !== participant) return null
    const call = raw.call as { id?: unknown; since?: unknown } | undefined
    const tracks = Array.isArray(raw.tracks) ? (raw.tracks as unknown[]).filter((t): t is TrackAdvert =>
      !!t && typeof (t as TrackAdvert).trackId === 'string' && typeof (t as TrackAdvert).role === 'string') : []
    return {
      participant, device, credential: raw.credential as DeviceCredential,
      ...(typeof raw.name === 'string' && raw.name.trim() ? { name: raw.name.trim().slice(0, 64) } : {}),
      tracks, claims: {}, updatedAt: raw.updatedAt,
      ...(raw.reply === true ? { reply: true as const } : {}),
      ...(raw.left === true ? { left: true as const } : {}),
      ...(raw.agent === true ? { agent: true as const } : {}),
      ...(raw.callProfile === 2 ? { callProfile: 2 } : {}),
      ...(typeof raw.spryKey === 'string' && /^[0-9a-f]{64}$/i.test(raw.spryKey) ? { spryKey: raw.spryKey.toLowerCase() } : {}),
      ...(call && typeof call.id === 'string' && /^[0-9a-f]{32}$/i.test(call.id) && typeof call.since === 'number' && call.since >= 0
        ? { call: { id: call.id.toLowerCase(), since: Math.floor(call.since) } } : {}),
    }
  } catch {
    return null
  }
}

export interface Present { entry: RosterEntry; at: number }

/**
 * This device's presence in one room, and everyone else's. Its own entry is
 * published only while something holds the roster: a room's screen being
 * open, or a call.
 */
export class RoomRoster {
  readonly spryKey: string
  private readonly seen = new Map<string, Present>()
  private sub: { id: string; stop: () => void } | undefined
  private holds = 0
  private timer: ReturnType<typeof setInterval> | undefined
  private call: CallMembership | undefined
  private tracks: TrackAdvert[] = []

  constructor(private readonly opts: {
    transport: RelayTransport
    participant: string
    device: string
    deviceSk: Uint8Array
    credential: () => DeviceCredential | undefined
    name?: string
    roomId: string
    epoch: () => EpochKeys | undefined
    now: () => number
    everyMs?: number
    onChange?: () => void
  }) {
    this.spryKey = spryPublicKey(opts.deviceSk)
  }

  /** Keep this device present until the returned function is called. */
  hold(): () => void {
    if (this.holds++ === 0) {
      this.watch()
      void this.announce()
      this.timer = setInterval(() => { this.watch(); void this.announce(); this.prune() }, this.opts.everyMs ?? ROSTER_EVERY_MS)
    }
    let released = false
    return () => {
      if (released) return
      released = true
      if (--this.holds === 0 && this.timer) { clearInterval(this.timer); this.timer = undefined }
    }
  }

  held(): boolean { return this.holds > 0 }

  /** Say at once what call this device is on, and with which tracks. */
  async set(call: CallMembership | undefined, tracks: TrackAdvert[]): Promise<void> {
    this.call = call
    this.tracks = tracks
    this.watch()
    await this.announce()
  }

  /** The room moved to a new epoch, or this device's reading changed. */
  refresh(): void {
    const before = this.sub?.id
    this.watch()
    if (this.holds > 0 && this.sub?.id !== before) void this.announce()
  }

  present(): Present[] {
    this.prune()
    return [...this.seen.values()]
  }

  async farewell(): Promise<void> { await this.announce(false, true).catch(() => {}) }

  close(): void {
    this.sub?.stop()
    this.sub = undefined
    if (this.timer) clearInterval(this.timer)
    this.timer = undefined
  }

  private prune(): void {
    const t = this.opts.now()
    for (const [d, p] of this.seen) if (t - p.at > ROSTER_STALE_SECONDS) this.seen.delete(d)
  }

  private watch(): void {
    const e = this.opts.epoch()
    if (!e) {
      this.sub?.stop(); this.sub = undefined
      if (this.seen.size) { this.seen.clear(); this.opts.onChange?.() }
      return
    }
    if (this.sub?.id === e.id) return
    this.sub?.stop()
    this.seen.clear()
    const stop = this.opts.transport.subscribe([{ kinds: [ROSTER_KIND], '#d': [e.id] }], (ev: Event) => this.onEvent(ev))
    this.sub = { id: e.id, stop }
  }

  private lastSent = 0
  private sending: Promise<void> = Promise.resolve()

  /** Publish this device's entry. The newest entry wins, by time, so two in one second could
   *  arrive the wrong way round and the old one win: each is stamped at least a second after
   *  the one before, and they go out in order. */
  private announce(reply = false, left = false): Promise<void> {
    this.sending = this.sending.then(() => this.publishEntry(reply, left)).catch(() => {})
    return this.sending
  }

  private async publishEntry(reply: boolean, left: boolean): Promise<void> {
    const e = this.opts.epoch()
    const credential = this.opts.credential()
    if (!e || !credential) return
    const at = Math.max(this.opts.now(), this.lastSent + 1)
    this.lastSent = at
    const entry: RosterEntry = {
      participant: this.opts.participant, device: this.opts.device, credential,
      ...(this.opts.name ? { name: this.opts.name } : {}),
      tracks: left ? [] : this.tracks, claims: {}, updatedAt: at,
      ...(reply ? { reply: true as const } : {}), ...(left ? { left: true as const } : {}),
      spryKey: this.spryKey, ...(this.call && !left ? { call: this.call } : {}),
    }
    await this.opts.transport.publish(encodeRosterEntry(entry, { epoch: e, deviceSk: this.opts.deviceSk })).catch(() => {})
  }

  private onEvent(ev: Event): void {
    const e = this.opts.epoch()
    if (!e) return
    const entry = decodeRosterEntry(ev, { epoch: e, roomId: this.opts.roomId, now: this.opts.now() })
    if (!entry || entry.device === this.opts.device) return
    const held = this.seen.get(entry.device)
    if (held && held.entry.updatedAt > entry.updatedAt) return
    if (entry.left) { this.seen.delete(entry.device); this.opts.onChange?.(); return }
    this.seen.set(entry.device, { entry, at: this.opts.now() })
    this.opts.onChange?.()
    // Somebody new: answer, so they see this device without waiting for its next beat.
    if (!held && !entry.reply && this.holds > 0) void this.announce(true)
  }
}

