// Calls of a group: the bot comes with several devices at once. Signals as in GroupCalls.swift and GroupCalls.kt
const crypto = require("crypto");
const { MediaStream, RTCPeerConnection, nonstandard: { RTCAudioSource, RTCAudioSink, RTCVideoSource, RTCVideoSink } } = require("@roamhq/wrtc");
const stats = { devices: 0, live: 0, heard: 0, frames: 0, here: 0, ring: 0, bye: 0, camera: false, mute: false, wrong: "" };
let g = "", user = "", since = 0, ring = false, loud = true, devices = new Map(), phone = "";

module.exports = (send) => {
  const tell = (d, s) => send(user, crypto.randomUUID(), { ...s, g, dev: d.dev });
  const here = (d) => tell(d, { t: "here", at: Date.now() / 1000, since, cam: d.film, mute: false, ...(ring ? { ring: true } : {}) });
  const shut = (d) => { if (!d.pc) return; clearInterval(d.beep); clearInterval(d.show); d.sink?.stop(); d.eye?.stop(); d.sound.stop(); d.picture.stop(); d.pc.close(); d.pc = null; };

  function make(d, id) {
    shut(d);
    const pc = new RTCPeerConnection(), source = new RTCAudioSource(), screen = new RTCVideoSource(), stream = new MediaStream();
    Object.assign(d, { pc, id, early: [], ready: false, sound: source.createTrack(), picture: screen.createTrack(), sink: null, eye: null });
    let t = 0;
    d.beep = setInterval(() => source.onData({ samples: new Int16Array(480).map(() => loud ? Math.sin(2 * Math.PI * 440 * t++ / 48000) * 9000 : 0), sampleRate: 48000, bitsPerSample: 16, channelCount: 1, numberOfFrames: 480 }), 10);
    const w = 160, h = 120, data = new Uint8ClampedArray(w * h * 1.5).fill(128).fill(120 + d.n * 15, 0, w * h);
    if (d.film) d.show = setInterval(() => screen.onFrame({ width: w, height: h, data }), 200);
    d.attach = () => { for (const track of [d.sound, d.picture]) pc.addTrack(track, stream); };
    pc.onicecandidate = ({ candidate: c }) => c && c.candidate && tell(d, { t: "gice", to: phone, p: id, sdp: c.candidate, mid: c.sdpMid, idx: c.sdpMLineIndex });
    pc.ontrack = ({ track }) => {
      if (track.kind === "audio") { d.sink = new RTCAudioSink(track); d.sink.ondata = () => { stats.heard++; d.heard++; }; }
      else { d.eye = new RTCVideoSink(track); d.eye.onframe = () => stats.frames++; }
    };
    return pc;
  }
  async function offer(d) {
    const pc = make(d, crypto.randomUUID());
    d.attach();
    const o = await pc.createOffer();
    tell(d, { t: "goffer", to: phone, p: d.id, sdp: o.sdp });
    await pc.setLocalDescription(o);
  }
  const flush = async (d) => { d.ready = true; for (const c of d.early.splice(0)) await d.pc.addIceCandidate(c); };
  setInterval(() => devices.forEach((d) => { if (!d.silent) here(d); }), 5000);

  return {
    // join/<group>/<user>/<how many>/<ring>, hang, vanish (no goodbye), break (only the connections), film, quiet
    async command(what, args) {
      if (what === "join") {
        [g, user] = args; since = Date.now() / 1000; ring = args[3] === "ring"; loud = true; phone = "";
        devices.forEach(shut); devices = new Map();
        Object.assign(stats, { heard: 0, frames: 0, here: 0, ring: 0, bye: 0, wrong: "" });
        for (let n = 0; n < Number(args[2] || 2); n++) { const dev = (n % 2 ? "zz-" : "00-") + n; devices.set(dev, { dev, n, film: false, heard: 0 }); }
        devices.forEach(here);
      }
      if (what === "film") devices.forEach((d) => { d.film = true; if (d.pc) { shut(d); if (d.dev < phone) offer(d); } here(d); });
      if (what === "quiet") loud = false;
      if (what === "one") { const d = [...devices.values()].at(-1); tell(d, { t: "bye" }); shut(d); devices.delete(d.dev); }
      if (what === "break") devices.forEach(shut);
      if (what === "vanish") { devices.forEach(shut); devices = new Map(); }
      if (what === "hang") { devices.forEach((d) => { tell(d, { t: "bye" }); shut(d); }); devices = new Map(); }
      if (what === "old") send(args[1], crypto.randomUUID(), { t: "here", g: args[0], dev: "00-old", at: Date.now() / 1000 - 600, since: Date.now() / 1000 - 600, ring: true });
      if (what === "alien") send(args[1], crypto.randomUUID(), { t: "here", g: crypto.randomUUID(), dev: "00-alien", at: Date.now() / 1000, since: Date.now() / 1000, ring: true });
      stats.devices = devices.size;
      stats.live = [...devices.values()].filter((d) => d.pc?.connectionState === "connected").length;
      return { ...stats, each: [...devices.values()].map((d) => d.heard) };
    },
    async signal(from, s) {
      if (s.t === "here") { stats.here++; stats.camera = s.cam; stats.mute = s.mute; if (s.ring) stats.ring++; }
      if (s.t === "bye") { stats.bye++; phone = ""; return devices.forEach(shut); }
      if (s.g !== g || !devices.size) return;
      if (s.t === "here") {
        phone = s.dev;
        for (const d of devices.values()) if (!d.pc && d.dev < phone) await offer(d);
        return;
      }
      const d = devices.get(s.to);
      if (!d) { stats.wrong = "device " + s.to; return; }
      if (s.t === "goffer") {
        if (d.dev < s.dev) stats.wrong = "both offer";
        phone = s.dev;
        const pc = make(d, s.p);
        await pc.setRemoteDescription({ type: "offer", sdp: s.sdp });
        d.attach();
        const a = await pc.createAnswer();
        tell(d, { t: "ganswer", to: phone, p: s.p, sdp: a.sdp });
        await pc.setLocalDescription(a);
        return flush(d);
      }
      if (!d.pc || d.id !== s.p) return;
      if (s.t === "ganswer") { await d.pc.setRemoteDescription({ type: "answer", sdp: s.sdp }); return flush(d); }
      if (s.t === "gice") { const c = { candidate: s.sdp, sdpMid: s.mid, sdpMLineIndex: s.idx }; if (d.ready) await d.pc.addIceCandidate(c); else d.early.push(c); }
    }
  };
};
