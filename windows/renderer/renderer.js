const pairingView = document.getElementById('pairingView');
const streamView = document.getElementById('streamView');
const statusText = document.getElementById('statusText');
const usbBadge = document.getElementById('usbBadge');
const modeBadge = document.getElementById('modeBadge');
const fpsBadge = document.getElementById('fpsBadge');
const resBadge = document.getElementById('resBadge');
const pingBadge = document.getElementById('pingBadge');
const qrImage = document.getElementById('qrImage');
const pairCode = document.getElementById('pairCode');
const addressList = document.getElementById('addressList');
const refreshQrBtn = document.getElementById('refreshQrBtn');

const canvas = document.getElementById('screenCanvas');
const ctx = canvas.getContext('2d', { alpha: false });
const waitingFrame = document.getElementById('waitingFrame');
const deviceName = document.getElementById('deviceName');
const qualitySelect = document.getElementById('qualitySelect');
const fpsSelect = document.getElementById('fpsSelect');
const rotateBtn = document.getElementById('rotateBtn');
const screenshotBtn = document.getElementById('screenshotBtn');
const fullscreenBtn = document.getElementById('fullscreenBtn');
const disconnectBtn = document.getElementById('disconnectBtn');
const toast = document.getElementById('toast');

let rotationDeg = 0;
let isRendering = false;
let pendingBuffer = null;
let frameCount = 0;
let byteCount = 0;
let hasFirstFrame = false;
let toastTimer = null;

function showToast(text) {
  toast.textContent = text;
  toast.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toast.classList.add('hidden'), 2600);
}

function updateQrUI(data) {
  if (!data || !data.info) return;
  qrImage.src = data.qrDataUrl;
  pairCode.textContent = data.info.token;

  const lines = [];
  if (data.info.adb?.reversed) {
    lines.push(`USB-туннель: 127.0.0.1:${data.info.port}`);
  }
  for (const addr of data.info.addresses || []) {
    lines.push(`${addr.address}:${data.info.port} (${addr.name})`);
  }
  if (lines.length === 0) {
    lines.push(`127.0.0.1:${data.info.port}`);
  }
  addressList.innerHTML = lines.map((l) => `<div>${escapeHtml(l)}</div>`).join('');

  if (data.info.adb?.reversed) {
    usbBadge.textContent = 'USB-туннель активен';
    usbBadge.classList.add('badge-ok');
  } else if (data.info.adb?.devices?.length > 0) {
    usbBadge.textContent = 'USB найден (подключение...)';
    usbBadge.classList.remove('badge-ok');
  } else {
    usbBadge.textContent = 'USB: ожидание кабеля';
    usbBadge.classList.remove('badge-ok');
  }
}

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

function setConnectedUI(connected, info) {
  if (connected) {
    pairingView.classList.add('hidden');
    streamView.classList.remove('hidden');
    modeBadge.classList.remove('hidden');
    fpsBadge.classList.remove('hidden');
    resBadge.classList.remove('hidden');
    pingBadge.classList.remove('hidden');
    waitingFrame.classList.remove('hidden');
    hasFirstFrame = false;

    const modeLabel = info?.mode === 'usb' ? 'USB' : 'LAN / USB-модем';
    modeBadge.textContent = modeLabel;
    statusText.textContent = `Подключено (${modeLabel})`;
    if (info?.device) {
      deviceName.textContent = info.device;
    }
    sendCurrentConfig();
  } else {
    streamView.classList.add('hidden');
    pairingView.classList.remove('hidden');
    modeBadge.classList.add('hidden');
    fpsBadge.classList.add('hidden');
    resBadge.classList.add('hidden');
    pingBadge.classList.add('hidden');
    statusText.textContent = 'Ожидание подключения...';
    fpsBadge.textContent = '0 FPS';
    resBadge.textContent = '0×0';
    pingBadge.textContent = '— мс';
    hasFirstFrame = false;
  }
}

function sendCurrentConfig() {
  const [maxSize, quality] = qualitySelect.value.split(':').map(Number);
  const fps = Number(fpsSelect.value);
  window.phoneCast.setConfig({ maxSize, quality, fps });
}

async function renderLatestFrame() {
  if (isRendering || !pendingBuffer) return;
  isRendering = true;

  const buffer = pendingBuffer;
  pendingBuffer = null;

  try {
    const blob = new Blob([buffer], { type: 'image/jpeg' });
    const bitmap = await createImageBitmap(blob);

    const rot = ((rotationDeg % 360) + 360) % 360;
    const swap = rot === 90 || rot === 270;
    const targetW = swap ? bitmap.height : bitmap.width;
    const targetH = swap ? bitmap.width : bitmap.height;

    if (canvas.width !== targetW || canvas.height !== targetH) {
      canvas.width = targetW;
      canvas.height = targetH;
      resBadge.textContent = `${targetW}×${targetH}`;
    }

    ctx.save();
    ctx.translate(targetW / 2, targetH / 2);
    ctx.rotate((rot * Math.PI) / 180);
    ctx.drawImage(bitmap, -bitmap.width / 2, -bitmap.height / 2);
    ctx.restore();
    bitmap.close();

    if (!hasFirstFrame) {
      hasFirstFrame = true;
      waitingFrame.classList.add('hidden');
    }
    frameCount += 1;
  } catch {
    // skip corrupt frame
  } finally {
    isRendering = false;
    if (pendingBuffer) {
      requestAnimationFrame(renderLatestFrame);
    }
  }
}

setInterval(() => {
  const mbps = ((byteCount * 8) / 1_000_000).toFixed(1);
  fpsBadge.textContent = `${frameCount} FPS · ${mbps} Мбит/с`;
  frameCount = 0;
  byteCount = 0;
}, 1000);

refreshQrBtn.addEventListener('click', async () => {
  const qr = await window.phoneCast.rotateQr();
  updateQrUI(qr);
  showToast('QR-код обновлён');
});

qualitySelect.addEventListener('change', sendCurrentConfig);
fpsSelect.addEventListener('change', sendCurrentConfig);

rotateBtn.addEventListener('click', () => {
  rotationDeg = (rotationDeg + 90) % 360;
});

screenshotBtn.addEventListener('click', async () => {
  if (!hasFirstFrame) return;
  const dataUrl = canvas.toDataURL('image/png');
  const res = await window.phoneCast.saveScreenshot(dataUrl);
  if (res?.saved) {
    showToast('Скриншот сохранён');
  }
});

fullscreenBtn.addEventListener('click', () => {
  window.phoneCast.toggleFullscreen();
});

disconnectBtn.addEventListener('click', () => {
  window.phoneCast.disconnect();
});

window.phoneCast.onFullscreenChanged((isFull) => {
  fullscreenBtn.textContent = isFull ? 'Выйти из полного' : 'Полный экран';
});

window.phoneCast.onEvent((event) => {
  switch (event.type) {
    case 'qr':
      updateQrUI(event);
      break;
    case 'connected':
      setConnectedUI(true, event.device);
      break;
    case 'hello':
      if (event.device?.device) {
        deviceName.textContent = event.device.device;
      }
      if (event.device?.mode === 'usb') {
        modeBadge.textContent = 'USB';
        statusText.textContent = `Подключено по USB — ${event.device.device || 'Android'}`;
      } else {
        modeBadge.textContent = 'LAN / USB-модем';
        statusText.textContent = `Подключено — ${event.device.device || 'Android'}`;
      }
      break;
    case 'latency':
      pingBadge.textContent = `${event.ms} мс`;
      break;
    case 'frame':
      byteCount += event.bytes || event.buffer.byteLength;
      pendingBuffer = event.buffer;
      requestAnimationFrame(renderLatestFrame);
      break;
    case 'disconnected':
      setConnectedUI(false);
      showToast(event.reason || 'Устройство отключилось');
      break;
    default:
      break;
  }
});

(async () => {
  const initial = await window.phoneCast.getInitialState();
  updateQrUI(initial);
})();
