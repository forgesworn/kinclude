import { afterEach, expect, it, vi } from 'vitest'
import { iceServers } from './identity.js'

afterEach(() => vi.unstubAllGlobals())

it('uses no public STUN on a fresh install or after loading the old default', () => {
  const getItem = vi.fn<() => string | null>().mockReturnValue(null)
  vi.stubGlobal('localStorage', { getItem })
  expect(iceServers()).toEqual([])
  getItem.mockReturnValue('stun:stun.cloudflare.com:3478')
  expect(iceServers()).toEqual([])
})

it('keeps the chosen TURN server if saved alongside the old default', () => {
  vi.stubGlobal('localStorage', {
    getItem: () => 'stun:stun.cloudflare.com:3478\nturn:relay.example:3478 user password',
  })
  expect(iceServers()).toEqual([{ urls: 'turn:relay.example:3478', username: 'user', credential: 'password' }])
})
