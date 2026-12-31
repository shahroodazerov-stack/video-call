// A UDP path between two peers with a speed limit, delay, loss and a finite queue. Sizes count the IP and UDP headers.
'use strict';
const dgram = require('dgram');

const HEADERS = 28;

class Direction {
  constructor(link, seed) {
    this.link = link;
    this.freeAt = 0;
    this.stats = { packets: 0, bytes: 0, dropped: 0, offered: 0 };
    this.state = seed >>> 0;
  }

  random() {
    this.state = (Math.imul(this.state, 1664525) + 1013904223) >>> 0;
    return this.state / 2 ** 32;
  }

  pass(size, deliver) {
    const { kbps, delayMs, loss, queueMs, jitterMs = 0 } = this.link;
    const now = performance.now();
    const bytes = size + HEADERS;
    this.stats.offered += bytes;
    const start = Math.max(now, this.freeAt);
    if (this.link.down || start - now > queueMs || this.random() < loss) {
      this.stats.dropped++;
      return;
    }
    this.freeAt = start + (kbps ? (bytes * 8) / kbps : 0);
    this.stats.packets++;
    this.stats.bytes += bytes;
    // A radio delays packets by different times but keeps their order.
    this.arrivesAt = Math.max(this.arrivesAt ?? 0, this.freeAt + delayMs + this.random() * jitterMs);
    setTimeout(deliver, this.arrivesAt - now);
  }
}

/** Each peer is told only the port that stands for the other one. */
class Shaper {
  static async create(host, up, down) {
    const s = new Shaper();
    s.a = { address: null, socket: dgram.createSocket('udp4') };
    s.b = { address: null, socket: dgram.createSocket('udp4') };
    s.up = new Direction(up, 7);
    s.down = new Direction(down, 11);
    for (const end of [s.a, s.b]) await new Promise((r) => end.socket.bind(0, host, r));
    // `a.socket` is where A sends; what arrives leaves from `b.socket`, which B knows as A.
    s.a.socket.on('message', (m, from) => s.forward(s.a, s.b, s.up, m, from));
    s.b.socket.on('message', (m, from) => s.forward(s.b, s.a, s.down, m, from));
    return s;
  }

  forward(from, to, direction, message, address) {
    from.address = address;
    if (!to.address) return;
    direction.pass(message.length, () => {
      try {
        to.socket.send(message, to.address.port, to.address.address);
      } catch (e) {
        if (e.code !== 'ERR_SOCKET_DGRAM_NOT_RUNNING') throw e;
      }
    });
  }

  close() {
    this.a.socket.close();
    this.b.socket.close();
  }
}

/** A port that stands for the server at [host]:[port], for one connection of a phone whose link is [up] and [down]. */
async function relayTo(host, port, up, down) {
  const [near, far] = [dgram.createSocket('udp4'), dgram.createSocket('udp4')];
  for (const socket of [near, far]) await new Promise((r) => socket.bind(0, host, r));
  let phone = null;
  let open = true;
  near.on('message', (m, from) => {
    phone = from;
    up.pass(m.length, () => open && far.send(m, port, host));
  });
  far.on('message', (m) => down.pass(m.length, () => open && phone && near.send(m, phone.port, phone.address)));
  return {
    port: near.address().port,
    close() {
      open = false;
      near.close();
      far.close();
    },
  };
}

module.exports = { Direction, Shaper, relayTo };
