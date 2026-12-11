// Service worker: makes the app work offline.
//  - app shell (html/js/css/icons): network first, cache fallback (so a deploy shows up on the next visit)
//  - OCR engine files under /vendor/: cache first (big, never change without a new file name / version bump)
const VERSION = 'nf-web-1.0.0';
const SHELL = `${VERSION}-shell`;
const VENDOR = `${VERSION}-vendor`;

const SHELL_FILES = [
  './', 'index.html', 'app.js', 'style.css', 'manifest.webmanifest',
  'js/geometry.js', 'js/i18n.js', 'js/live.js', 'js/matcher.js', 'js/ocr.js', 'js/scan.js', 'js/tiling.js', 'js/viewer.js',
  'icons/icon-192.png', 'icons/icon-512.png', 'icons/icon-maskable-512.png', 'icons/apple-touch-icon.png',
];
const VENDOR_FILES = [
  'vendor/tesseract/tesseract.esm.min.js', 'vendor/tesseract/worker.min.js',
  'vendor/tesseract/core/tesseract-core-simd-lstm.wasm.js',
  'vendor/tesseract/lang/eng.traineddata.gz',
  // the non-SIMD core (very old browsers) is cached the first time it is requested
];

self.addEventListener('install', (e) => {
  e.waitUntil((async () => {
    const shell = await caches.open(SHELL);
    await shell.addAll(SHELL_FILES);
    const vendor = await caches.open(VENDOR);
    await Promise.all(VENDOR_FILES.map(async (f) => { if (!(await vendor.match(f))) await vendor.add(f); }));
    await self.skipWaiting();
  })());
});

self.addEventListener('activate', (e) => {
  e.waitUntil((async () => {
    for (const k of await caches.keys()) if (k !== SHELL && k !== VENDOR) await caches.delete(k);
    await self.clients.claim();
  })());
});

self.addEventListener('fetch', (e) => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  if (url.pathname.includes('/vendor/')) {
    e.respondWith((async () => {
      const cache = await caches.open(VENDOR);
      const hit = await cache.match(req, { ignoreSearch: true });
      if (hit) return hit;
      const res = await fetch(req);
      if (res.ok) cache.put(req, res.clone());
      return res;
    })());
    return;
  }

  e.respondWith((async () => {
    const cache = await caches.open(SHELL);
    try {
      const res = await fetch(req);
      if (res.ok) cache.put(req, res.clone());
      return res;
    } catch (err) {
      const hit = await cache.match(req, { ignoreSearch: true }) || (req.mode === 'navigate' ? await cache.match('index.html') : null);
      if (hit) return hit;
      throw err;
    }
  })());
});
