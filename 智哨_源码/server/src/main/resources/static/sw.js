/* 智哨 · 出门提醒后台 Service Worker
   目标：页面关闭、浏览器仍运行时，后台拉取到点提醒并弹系统通知。
   触发来源（多重保底）：
     1) periodicsync  —— 浏览器周期性后台同步（Chrome 支持，需权限与站点参与度）
     2) sync          —— 页面在前台时注册的后台同步
     3) message       —— 页面直接发消息触发一次检查
   拉取 /api/reminders/due，弹通知后 ack。
*/
const CACHE = 'zhishao-sw-v1';
const DUE_URL = '/api/reminders/due';

self.addEventListener('install', e => {
  self.skipWaiting();
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(['/', '/favicon.svg']).catch(() => {})));
});

self.addEventListener('activate', e => {
  e.waitUntil(self.clients.claim());
});

/* 统一检查函数：拉取待推送提醒 -> 弹通知 -> ack */
async function checkDue() {
  try {
    const clients = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    let deviceId = null;
    for (const c of clients) {
      try {
        deviceId = new URL(c.url).searchParams.get('dev')
          || (c.zhishaoDeviceId);
      } catch (_) {}
      if (deviceId) break;
    }
    // 页面全关时从 IndexedDB 取设备 id（页面注册 SW 时写入）
    if (!deviceId) deviceId = await readDeviceId();
    if (!deviceId) return;

    const res = await fetch(DUE_URL + '?deviceId=' + encodeURIComponent(deviceId), { cache: 'no-store' });
    const json = await res.json();
    if (json.code !== 0 || !Array.isArray(json.data)) return;

    let notified = 0;
    for (const r of json.data) {
      const title = '⏰ 该出门了 · 智哨提醒';
      const body = `前往 ${r.to}（从 ${r.from} 出发），最晚 ${r.leaveTime} 出门，现在该动身了！点击回到页面查看乘车方案。`;
      await self.registration.showNotification(title, {
        body, tag: 'zhishao-remind-' + r.id, icon: '/favicon.svg',
        data: { queueId: r.id, deviceId }, requireInteraction: false,
        vibrate: [200, 100, 200],
      });
      await fetch('/api/reminders/due/ack', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: r.id, deviceId }),
      }).catch(() => {});
      notified++;
    }
    return notified;
  } catch (e) {
    return 0;
  }
}

/* IndexedDB：页面注册 SW 时把 deviceId 写进来，供页面关闭后使用 */
function openDB() {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open('zhishao-sw', 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains('kv')) db.createObjectStore('kv');
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}
async function readDeviceId() {
  try {
    const db = await openDB();
    return await new Promise((resolve) => {
      const tx = db.transaction('kv', 'readonly');
      const g = tx.objectStore('kv').get('deviceId');
      g.onsuccess = () => resolve(g.result || null);
      g.onerror = () => resolve(null);
    });
  } catch (_) { return null; }
}

/* 周期后台同步（Chrome：需 'periodic-background-sync' 权限） */
self.addEventListener('periodicsync', e => {
  if (e.tag === 'zhishao-remind-poll') e.waitUntil(checkDue());
});

/* 普通后台同步：页面在前台时注册，关闭页面后仍会触发一次 */
self.addEventListener('sync', e => {
  if (e.tag === 'zhishao-remind-sync') e.waitUntil(checkDue());
});

/* 页面直接消息触发 */
self.addEventListener('message', e => {
  if (e.data && e.data.type === 'CHECK_DUE') e.waitUntil(checkDue());
});

/* 点击通知：聚焦/打开首页 */
self.addEventListener('notificationclick', e => {
  e.notification.close();
  e.waitUntil(self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(list => {
    for (const c of list) if ('focus' in c) return c.focus();
    if (self.clients.openWindow) return self.clients.openWindow('/');
  }));
});
