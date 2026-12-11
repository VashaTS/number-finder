import { t } from './js/i18n.js';
import { OcrEngine } from './js/ocr.js';
import { loadPhoto, makeDisplayBlob, ScanSession } from './js/scan.js';
import { StagePlan } from './js/tiling.js';
import { normalizeQuery } from './js/matcher.js';
import { PhotoViewer } from './js/viewer.js';
import { LiveMode } from './js/live.js';

const $ = (id) => document.getElementById(id);
const el = {
  query: $('query'), clear: $('clear'), viewer: $('viewer'), live: $('live'), video: $('video'), liveSvg: $('liveSvg'),
  empty: $('empty'), hint: $('hint'), busy: $('busy'), barFill: $('barFill'), busyText: $('busyText'), cancel: $('cancel'),
  nav: $('nav'), prev: $('prev'), next: $('next'), count: $('count'), note: $('note'),
  shoot: $('shoot'), shootMain: $('shootMain'), shootSub: $('shootSub'), gallery: $('gallery'), deeper: $('deeper'), liveBtn: $('liveBtn'),
  fileCamera: $('fileCamera'), fileGallery: $('fileGallery'), toast: $('toast'),
};

document.documentElement.lang = t('app_name') === 'Znajdź numer' ? 'pl' : 'en';
document.title = t('app_name');
el.query.placeholder = t('search_hint');
el.hint.textContent = t('hint_type');
el.shootMain.textContent = t('take_photo');
el.shootSub.textContent = t('take_photo_sub');
el.gallery.textContent = t('gallery');
el.deeper.textContent = t('deeper');
el.liveBtn.textContent = t('live');
el.cancel.textContent = t('cancel');
el.prev.setAttribute('aria-label', t('prev'));
el.next.setAttribute('aria-label', t('next'));

const engine = new OcrEngine();
const viewer = new PhotoViewer(el.viewer);

const S = {
  photo: null, display: null, session: null,
  scanning: false, cancel: false, scanId: 0,
  matches: [], idx: -1,
  debug: false, liveMode: null, liveOn: false,
  scanError: false,
};
window.__nf = S; // handy for debugging / tests

const getQuery = () => normalizeQuery(el.query.value);

// ---------- small helpers ----------
let toastTimer = 0;
function toast(msg, ms = 3500) {
  el.toast.textContent = msg; el.toast.hidden = false;
  clearTimeout(toastTimer); toastTimer = setTimeout(() => { el.toast.hidden = true; }, ms);
}

function setBusy(text, fraction) {
  el.busy.hidden = text == null;
  if (text != null) { el.busyText.textContent = text; el.barFill.style.width = `${Math.round((fraction || 0) * 100)}%`; }
}

function refresh() {
  const q = getQuery();
  el.clear.hidden = !el.query.value;
  let matches = [];
  let lines = null;
  if (S.session) {
    const merged = S.session.merged(q, S.debug);
    matches = q ? merged.matches : [];
    if (S.debug) lines = merged.lines;
  }
  // keep the order stable for next/prev: top-to-bottom, left-to-right
  matches = matches.slice().sort((a, b) => (a.box.tl.y - b.box.tl.y) || (a.box.tl.x - b.box.tl.x));
  S.matches = matches;
  if (S.idx >= matches.length) S.idx = matches.length - 1;
  if (S.photo) viewer.setOverlay(matches, lines);
  el.nav.hidden = !(S.photo && matches.length > 0) || S.liveOn;

  const photoMode = !!S.photo && !S.liveOn;
  el.count.classList.toggle('found', matches.length > 0 && photoMode);
  if (S.liveOn) { /* live handler sets the text */ }
  else if (!S.photo) el.count.textContent = '';
  else if (!q) el.count.textContent = t('type_first');
  else if (matches.length) el.count.textContent = t('count_found_photo', { n: matches.length });
  else if (S.scanning) el.count.textContent = t('count_none');
  else el.count.textContent = S.session && S.session.remaining().length ? t('count_none_photo') : t('count_none_done');
  el.deeper.disabled = !S.session || S.scanning || S.liveOn || S.session.remaining().length === 0;
}

// ---------- photo scan ----------
async function startScan(forceDeeper) {
  const session = S.session;
  if (!session || S.scanning) return;
  const q = getQuery();
  let specs;
  if (forceDeeper) specs = session.remaining();
  else if (!q) specs = StagePlan.fresh(session.photo.width, session.photo.height).filter((s) => !session.stagesDone.has(s.stage));
  else specs = session.remaining();
  if (!specs.length) { refresh(); return; }

  const id = ++S.scanId;
  S.scanning = true; S.cancel = false; S.scanError = false;
  setBusy(t('loading_engine'), 0);
  refresh();
  try {
    await engine.init();
    await session.run(specs, {
      getQuery,
      stopWhenFound: !forceDeeper,
      cancelled: () => S.cancel || id !== S.scanId,
      onProgress: (stage, done, total) => setBusy(t(`scan_stage_${stage}`, { i: Math.min(done + 1, total), n: total }), done / total),
      onUpdate: () => { if (id === S.scanId) refresh(); },
    });
  } catch (e) {
    console.error(e);
    if (id === S.scanId) toast(t('scan_failed'));
  } finally {
    if (id === S.scanId) {
      S.scanning = false;
      setBusy(null);
      refresh();
    }
  }
}

function maybeContinue() {
  if (S.session && !S.scanning && !S.liveOn && getQuery() && S.matches.length === 0 && S.session.remaining().length) startScan(false);
}

async function handleFile(file) {
  if (!file) return;
  stopLive();
  S.scanId++; S.scanning = false; S.cancel = true;
  setBusy(t('preparing'), 0.02);
  try {
    const photo = await loadPhoto(file);
    const disp = await makeDisplayBlob(photo);
    if (S.display) URL.revokeObjectURL(S.display.url);
    if (S.photo) S.photo.close();
    S.photo = photo;
    S.display = { url: URL.createObjectURL(disp.blob) };
    el.empty.hidden = true; el.live.hidden = true; el.viewer.hidden = false;
    await viewer.setPhoto(S.display.url, photo.width, photo.height);
    S.session = new ScanSession(photo, engine);
    S.idx = -1;
    el.note.textContent = t('photo_note', { mp: ((photo.width * photo.height) / 1e6).toFixed(1) });
    refresh();
    startScan(false);
  } catch (e) {
    console.error(e);
    setBusy(null);
    toast(t('import_failed'));
  }
}

function gotoMatch(delta) {
  if (!S.matches.length) return;
  S.idx = (S.idx + delta + S.matches.length) % S.matches.length;
  if (S.idx < 0) S.idx = 0;
  viewer.zoomToBox(S.matches[S.idx].box);
}

// ---------- live mode ----------
function stopLive() {
  if (!S.liveOn) return;
  S.liveMode?.stop();
  S.liveOn = false;
  el.live.hidden = true;
  el.liveBtn.classList.remove('on');
  el.liveBtn.textContent = t('live');
  if (S.photo) el.viewer.hidden = false; else el.empty.hidden = false;
  el.note.textContent = S.photo ? t('photo_note', { mp: ((S.photo.width * S.photo.height) / 1e6).toFixed(1) }) : '';
  refresh();
}

async function startLive() {
  if (S.scanning) { S.cancel = true; S.scanId++; S.scanning = false; setBusy(null); }
  setBusy(t('loading_engine'), 0);
  try { await engine.init(); } catch (e) { setBusy(null); toast(t('scan_failed')); return; }
  setBusy(null);
  S.liveMode = new LiveMode({
    video: el.video, svg: el.liveSvg, engine, getQuery,
    onError: () => toast(t('camera_error'), 6000),
    onResult: (n, ms) => {
      const q = getQuery();
      el.count.textContent = !q ? t('type_first') : n ? t('count_found', { n }) : t('count_none');
      el.count.classList.toggle('found', n > 0);
      el.note.textContent = `${ms} ms/frame`;
    },
  });
  el.empty.hidden = true; el.viewer.hidden = true; el.live.hidden = false; el.nav.hidden = true;
  const ok = await S.liveMode.start();
  if (!ok) { el.live.hidden = true; if (S.photo) el.viewer.hidden = false; else el.empty.hidden = false; return; }
  S.liveOn = true;
  el.liveBtn.classList.add('on');
  el.liveBtn.textContent = t('live_stop');
  toast(t('live_note'), 5000);
  refresh();
}

// ---------- wiring ----------
el.query.value = (localStorage.getItem('nf.query') || '');
let debounce = 0;
el.query.addEventListener('input', () => {
  const clean = normalizeQuery(el.query.value);
  if (clean !== el.query.value) el.query.value = clean;
  localStorage.setItem('nf.query', clean);
  refresh();
  clearTimeout(debounce);
  debounce = setTimeout(maybeContinue, 900);
});
el.query.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') { e.preventDefault(); el.query.blur(); clearTimeout(debounce); maybeContinue(); }
});
el.clear.addEventListener('click', () => { el.query.value = ''; localStorage.removeItem('nf.query'); refresh(); el.query.focus(); });

el.shoot.addEventListener('click', () => { stopLive(); el.fileCamera.click(); });
el.gallery.addEventListener('click', () => { stopLive(); el.fileGallery.click(); });
for (const input of [el.fileCamera, el.fileGallery]) {
  input.addEventListener('change', () => { const f = input.files && input.files[0]; input.value = ''; handleFile(f); });
}
el.deeper.addEventListener('click', () => startScan(true));
el.cancel.addEventListener('click', () => { S.cancel = true; });
el.prev.addEventListener('click', () => gotoMatch(-1));
el.next.addEventListener('click', () => gotoMatch(1));
el.liveBtn.addEventListener('click', () => (S.liveOn ? stopLive() : startLive()));
if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) el.liveBtn.hidden = true;

// long-press the counter: debug view (yellow = every recognised line)
let pressTimer = 0;
el.count.addEventListener('pointerdown', () => {
  pressTimer = setTimeout(() => { S.debug = !S.debug; toast(t(S.debug ? 'debug_on' : 'debug_off'), 4000); refresh(); }, 700);
});
for (const ev of ['pointerup', 'pointerleave', 'pointercancel']) el.count.addEventListener(ev, () => clearTimeout(pressTimer));

refresh();

// warm the OCR engine in the background so the first scan starts quickly
const idle = window.requestIdleCallback || ((f) => setTimeout(f, 1500));
idle(() => { engine.init().catch(() => {}); });

// ---------- offline / PWA ----------
if ('serviceWorker' in navigator) {
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('sw.js').then((reg) => {
      reg.addEventListener('updatefound', () => {
        const w = reg.installing;
        w && w.addEventListener('statechange', () => {
          if (w.state === 'installed') toast(navigator.serviceWorker.controller ? t('update_ready') : t('offline_ready'), 4000);
        });
      });
    }).catch((e) => console.warn('sw', e));
  });
}
