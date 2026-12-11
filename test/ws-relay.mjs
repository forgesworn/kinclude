#!/usr/bin/env node
// A small NIP-01 relay for development and the end-to-end tests: no
// network, no disk. Regular events are kept in memory and replayed;
// ephemeral events (20000-29999) go to whoever is listening and are
// forgotten. Signatures are checked, as a real relay would.
//
// With auth on (a third argument "auth", or $KINCLUDE_RELAY_AUTH=1) it acts
// like a private relay: it sends a NIP-42 challenge, and refuses reads and
// writes with "auth-required:" until the connection signs in.
//
// With $KINCLUDE_RELAY_LOG=1 it logs every connection, subscription and
// event (kinds and short ids only), to chase delivery problems in CI.
//
//   node test/ws-relay.mjs [port] [auth]   (default 7777, or $KINCLUDE_RELAY_PORT)
import { WebSocketServer } from 'ws'
import { verifyEvent } from 'nostr-tools/pure'
import { matchFilters } from 'nostr-tools/filter'

const short = (v) => (typeof v === 'string' ? v.slice(0, 8) : v)
const brief = (f) => JSON.stringify(Object.fromEntries(Object.entries(f).map(([k, v]) => [k, Array.isArray(v) ? v.map(short) : v])))

export function startRelay(port = 7777, auth = false, logging = false) {
  const stored = []
  const ids = new Set()
  const wss = new WebSocketServer({ port })
  let connections = 0
  wss.on('connection', (ws) => {
    const subs = new Map()
    const conn = ++connections
    const log = logging ? (text) => console.log(`${new Date().toISOString()} c${conn} ${text}`) : () => {}
    log('open')
    ws.on('close', () => log('closed'))
    const challenge = Math.random().toString(36).slice(2)
    let signedIn = !auth
    if (auth) ws.send(JSON.stringify(['AUTH', challenge]))
    ws.on('message', (raw) => {
      let msg
      try { msg = JSON.parse(String(raw)) } catch { return }
      if (!Array.isArray(msg)) return
      const [type, ...rest] = msg
      if (type === 'AUTH') {
        const event = rest[0]
        const tag = (k) => event?.tags?.find((t) => t[0] === k)?.[1]
        const ok = event && verifyEvent(event) && event.kind === 22242 && tag('challenge') === challenge && tag('relay') &&
          Math.abs(event.created_at - Date.now() / 1000) < 600
        if (ok) signedIn = true
        ws.send(JSON.stringify(['OK', event?.id ?? '', !!ok, ok ? '' : 'auth-required: bad sign-in']))
        return
      }
      if (!signedIn && type === 'EVENT') { ws.send(JSON.stringify(['OK', rest[0]?.id ?? '', false, 'auth-required: sign in first'])); return }
      if (!signedIn && type === 'REQ') { ws.send(JSON.stringify(['CLOSED', rest[0], 'auth-required: sign in first'])); return }
      if (type === 'EVENT') {
        const event = rest[0]
        if (!event || !verifyEvent(event)) {
          ws.send(JSON.stringify(['OK', event?.id ?? '', false, 'invalid: bad signature']))
          return
        }
        ws.send(JSON.stringify(['OK', event.id, true, '']))
        if (ids.has(event.id)) { log(`event ${event.kind} ${short(event.id)} again`); return }
        ids.add(event.id)
        const ephemeral = event.kind >= 20000 && event.kind < 30000
        if (!ephemeral) stored.push(event)
        let sent = 0
        for (const client of wss.clients) {
          if (client.readyState !== 1) continue
          for (const [subId, filters] of client.subs ?? []) {
            if (matchFilters(filters, event)) { client.send(JSON.stringify(['EVENT', subId, event])); sent++ }
          }
        }
        const p = event.tags.filter((t) => t[0] === 'p').map((t) => short(t[1])).join(',')
        log(`event ${event.kind} ${short(event.id)}${p ? ' p=' + p : ''} sent live to ${sent}`)
      } else if (type === 'REQ') {
        const [subId, ...filters] = rest
        subs.set(subId, filters)
        ws.subs = subs
        let replayed = 0
        for (const event of stored) if (matchFilters(filters, event)) { ws.send(JSON.stringify(['EVENT', subId, event])); replayed++ }
        ws.send(JSON.stringify(['EOSE', subId]))
        log(`req ${subId} ${filters.map(brief).join(' ')} replayed ${replayed}`)
      } else if (type === 'CLOSE') {
        subs.delete(rest[0])
        log(`close ${rest[0]}`)
      }
    })
    ws.subs = subs
  })
  return { wss, close: () => new Promise((r) => wss.close(r)) }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const port = Number(process.argv[2] ?? process.env.KINCLUDE_RELAY_PORT ?? 7777)
  startRelay(port, process.argv[3] === 'auth' || process.env.KINCLUDE_RELAY_AUTH === '1', process.env.KINCLUDE_RELAY_LOG === '1')
  console.log(`kinclude test relay on ws://localhost:${port}`)
}
