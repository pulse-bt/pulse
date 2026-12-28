// Small proxies for the checks: SOCKS5 on 8081, HTTP on 8082, both only with user/pass. How often each was used: GET :8083
const net = require('net'), http = require('http')
const used = { socks5: 0, http: 0, refused: 0 }
const join = (a, b) => { a.pipe(b); b.pipe(a); for (const s of [a, b]) s.on('error', () => { a.destroy(); b.destroy() }) }
const real = host => host == '10.0.2.2' ? '127.0.0.1' : host // what the Android emulator calls this machine
const reader = socket => { // exact numbers of bytes, whatever the pieces they come in
  let have = Buffer.alloc(0), want = null
  const look = () => { if (want && have.length >= want.n) { const w = want; want = null; const out = have.subarray(0, w.n); have = have.subarray(w.n); w.done(out) } }
  const take = d => { have = Buffer.concat([have, d]); look() }
  socket.on('data', take)
  return { read: n => new Promise(done => { want = { n, done }; look() }), rest: () => { socket.off('data', take); socket.pause(); return have } }
}

net.createServer(async s => {
  s.on('error', () => {})
  const r = reader(s)
  const [, count] = await r.read(2)
  const ways = await r.read(count)
  if (!ways.includes(2)) { used.refused++; return s.end(Buffer.from([5, 255])) }
  s.write(Buffer.from([5, 2]))
  const user = await r.read((await r.read(2))[1]), pass = await r.read((await r.read(1))[0])
  if (user != 'user' || pass != 'pass') { used.refused++; return s.end(Buffer.from([1, 1])) }
  s.write(Buffer.from([1, 0]))
  const kind = (await r.read(4))[3]
  const host = kind == 1 ? [...await r.read(4)].join('.') : kind == 3 ? String(await r.read((await r.read(1))[0])) : (await r.read(16)).toString('hex').match(/.{4}/g).join(':')
  const port = (await r.read(2)).readUInt16BE()
  const far = net.connect(port, real(host), () => {
    used.socks5++
    s.write(Buffer.from([5, 0, 0, 1, 0, 0, 0, 0, 0, 0]))
    far.write(r.rest())
    join(s, far)
  }).on('error', () => s.destroy())
}).listen(8081)

net.createServer(s => {
  let head = Buffer.alloc(0)
  s.on('error', () => {})
  const take = d => {
    head = Buffer.concat([head, d])
    const end = head.indexOf('\r\n\r\n')
    if (end < 0) return
    s.off('data', take); s.pause()
    const lines = head.subarray(0, end).toString('latin1').split('\r\n'), [method, target] = lines[0].split(' ')
    if (!lines.some(l => l.toLowerCase() == 'proxy-authorization: basic ' + Buffer.from('user:pass').toString('base64').toLowerCase())) {
      used.refused++
      return s.end('HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm="test"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n')
    }
    const url = new URL(method == 'CONNECT' ? 'http://' + target : target)
    const far = net.connect(url.port || 80, real(url.hostname), () => {
      used.http++
      if (method == 'CONNECT') { s.write('HTTP/1.1 200 OK\r\n\r\n'); far.write(head.subarray(end + 4)) }
      else far.write([`${method} ${url.pathname}${url.search} HTTP/1.1`, ...lines.slice(1).filter(l => !/^proxy-/i.test(l))].join('\r\n') + head.subarray(end).toString('latin1'))
      join(s, far)
    }).on('error', () => s.destroy())
  }
  s.on('data', take)
}).listen(8082)

http.createServer((_, res) => res.end(JSON.stringify(used))).listen(8083, () => console.log('proxies ready'))
