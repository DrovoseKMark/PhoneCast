const http = require('http');
const os = require('os');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { execFile } = require('child_process');
const { WebSocketServer } = require('ws');
const QRCode = require('qrcode');

const DEFAULT_PORT = 8765;

function generateToken() {
  return String(crypto.randomInt(100000, 999999));
}

function getLocalAddresses() {
  const interfaces = os.networkInterfaces();
  const usbTether = [];
  const lan = [];

  for (const [name, list] of Object.entries(interfaces)) {
    if (!list) continue;
    const lower = name.toLowerCase();
    for (const iface of list) {
      if (iface.family !== 'IPv4' || iface.internal) continue;
      const addr = iface.address;
      if (addr.startsWith('169.254.')) continue;

      const isUsbLike =
        lower.includes('usb') ||
        lower.includes('rndis') ||
        lower.includes('android') ||
        lower.includes('remote ndis') ||
        addr.startsWith('192.168.42.') ||
        addr.startsWith('192.168.225.');

      if (isUsbLike) {
        usbTether.push({ name, address: addr });
      } else {
        lan.push({ name, address: addr });
      }
    }
  }

  return [...usbTether, ...lan];
}

function findAdbBinary() {
  const candidates = [];
  if (process.env.LOCALAPPDATA) {
    candidates.push(
      path.join(
        process.env.LOCALAPPDATA,
        'Microsoft',
        'WinGet',
        'Packages',
        'Google.PlatformTools_Microsoft.Winget.Source_8wekyb3d8bbwe',
        'platform-tools',
        'adb.exe'
      ),
      path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk', 'platform-tools', 'adb.exe')
    );
  }
  candidates.push('adb');

  for (const c of candidates) {
    if (c === 'adb') return c;
    try {
      if (fs.existsSync(c)) return c;
    } catch {
      // ignore
    }
  }
  return 'adb';
}

function runAdb(adbBin, args) {
  return new Promise((resolve) => {
    execFile(adbBin, args, { timeout: 4000, windowsHide: true }, (err, stdout, stderr) => {
      resolve({ ok: !err, stdout: stdout || '', stderr: stderr || '', err });
    });
  });
}

class PhoneCastServer {
  constructor(options = {}) {
    this.port = options.port || DEFAULT_PORT;
    this.token = generateToken();
    this.adbBin = findAdbBinary();
    this.onEvent = options.onEvent || (() => {});
    this.server = null;
    this.wss = null;
    this.activeSocket = null;
    this.activeDevice = null;
    this.usbStatus = { available: false, devices: [], reversed: false };
    this.adbTimer = null;
    this.pingTimer = null;
  }

  getConnectionInfo() {
    const addrs = getLocalAddresses();
    const hosts = [];
    if (this.usbStatus.reversed) {
      hosts.push('127.0.0.1');
    }
    for (const item of addrs) {
      if (!hosts.includes(item.address)) {
        hosts.push(item.address);
      }
    }
    if (!hosts.includes('127.0.0.1')) {
      hosts.push('127.0.0.1');
    }

    return {
      v: 1,
      port: this.port,
      token: this.token,
      hosts,
      usb: this.usbStatus.reversed,
      hostname: os.hostname(),
      addresses: addrs,
      adb: this.usbStatus,
    };
  }

  async getQrDataUrl() {
    const info = this.getConnectionInfo();
    const payload = JSON.stringify({
      v: info.v,
      port: info.port,
      token: info.token,
      hosts: info.hosts,
      usb: info.usb,
    });
    const qrDataUrl = await QRCode.toDataURL(payload, {
      width: 320,
      margin: 2,
      color: {
        dark: '#0B1020',
        light: '#FFFFFF',
      },
      errorCorrectionLevel: 'M',
    });
    return { info, payload, qrDataUrl };
  }

  async rotateToken() {
    this.token = generateToken();
    if (this.activeSocket) {
      this.disconnectClient('Сгенерирован новый QR-код');
    }
    const qr = await this.getQrDataUrl();
    this.onEvent({ type: 'qr', ...qr });
    return qr;
  }

  sendConfig(config) {
    if (this.activeSocket && this.activeSocket.readyState === 1) {
      this.activeSocket.send(JSON.stringify({ type: 'config', ...config }));
    }
  }

  disconnectClient(reason = 'Отключено пользователем') {
    if (this.activeSocket) {
      try {
        if (this.activeSocket.readyState === 1) {
          this.activeSocket.send(JSON.stringify({ type: 'stop', reason }));
        }
        this.activeSocket.close(1000, reason);
      } catch {
        // ignore
      }
      this.activeSocket = null;
      this.activeDevice = null;
      this.onEvent({ type: 'disconnected', reason });
    }
  }

  async checkAdb() {
    const res = await runAdb(this.adbBin, ['devices']);
    if (!res.ok) {
      const changed = this.usbStatus.available || this.usbStatus.reversed || this.usbStatus.devices.length > 0;
      this.usbStatus = { available: false, devices: [], reversed: false };
      if (changed) {
        const qr = await this.getQrDataUrl();
        this.onEvent({ type: 'qr', ...qr });
      }
      return;
    }

    const lines = res.stdout
      .split(/\r?\n/)
      .slice(1)
      .map((l) => l.trim())
      .filter(Boolean);

    const devices = [];
    for (const line of lines) {
      const [serial, state] = line.split(/\s+/);
      if (serial && state === 'device') {
        devices.push(serial);
      }
    }

    let reversed = false;
    if (devices.length > 0) {
      const revRes = await runAdb(this.adbBin, [
        '-s',
        devices[0],
        'reverse',
        `tcp:${this.port}`,
        `tcp:${this.port}`,
      ]);
      reversed = revRes.ok;
    }

    const prevKey = JSON.stringify(this.usbStatus);
    this.usbStatus = { available: true, devices, reversed };
    if (JSON.stringify(this.usbStatus) !== prevKey) {
      const qr = await this.getQrDataUrl();
      this.onEvent({ type: 'qr', ...qr });
    }
  }

  async start() {
    this.server = http.createServer((req, res) => {
      const parsed = new URL(req.url, `http://127.0.0.1:${this.port}`);
      if (parsed.pathname === '/ping') {
        const token = parsed.searchParams.get('token');
        if (token !== this.token) {
          res.writeHead(401, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: false, error: 'invalid_token' }));
          return;
        }
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            ok: true,
            app: 'PhoneCast',
            name: os.hostname(),
            usb: this.usbStatus.reversed,
          })
        );
        return;
      }

      res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('PhoneCast server is running.\n');
    });

    this.wss = new WebSocketServer({
      server: this.server,
      path: '/ws',
      maxPayload: 20 * 1024 * 1024,
    });

    this.wss.on('connection', (ws, req) => {
      const parsed = new URL(req.url, `http://127.0.0.1:${this.port}`);
      const token = parsed.searchParams.get('token');
      const mode = parsed.searchParams.get('mode') || 'lan';

      if (token !== this.token) {
        ws.close(4001, 'Invalid pairing token');
        return;
      }

      if (this.activeSocket && this.activeSocket !== ws) {
        try {
          this.activeSocket.close(1000, 'Replaced by new device');
        } catch {
          // ignore
        }
      }

      this.activeSocket = ws;
      this.activeDevice = { mode, remoteAddress: req.socket.remoteAddress || '' };
      this.onEvent({ type: 'connected', device: this.activeDevice });

      ws.on('message', (data, isBinary) => {
        if (isBinary) {
          this.onEvent({ type: 'frame', data });
          return;
        }
        try {
          const msg = JSON.parse(data.toString('utf8'));
          if (msg.type === 'hello') {
            this.activeDevice = { ...this.activeDevice, ...msg };
            this.onEvent({ type: 'hello', device: this.activeDevice });
          } else if (msg.type === 'pong' && typeof msg.t === 'number') {
            const latency = Math.max(0, Math.round(Date.now() - msg.t));
            this.onEvent({ type: 'latency', ms: latency });
          } else if (msg.type === 'rotation') {
            this.onEvent({ type: 'rotation', width: msg.width, height: msg.height });
          }
        } catch {
          // ignore malformed control frame
        }
      });

      ws.on('close', () => {
        if (this.activeSocket === ws) {
          this.activeSocket = null;
          this.activeDevice = null;
          this.onEvent({ type: 'disconnected', reason: 'Устройство отключилось' });
        }
      });

      ws.on('error', () => {
        if (this.activeSocket === ws) {
          this.activeSocket = null;
          this.activeDevice = null;
          this.onEvent({ type: 'disconnected', reason: 'Ошибка соединения' });
        }
      });
    });

    await new Promise((resolve, reject) => {
      this.server.once('error', reject);
      this.server.listen(this.port, '0.0.0.0', () => resolve());
    });

    await this.checkAdb();
    this.adbTimer = setInterval(() => {
      this.checkAdb().catch(() => {});
    }, 3000);

    this.pingTimer = setInterval(() => {
      if (this.activeSocket && this.activeSocket.readyState === 1) {
        this.activeSocket.send(JSON.stringify({ type: 'ping', t: Date.now() }));
      }
    }, 2000);

    const qr = await this.getQrDataUrl();
    this.onEvent({ type: 'qr', ...qr });
    return qr;
  }

  stop() {
    if (this.adbTimer) clearInterval(this.adbTimer);
    if (this.pingTimer) clearInterval(this.pingTimer);
    this.disconnectClient('Сервер остановлен');
    if (this.wss) this.wss.close();
    if (this.server) this.server.close();
  }
}

module.exports = { PhoneCastServer, DEFAULT_PORT };
