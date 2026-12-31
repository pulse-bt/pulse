// The bot's phone: answers calls and makes them with a real WebRTC connection. Signals as in Calls.swift and Calls.kt
const crypto = require("crypto"), http = require("http");
const { MediaStream, RTCPeerConnection, nonstandard: { RTCAudioSource, RTCAudioSink, RTCVideoSource, RTCVideoSink } } = require("@roamhq/wrtc");

// Both tracks in one stream, as the phones send them: the iPhone finds the picture by it
const attach = (me) => { const stream = new MediaStream(); for (const track of [me.sound, me.picture]) me.pc.addTrack(track, stream); };
const stats = { live: 0, heard: 0, camera: 0, last: "", width: 0, height: 0, frames: 0, bytes: 0 }, dev = "bot-device";
let now = null;

module.exports = (send, write) => { // send(user, call, signal)
  const group = require("./group")(send);
  function make(user, call) {
    const pc = new RTCPeerConnection(), me = { user, call, pc, early: [], ready: false };
    const source = new RTCAudioSource(), track = source.createTrack();
    let t = 0;
    me.timer = setInterval(() => { // a quiet 440 Hz, ten milliseconds at a time
      const samples = new Int16Array(480).map(() => Math.sin(2 * Math.PI * 440 * t++ / 48000) * 3000);
      source.onData({ samples, sampleRate: 48000, bitsPerSample: 16, channelCount: 1, numberOfFrames: 480 });
    }, 10);
    me.sound = track;
    me.screen = new RTCVideoSource();
    me.picture = me.screen.createTrack();
    pc.onicecandidate = ({ candidate: c }) => c && c.candidate && send(user, call, { t: "ice", dev, sdp: c.candidate, mid: c.sdpMid, idx: c.sdpMLineIndex });
    pc.ontrack = ({ track }) => { if (track.kind === "audio") { me.sink = new RTCAudioSink(track); me.sink.ondata = () => stats.heard++; } };
    pc.addEventListener("track", ({ track }) => {
      if (track.kind !== "video") return;
      me.film = new RTCVideoSink(track);
      me.film.onframe = ({ frame }) => { stats.frames++; stats.width = frame.width; stats.height = frame.height; };
    });
    pc.onconnectionstatechange = () => { console.log("call", pc.connectionState); if (pc.connectionState === "connected") stats.live++; };
    return (now = me);
  }
  const close = () => { if (!now) return; clearInterval(now.timer); clearInterval(now.show); now.picture.stop(); now.sink?.stop(); now.film?.stop(); now.sound.stop(); now.pc.close(); now = null; };
  const flush = async () => { now.ready = true; for (const c of now.early.splice(0)) await now.pc.addIceCandidate(c); };

  http.createServer(async (req, res) => {
    const [, what, user] = req.url.split("/");
    if (what === "group") return res.end(JSON.stringify(await group.command(user, req.url.split("/").slice(3))));
    if (what === "write") await write(user);
    if (what === "call") {
      close();
      const me = make(user, crypto.randomUUID());
      attach(me);
      const offer = await me.pc.createOffer();
      send(user, me.call, { t: "offer", dev, sdp: offer.sdp, at: Date.now() / 1000 });
      await me.pc.setLocalDescription(offer);
    }
    if (what === "film" && now && !now.show) { // a face made of circles, ten times a second
      const me = now, w = 360, h = 640, data = new Uint8ClampedArray(w * h * 1.5).fill(128);
      const spot = (x, y, cx, cy, r) => (x - cx) ** 2 + (y - cy) ** 2 < r * r;
      for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) data[y * w + x] = spot(x, y, 140, 270, 14) || spot(x, y, 220, 270, 14) ? 30 : spot(x, y, 180, 300, 110) ? 215 : 110 + y / 12;
      me.show = setInterval(() => me.screen.onFrame({ width: w, height: h, data }), 100);
      send(me.user, me.call, { t: "cam", dev, on: true });
    }
    if (what === "hang" && now) { send(now.user, now.call, { t: "end", dev }); close(); }
    if (now) for (const r of (await now.pc.getStats()).values()) if (r.type === "inbound-rtp" && r.kind === "video") stats.bytes = r.bytesReceived;
    res.end(JSON.stringify(stats));
  }).listen(8085);

  return async (user, call, s) => {
    if (s.g) return group.signal(user, s);
    console.log("call signal", s.t, s.why || "");
    stats.last = s.t;
    if (s.t === "offer") {
      close();
      const me = make(user, call);
      send(user, call, { t: "ring", dev });
      await new Promise((r) => setTimeout(r, 2500));
      if (now !== me) return;
      await me.pc.setRemoteDescription({ type: "offer", sdp: s.sdp });
      attach(me);
      const answer = await me.pc.createAnswer();
      send(user, call, { t: "answer", dev, sdp: answer.sdp });
      await me.pc.setLocalDescription(answer);
      return flush();
    }
    if (!now || now.call !== call) return;
    if (s.t === "answer") { send(user, call, { t: "taken", dev: s.dev }); await now.pc.setRemoteDescription({ type: "answer", sdp: s.sdp }); return flush(); }
    if (s.t === "ice") { const c = { candidate: s.sdp, sdpMid: s.mid, sdpMLineIndex: s.idx }; if (now.ready) await now.pc.addIceCandidate(c); else now.early.push(c); }
    if (s.t === "cam" && s.on) stats.camera++;
    if (s.t === "end") close();
  };
};
