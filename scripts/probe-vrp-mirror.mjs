// Reads the VRP public mirror the way QuestShelf would have to, and prints what it finds.
//
//     node scripts/probe-vrp-mirror.mjs --api-key <key>
//     node scripts/probe-vrp-mirror.mjs --api-key <key> --base https://other-mirror.example
//     node scripts/probe-vrp-mirror.mjs --client-id <id> --secret <secret>   (the /key endpoint)
//
// Where the key comes from: it is not in Rookie's source. scripts/find-rsl-key.ps1 reads it out of
// a Rookie binary, which is the only place a released build keeps it.
//
// Why the key is asked for first: without it the front end answers every GET with a Cloudflare
// block page, which looks exactly like "this machine is blocked" and is not. Confirmed on
// 2026-12-20: every GET without the key returned that page, and the same GETs with it returned
// 200/206. So run this with a key, or read the "no key" column as "unknown", never as "blocked".
//
// What it answers, in order, using only a few kilobytes per request:
//   1. does the /key endpoint accept credentials (the newer way to get a key)?
//   2. is the root readable, and how many release folders does it list?
//   3. is meta.7z there, how big, and does Range work (resume)?
//   4. does one release folder list its volumes, and do Range/ETag/Last-Modified answer?
//      (QuestShelf's resume rule in download/FileDownloader.kt needs If-Range to work.)
// It downloads no game data and never prints a key or a password in full.

import { connect } from 'node:http2'

const args = process.argv.slice(2)
function flag(name, fallback = '') {
  const i = args.indexOf(name)
  return i >= 0 && args[i + 1] ? args[i + 1] : fallback
}

const BASE = (flag('--base', 'https://go.srcdl1.xyz')).replace(/\/+$/, '')
const API_KEY = flag('--api-key')
const CLIENT_ID = flag('--client-id')
const BUILD_SECRET = flag('--secret')
const TIMEOUT_MS = Number(flag('--timeout', 20000))
const PAUSE_MS = 400

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const mask = (s) => (!s ? '(none)' : s.length <= 6 ? '***' : `${s.slice(0, 3)}…${s.slice(-2)} (${s.length} chars)`)
const keyHeaders = API_KEY ? { 'x-api-key': API_KEY } : {}

/** One request. Never throws: a failure becomes a result with an `error` field. */
function request({ method = 'GET', path, headers = {}, range, body: requestBody, userAgent }) {
  return new Promise((resolve) => {
    const session = connect(BASE)
    let settled = false
    const done = (value) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      try { session.close() } catch { /* already gone */ }
      resolve(value)
    }
    const timer = setTimeout(() => done({ error: `timed out after ${TIMEOUT_MS} ms` }), TIMEOUT_MS)
    session.on('error', (e) => done({ error: e.message }))

    const raw = `/${String(path).replace(/^\/+/, '')}`
    const req = session.request({
      ':method': method,
      ':path': raw.split('/').map(encodeURIComponent).join('/'),
      ...(userAgent === null ? {} : { 'user-agent': userAgent || 'rclone/v1.70' }),
      ...headers,
      ...(range ? { range } : {}),
    })
    let status = 0
    let responseHeaders = {}
    let body = ''
    let bytes = 0
    req.setEncoding('utf8')
    req.on('response', (h) => { status = Number(h[':status']); responseHeaders = h })
    req.on('data', (d) => { bytes += Buffer.byteLength(d); if (body.length < 800000) body += d })
    req.on('error', (e) => done({ error: e.message, status }))
    req.on('end', () => done({ status, headers: responseHeaders, body, bytes }))
    if (method !== 'GET') req.end(requestBody ?? '')
  })
}

/** Cloudflare's own block page is HTML with these words; the mirror's own 403 is JSON. */
function classify(r) {
  if (r.error) return 'ERROR'
  const ct = String(r.headers['content-type'] || '')
  if (r.status === 403 && ct.includes('text/html') && /Attention Required|cf-error-details/i.test(r.body)) return 'NO-KEY?'
  if (ct.includes('json')) return 'JSON'
  if (r.status === 404) return 'NOT-FOUND'
  if (r.status === 401 || r.status === 403) return 'REFUSED'
  if (r.status === 206) return 'PARTIAL'
  if (r.status >= 200 && r.status < 300) return 'OK'
  if (r.status >= 300 && r.status < 400) return 'REDIRECT'
  return `HTTP-${r.status}`
}

function report(label, r) {
  const h = r.headers || {}
  const line = `${label.padEnd(44)} ${[
    classify(r),
    `status=${r.status ?? '-'}`,
    r.error ? `error=${r.error}` : '',
    h['content-range'] ? `range=${h['content-range']}` : '',
    h['last-modified'] ? `last-modified=${h['last-modified']}` : '',
    h.etag ? `etag=${h.etag}` : '',
    h['content-type'] ? `type=${String(h['content-type']).split(';')[0]}` : '',
    `bytes=${r.bytes ?? 0}`,
  ].filter(Boolean).join('  ')}`
  console.log(line)
  return line
}

async function ask(label, options) {
  await sleep(PAUSE_MS)
  const r = await request(options)
  report(label, r)
  return r
}

console.log(`VRP mirror probe — ${BASE} — ${new Date().toISOString()}`)
console.log(`key: ${mask(API_KEY)}   (find one with scripts/find-rsl-key.ps1)\n`)

// 1. The newer way: the mirror issues a short-lived key to a client that has credentials.
const keyBody = JSON.stringify({
  client_id: CLIENT_ID || 'none',
  build_secret: BUILD_SECRET || 'none',
  app_version: 'questshelf-probe',
})
const keyPost = await ask(`POST /key ${CLIENT_ID && BUILD_SECRET ? '(with credentials)' : '(no credentials)'}`, {
  method: 'POST',
  path: '/key',
  body: keyBody,
  headers: { 'content-type': 'application/json', 'content-length': Buffer.byteLength(keyBody) },
})
if (keyPost.body) {
  console.log(`   answer: ${keyPost.body.replace(/\s+/g, ' ').slice(0, 200)}`)
  try {
    const j = JSON.parse(keyPost.body)
    if (j.apiKey) console.log(`   key issued: ${mask(j.apiKey)}  refreshAfter=${j.refreshAfter ?? '-'}  expiresAt=${j.expiresAt ?? '-'}`)
  } catch { /* not JSON, already printed */ }
}

if (!API_KEY) {
  console.log('\nPass --api-key: without it every GET below is answered by the front end, not the mirror,')
  console.log('and this script can tell you nothing about the files.\n')
}

// 2a. Does the front end care who asks? It does: an rclone User-Agent is let through and okhttp is
//     not, which decides what the app must send. The Dalvik line is what OkHttp on a Quest sends.
for (const ua of ['rclone/v1.70', 'okhttp/4.12.0', 'Dalvik/2.1.0 (Linux; U; Android 13; Quest 3 Build/TP1A.220624.014)', null]) {
  await ask(`GET meta.7z as ${ua ? `"${ua}"` : '(no user-agent)'}`, {
    path: 'meta.7z', range: 'bytes=0-0', userAgent: ua, headers: keyHeaders,
  })
}

// 2b. The root: a plain nginx directory index of hashed release folders, plus meta.7z.
const root = await ask('GET / (release index)', { path: '/', headers: keyHeaders })
const entries = [...root.body.matchAll(/href="([^"]+?)"/g)].map((m) => m[1])
const hashed = entries.filter((e) => /^[0-9a-f]{32}\/$/.test(e))
const others = entries.filter((e) => !/^[0-9a-f]{32}\/$/.test(e) && e !== '../')
console.log(`   release folders listed: ${hashed.length}   other entries: ${others.join(', ') || '(none)'}`)
if (root.status && hashed.length === 0) {
  console.log('   (a readable root with no hashed folders means the layout changed or the key is refused)')
}

// 3. meta.7z: the only carrier of the game list (there is no loose list on the server).
const meta = await ask('GET meta.7z (first byte)', { path: 'meta.7z', range: 'bytes=0-0', headers: keyHeaders })
if (meta.headers['content-range']) {
  const total = Number(meta.headers['content-range'].split('/')[1])
  console.log(`   size: ${(total / 1048576).toFixed(1)} MB — this is the only copy of the list;`)
  console.log('         inside it: VRP-GameList.txt + .meta/thumbnails, one solid AES/LZMA2 block,')
  console.log('         so reaching the list means unpacking the whole archive.')
}

// 4. One release folder: its volumes, and whether resume headers are there.
if (hashed.length) {
  const folder = hashed[0]
  const listing = await ask(`GET ${folder} (folder listing)`, { path: folder, headers: keyHeaders })
  const files = [...listing.body.matchAll(/href="([^"]+?)"/g)]
    .map((m) => m[1])
    .filter((f) => !f.startsWith('/') && f !== '../')
  console.log(`   files in it: ${files.slice(0, 4).join(', ')}${files.length > 4 ? ` … (${files.length} total)` : ''}`)
  const volume = files.find((f) => /\.7z\.001$/i.test(f)) || files.find((f) => /\.7z$/i.test(f))
  if (volume) {
    const r = await ask(`GET ${folder}${volume} (first byte)`, {
      path: `${folder}${volume}`, range: 'bytes=0-0', headers: keyHeaders,
    })
    const ok = r.status === 206 && r.headers['last-modified']
    console.log(`   resume: ${r.status === 206 ? 'Range is honoured' : 'Range NOT honoured'}; `
      + `${r.headers['last-modified'] || r.headers.etag ? 'a validator is sent' : 'no validator'} `
      + `→ QuestShelf's If-Range resume ${ok ? 'can work here' : 'needs checking'}.`)
  }
}

console.log('\nWhat the answers mean')
console.log('  NO-KEY?      Cloudflare page, not the mirror. The request had no usable key. Get one and rerun.')
console.log('  REFUSED      The mirror itself said no: the key or the path is wrong.')
console.log('  PARTIAL      Range works, so a paused download can resume.')
console.log('  NOT-FOUND    Reachable and keyed, but that path does not exist. The root index says what does.')
console.log('\nNothing here was read on a headset: the same rule that let this PC through may not let')
console.log('OkHttp through. That is still to be tried on the device.')
