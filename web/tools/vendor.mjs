// Copies the OCR engine (tesseract.js worker, wasm core, English model) from node_modules into public/vendor so the
// site is fully self-hosted. Run once after `npm install` (outputs are committed).
import { cpSync, mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const nm = join(root, 'node_modules');
const out = join(root, 'public', 'vendor', 'tesseract');
mkdirSync(join(out, 'lang'), { recursive: true });
mkdirSync(join(out, 'core'), { recursive: true });
cpSync(join(nm, 'tesseract.js/dist/tesseract.esm.min.js'), join(out, 'tesseract.esm.min.js'));
cpSync(join(nm, 'tesseract.js/dist/worker.min.js'), join(out, 'worker.min.js'));
// Only the LSTM cores are needed; the SIMD one is picked automatically when the browser supports it.
for (const f of ['tesseract-core-lstm.wasm.js', 'tesseract-core-simd-lstm.wasm.js'])
  cpSync(join(nm, 'tesseract.js-core', f), join(out, 'core', f));
const model = process.env.NF_MODEL || '4.0.0_best_int'; // LSTM-only, integer-quantised best model: ~3 MB gzipped
cpSync(join(nm, '@tesseract.js-data/eng', model, 'eng.traineddata.gz'), join(out, 'lang', 'eng.traineddata.gz'));
console.log('vendored, model', model);
