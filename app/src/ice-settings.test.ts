import { expect, it } from 'vitest'
import { defaultStunServers, parseIce, withStunServers } from './identity.js'

it('removes or resets STUN and keeps the TURN login', () => {
  const defaults = defaultStunServers()
  const relay = 'turn:private.example:3478 family example-pass'
  const saved = `stun:custom.example, ${relay}`
  expect(defaults).toEqual(['stun:stun.cloudflare.com:3478'])
  expect(withStunServers(saved, [])).toBe(relay)
  expect(parseIce(withStunServers(saved, defaults))).toEqual([
    { urls: defaults[0] },
    { urls: 'turn:private.example:3478', username: 'family', credential: 'example-pass' },
  ])
  expect(withStunServers(defaults[0]!, [])).toBe('')
})
