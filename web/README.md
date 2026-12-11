# Number Finder - web (PWA)

The same idea as the Android app, in the browser, mainly so it runs on **iPhone Safari**: type a number, take a photo of the
shelf, and every match gets a red border. All text recognition runs on the device ([Tesseract.js](https://github.com/naptha/tesseract.js),
LSTM engine, English model) - no photo ever leaves the phone. Once opened, the app works offline.

## Use
1. Open the site in Safari, type the number (usually 4 digits).
2. **TAKE PHOTO** opens the phone's real camera (full quality, `<input type=file capture>`). **GALLERY** picks an existing picture.
3. The photo is scanned in overlapping 1280 px tiles at full resolution (plus a downscaled overview); if nothing is found the
   *deep* pass (small tiles upscaled 2x, for tiny text) runs automatically, and **SEARCH DEEPER** forces it.
4. Pinch / drag / double-tap to zoom, arrows jump from match to match. Long-press the counter for the debug view
   (yellow = every line the OCR read).
5. **LIVE** (secondary) runs the OCR on rear-camera video frames. It is much lower quality than a photo and slow on phones.

Matching rules are the same as the Android app (`public/js/matcher.js` is a port of `DigitMatcher.kt`): whole number only
(6461 is not found in 64615), separators between digits ignored, OCR look-alikes O/o/D->0, I/l/|->1, S->5, B->8, Z->2, G->6
allowed (1 for 4-6 digit queries, 2 for 7-9, none for 1-3).
One deliberate difference from Android: a match closer than one text height to an *interior* tile edge is ignored (a character cut by
the edge can leave e.g. `6463` out of `26463`); the overlapping neighbour tile sees the whole text.

## Layout
```
public/            everything that is deployed (Workers static assets)
  index.html app.js style.css sw.js manifest.webmanifest icons/
  js/              matcher, tiling/merging, scan pipeline, OCR pool, viewer, live mode, i18n (English + Polish)
  vendor/tesseract worker, wasm core, eng.traineddata.gz (self-hosted; copied from node_modules by tools/vendor.mjs)
test/              node unit tests (ports of the Kotlin tests) + Playwright end-to-end tests
wrangler.jsonc     Cloudflare Workers config (static assets only)
```

## Develop
```
npm install
npm test                       # matcher + tiling unit tests (node --test)
npm run vendor                 # only needed after upgrading tesseract.js
npx wrangler dev               # local server (camera needs https or localhost)

# end-to-end OCR test on synthetic blue-label shelf photos (needs Playwright + Chromium + PIL + ffmpeg)
npm i --no-save playwright && npx playwright install chromium
python3 test/make_fixtures.py /tmp/nf-fix
node test/e2e.mjs /tmp/nf-fix            # DEEP=1 also presses SEARCH DEEPER; ONLY=mid,small filters; BASE_URL=... tests a deployed site
node test/e2e-extra.mjs /tmp/nf-fix      # EXIF orientation, zoom, offline reload, live mode with a fake camera
```

## Deploy
`npx wrangler deploy` (Workers static assets, name `number-finder`). Camera access needs HTTPS, which workers.dev provides.
When you change files under `public/`, bump `VERSION` in `public/sw.js` so installed copies refresh their offline cache.

## iPhone notes
- Add to Home Screen: Safari -> Share -> *Add to Home Screen*. It then opens full-screen like an app.
- The camera button hands over to the iOS camera, so photo quality is the stock camera's. iOS converts HEIC to JPEG for the page.
- Canvases are kept small (tiles <= 2560 px, display copy <= 4096 px) because iOS Safari limits canvas memory (~16.7 MP).
