const { app, BrowserWindow, ipcMain, dialog } = require('electron');
const path = require('path');
const fs = require('fs');
const { PhoneCastServer } = require('./server');

let mainWindow = null;
let castServer = null;
let latestQr = null;

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1180,
    height: 780,
    minWidth: 820,
    minHeight: 560,
    backgroundColor: '#090D16',
    title: 'PhoneCast',
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  mainWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'));

  mainWindow.on('enter-full-screen', () => {
    mainWindow?.webContents.send('fullscreen-changed', true);
  });
  mainWindow.on('leave-full-screen', () => {
    mainWindow?.webContents.send('fullscreen-changed', false);
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

async function startServer() {
  castServer = new PhoneCastServer({
    port: 8765,
    onEvent: (event) => {
      if (event.type === 'qr') {
        latestQr = {
          info: event.info,
          payload: event.payload,
          qrDataUrl: event.qrDataUrl,
        };
      }
      if (!mainWindow || mainWindow.isDestroyed()) return;
      if (event.type === 'frame') {
        const buffer = Buffer.isBuffer(event.data) ? event.data : Buffer.from(event.data);
        mainWindow.webContents.send('server-event', {
          type: 'frame',
          bytes: buffer.length,
          buffer: new Uint8Array(buffer),
        });
      } else {
        mainWindow.webContents.send('server-event', event);
      }
    },
  });

  try {
    latestQr = await castServer.start();
  } catch (err) {
    dialog.showErrorBox(
      'Ошибка запуска сервера',
      `Не удалось запустить PhoneCast на порту 8765:\n${err.message}`
    );
  }
}

ipcMain.handle('get-initial-state', async () => {
  if (!latestQr && castServer) {
    latestQr = await castServer.getQrDataUrl();
  }
  return latestQr;
});

ipcMain.handle('rotate-qr', async () => {
  if (!castServer) return null;
  return castServer.rotateToken();
});

ipcMain.handle('disconnect', async () => {
  castServer?.disconnectClient('Отключено с ноутбука');
  return true;
});

ipcMain.handle('set-config', async (_event, config) => {
  castServer?.sendConfig(config);
  return true;
});

ipcMain.handle('save-screenshot', async (_event, dataUrl) => {
  if (!dataUrl || typeof dataUrl !== 'string') return { saved: false };
  const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
  const { canceled, filePath } = await dialog.showSaveDialog(mainWindow, {
    title: 'Сохранить скриншот',
    defaultPath: `PhoneCast-${stamp}.png`,
    filters: [{ name: 'PNG Image', extensions: ['png'] }],
  });
  if (canceled || !filePath) return { saved: false };
  const base64 = dataUrl.replace(/^data:image\/png;base64,/, '');
  fs.writeFileSync(filePath, Buffer.from(base64, 'base64'));
  return { saved: true, filePath };
});

ipcMain.handle('toggle-fullscreen', () => {
  if (!mainWindow) return false;
  const next = !mainWindow.isFullScreen();
  mainWindow.setFullScreen(next);
  return next;
});

app.whenReady().then(async () => {
  await startServer();
  createWindow();
  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

app.on('window-all-closed', () => {
  castServer?.stop();
  if (process.platform !== 'darwin') app.quit();
});
