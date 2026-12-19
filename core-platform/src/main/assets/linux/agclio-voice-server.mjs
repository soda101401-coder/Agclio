#!/usr/bin/env node
/**
 * Agclio local offline STT & TTS server.
 * Exposes OpenAI-compatible /v1/audio/transcriptions (SenseVoice int8)
 * and /v1/audio/speech (Kokoro Multi-Lang v1.1 int8, 24kHz PCM16 / WAV).
 * Reuses sherpa-onnx-node installed by DSH when available, or a standalone install under
 * /root/.agclio/voice/node_modules/sherpa-onnx-node.
 */
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { createRequire } from 'node:module';

const PORT = Number(process.env.AGCLIO_VOICE_PORT || 18765);
const HOST = '127.0.0.1';
const VOICE_DIR = process.env.AGCLIO_VOICE_DIR || '/root/.agclio/voice';

const STT_MODEL_ID = 'sensevoice-small-int8';
const STT_MODEL_DIR = path.join(VOICE_DIR, 'models', STT_MODEL_ID);
const STT_MODEL_FILE = path.join(STT_MODEL_DIR, 'model.int8.onnx');
const STT_TOKENS_FILE = path.join(STT_MODEL_DIR, 'tokens.txt');

const TTS_MODEL_ID = 'kokoro-int8-multi-lang-v1_1';
const TTS_MODEL_DIR = path.join(VOICE_DIR, 'models', TTS_MODEL_ID);
const TTS_MODEL_FILE = path.join(TTS_MODEL_DIR, 'model.int8.onnx');
const TTS_VOICES_FILE = path.join(TTS_MODEL_DIR, 'voices.bin');
const TTS_TOKENS_FILE = path.join(TTS_MODEL_DIR, 'tokens.txt');
const TTS_DATA_DIR = path.join(TTS_MODEL_DIR, 'espeak-ng-data');
const TTS_DICT_DIR = path.join(TTS_MODEL_DIR, 'dict');
const TTS_LEXICON_EN = path.join(TTS_MODEL_DIR, 'lexicon-us-en.txt');
const TTS_LEXICON_ZH = path.join(TTS_MODEL_DIR, 'lexicon-zh.txt');

const MAX_BODY_BYTES = 16 * 1024 * 1024;
const TARGET_TTS_SAMPLE_RATE = 24000;

function hasSttModelInstalled() {
  try {
    return (
      fs.existsSync(STT_MODEL_FILE) &&
      fs.statSync(STT_MODEL_FILE).size > 1_000_000 &&
      fs.existsSync(STT_TOKENS_FILE) &&
      fs.statSync(STT_TOKENS_FILE).size > 0
    );
  } catch {
    return false;
  }
}

function hasTtsModelInstalled() {
  try {
    return (
      fs.existsSync(TTS_MODEL_FILE) &&
      fs.statSync(TTS_MODEL_FILE).size > 10_000_000 &&
      fs.existsSync(TTS_VOICES_FILE) &&
      fs.statSync(TTS_VOICES_FILE).size > 0 &&
      fs.existsSync(TTS_TOKENS_FILE) &&
      fs.statSync(TTS_TOKENS_FILE).size > 0 &&
      fs.existsSync(TTS_DATA_DIR)
    );
  } catch {
    return false;
  }
}

function findSherpaPath() {
  const candidates = [
    path.join(VOICE_DIR, 'node_modules', 'sherpa-onnx-node'),
  ];
  const nodeRoot = '/opt/agclio/kernel-tools/node';
  try {
    if (fs.existsSync(nodeRoot)) {
      for (const ver of fs.readdirSync(nodeRoot)) {
        candidates.push(
          path.join(nodeRoot, ver, 'lib', 'node_modules', '@deepseek-ai', 'dsh', 'node_modules', 'sherpa-onnx-node')
        );
      }
    }
  } catch { /* ignore */ }
  for (const c of candidates) {
    if (fs.existsSync(path.join(c, 'package.json'))) return c;
  }
  return null;
}

function loadSherpa() {
  const req = createRequire(import.meta.url);
  const found = findSherpaPath();
  if (found) return { mod: req(found), enginePath: found, reusedDsh: found.includes('@deepseek-ai/dsh') };
  return { mod: req('sherpa-onnx-node'), enginePath: 'sherpa-onnx-node', reusedDsh: false };
}

if (process.argv.includes('--check')) {
  const enginePath = findSherpaPath();
  const hasSttModel = hasSttModelInstalled();
  const hasTtsModel = hasTtsModelInstalled();
  console.log(JSON.stringify({
    hasEngine: Boolean(enginePath),
    enginePath: enginePath || '',
    reusedDsh: Boolean(enginePath && enginePath.includes('@deepseek-ai/dsh')),
    hasModel: hasSttModel,
    hasSttModel,
    hasTtsModel,
    modelDir: STT_MODEL_DIR,
    ttsModelDir: TTS_MODEL_DIR,
    port: PORT,
  }));
  process.exit(0);
}

function parseWav(buf) {
  if (buf.length < 44 || buf.toString('ascii', 0, 4) !== 'RIFF' || buf.toString('ascii', 8, 12) !== 'WAVE') {
    throw new Error('Invalid WAV header');
  }
  let offset = 12;
  let sampleRate = 16000;
  let numChannels = 1;
  let bitsPerSample = 16;
  let dataStart = -1;
  let dataSize = 0;
  while (offset + 8 <= buf.length) {
    const id = buf.toString('ascii', offset, offset + 4);
    const size = buf.readUInt32LE(offset + 4);
    const body = offset + 8;
    if (id === 'fmt ' && size >= 16 && body + 16 <= buf.length) {
      numChannels = buf.readUInt16LE(body + 2);
      sampleRate = buf.readUInt32LE(body + 4);
      bitsPerSample = buf.readUInt16LE(body + 14);
    } else if (id === 'data') {
      dataStart = body;
      dataSize = Math.min(size, buf.length - body);
      break;
    }
    offset = body + size + (size & 1);
  }
  if (dataStart < 0 || bitsPerSample !== 16) {
    throw new Error(`Unsupported WAV format (bits=${bitsPerSample})`);
  }
  const stride = Math.max(1, numChannels) * 2;
  const count = Math.floor(dataSize / stride);
  const samples = new Float32Array(count);
  for (let i = 0; i < count; i++) {
    samples[i] = buf.readInt16LE(dataStart + i * stride) / 32768.0;
  }
  return { sampleRate, samples };
}

function extractMultipartFile(body, contentType) {
  const m = /boundary=(?:"([^"]+)"|([^;\s]+))/i.exec(contentType || '');
  if (!m) return { file: body, language: '' };
  const boundary = Buffer.from('--' + (m[1] || m[2]));
  const sep = Buffer.from('\r\n\r\n');
  let pos = body.indexOf(boundary);
  let file = null;
  let language = '';
  while (pos >= 0) {
    const partStart = pos + boundary.length;
    if (body[partStart] === 45 && body[partStart + 1] === 45) break; // '--'
    const headerStart = (body[partStart] === 13 && body[partStart + 1] === 10) ? partStart + 2 : partStart;
    const headerEnd = body.indexOf(sep, headerStart);
    if (headerEnd < 0) break;
    const headers = body.subarray(headerStart, headerEnd).toString('utf8');
    const nextPos = body.indexOf(boundary, headerEnd + 4);
    if (nextPos < 0) break;
    let contentEnd = nextPos;
    if (body[contentEnd - 2] === 13 && body[contentEnd - 1] === 10) contentEnd -= 2;
    const content = body.subarray(headerEnd + 4, contentEnd);
    const nameMatch = /name="([^"]+)"/i.exec(headers);
    const name = nameMatch ? nameMatch[1] : '';
    if (name === 'file') file = content;
    else if (name === 'language') language = content.toString('utf8').trim();
    pos = nextPos;
  }
  return { file, language };
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (c) => {
      total += c.length;
      if (total > MAX_BODY_BYTES) {
        reject(new Error('Audio payload too large'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks, total)));
    req.on('error', reject);
  });
}

function sendJson(res, status, payload) {
  const raw = JSON.stringify(payload);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(raw),
  });
  res.end(raw);
}

function resampleLinear(samples, srcRate, dstRate) {
  if (!samples || samples.length === 0 || srcRate === dstRate || srcRate <= 0) {
    return samples;
  }
  const ratio = srcRate / dstRate;
  const outLength = Math.max(1, Math.round(samples.length / ratio));
  const out = new Float32Array(outLength);
  for (let i = 0; i < outLength; i++) {
    const srcPos = i * ratio;
    const idx = Math.floor(srcPos);
    const frac = srcPos - idx;
    const s0 = idx < samples.length ? samples[idx] : 0;
    const s1 = idx + 1 < samples.length ? samples[idx + 1] : s0;
    out[i] = s0 + (s1 - s0) * frac;
  }
  return out;
}

function floatToPcm16Buffer(samples) {
  const len = samples ? samples.length : 0;
  const buf = Buffer.allocUnsafe(len * 2);
  for (let i = 0; i < len; i++) {
    const raw = samples[i];
    const safe = Number.isFinite(raw) ? Math.max(-1, Math.min(1, raw)) : 0;
    buf.writeInt16LE(Math.round(safe * 32767), i * 2);
  }
  return buf;
}

function encodeWavFromPcm16(pcmBuf, sampleRate) {
  const header = Buffer.alloc(44);
  header.write('RIFF', 0, 'ascii');
  header.writeUInt32LE(36 + pcmBuf.length, 4);
  header.write('WAVE', 8, 'ascii');
  header.write('fmt ', 12, 'ascii');
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20); // PCM
  header.writeUInt16LE(1, 22); // mono
  header.writeUInt32LE(sampleRate, 24);
  header.writeUInt32LE(sampleRate * 2, 28);
  header.writeUInt16LE(2, 32);
  header.writeUInt16LE(16, 34);
  header.write('data', 36, 'ascii');
  header.writeUInt32LE(pcmBuf.length, 40);
  return Buffer.concat([header, pcmBuf]);
}

const KOKORO_NAMED_SPEAKER_IDS = {
  // Kokoro v1.1 English speakers (0..2)
  af_maple: 0,
  af_sol: 1,
  bf_vale: 2,
  // Kokoro v1.1 Chinese female speakers (3..57) matching LOCAL_TTS_VOICES
  zf_xiaobei: 45,
  zf_xiaoni: 46,
  zf_xiaoxiao: 50,
  zf_xiaoyi: 51,
  // Kokoro v1.1 Chinese male speakers (58..102) matching LOCAL_TTS_VOICES
  zm_yunjian: 90,
  zm_yunxi: 91,
  zm_yunxia: 92,
  zm_yunyang: 95,
};

function resolveKokoroSpeakerId(voice, text, numSpeakers) {
  const maxSid = Math.max(0, (numSpeakers || 103) - 1);
  const v = String(voice || '').trim().toLowerCase();
  const numericMatch = /^(?:sid:)?(\d+)$/.exec(v);
  if (numericMatch) {
    return Math.max(0, Math.min(maxSid, Number(numericMatch[1])));
  }
  if (Object.prototype.hasOwnProperty.call(KOKORO_NAMED_SPEAKER_IDS, v)) {
    return Math.max(0, Math.min(maxSid, KOKORO_NAMED_SPEAKER_IDS[v]));
  }
  const hasCjk = /[\u4e00-\u9fff]/.test(text);
  let sid;
  if (hasCjk) {
    switch (v) {
      case 'cedar':
      case 'verse':
      case 'ash':
      case 'echo':
      case 'onyx':
        sid = 90; // Chinese male
        break;
      case 'sage':
      case 'ballad':
        sid = 45; // Chinese female (soft)
        break;
      default:
        sid = 50; // Chinese female (clear)
        break;
    }
  } else {
    switch (v) {
      case 'cedar':
      case 'verse':
      case 'ash':
      case 'echo':
      case 'onyx':
        sid = 2; // English (bf_vale)
        break;
      case 'coral':
      case 'shimmer':
        sid = 1; // English female (af_sol)
        break;
      case 'sage':
      case 'ballad':
        sid = 1; // English female (af_sol)
        break;
      default:
        sid = 0; // English female (af_maple)
        break;
    }
  }
  return Math.max(0, Math.min(maxSid, sid));
}

function normalizeTtsText(input) {
  const trimmed = String(input || '').trim();
  if (!trimmed) return '';
  // Guard very short punctuation-free inputs against edge-case empty/NaN synthesis
  if (trimmed.length <= 2 && !/[。！？.!?,，、；;]/.test(trimmed)) {
    return /[\u4e00-\u9fff]/.test(trimmed) ? `${trimmed}。` : `${trimmed}.`;
  }
  return trimmed;
}

const { mod: sherpa, enginePath, reusedDsh } = loadSherpa();
if (!hasSttModelInstalled() && !hasTtsModelInstalled()) {
  console.error('No STT or TTS model files found under', path.join(VOICE_DIR, 'models'));
  process.exit(2);
}

const numThreads = Math.max(1, Math.min(4, (os.cpus() && os.cpus().length) || 2));
let recognizerInstance = null;
let ttsInstance = null;

function getRecognizer() {
  if (recognizerInstance) return recognizerInstance;
  if (!hasSttModelInstalled()) {
    throw new Error('SenseVoice STT model is not installed.');
  }
  recognizerInstance = new sherpa.OfflineRecognizer({
    featConfig: { sampleRate: 16000, featureDim: 80 },
    modelConfig: {
      senseVoice: {
        model: STT_MODEL_FILE,
        language: 'auto',
        useItn: 1,
      },
      tokens: STT_TOKENS_FILE,
      numThreads,
      provider: 'cpu',
      debug: 0,
    },
  });
  return recognizerInstance;
}

function getTts() {
  if (ttsInstance) return ttsInstance;
  if (!hasTtsModelInstalled()) {
    throw new Error('Kokoro TTS model is not installed.');
  }
  if (typeof sherpa.OfflineTts !== 'function') {
    throw new Error('Installed sherpa-onnx-node does not expose OfflineTts.');
  }
  const lexicons = [TTS_LEXICON_EN, TTS_LEXICON_ZH].filter((f) => fs.existsSync(f));
  const kokoroConfig = {
    model: TTS_MODEL_FILE,
    voices: TTS_VOICES_FILE,
    tokens: TTS_TOKENS_FILE,
    dataDir: TTS_DATA_DIR,
  };
  if (fs.existsSync(TTS_DICT_DIR)) {
    kokoroConfig.dictDir = TTS_DICT_DIR;
  }
  if (lexicons.length > 0) {
    kokoroConfig.lexicon = lexicons.join(',');
  }
  ttsInstance = new sherpa.OfflineTts({
    model: {
      kokoro: kokoroConfig,
      numThreads,
      debug: 0,
      provider: 'cpu',
    },
    maxNumSentences: 1,
  });
  return ttsInstance;
}

const server = http.createServer(async (req, res) => {
  try {
    const urlPath = (req.url || '/').split('?')[0];
    if (req.method === 'GET' && urlPath === '/health') {
      const hasSttModel = hasSttModelInstalled();
      const hasTtsModel = hasTtsModelInstalled();
      return sendJson(res, 200, {
        ok: true,
        instance: process.env.AGCLIO_VOICE_INSTANCE || '',
        model: STT_MODEL_ID,
        ttsModel: TTS_MODEL_ID,
        hasModel: hasSttModel,
        hasSttModel,
        hasTtsModel,
        engine: 'sherpa-onnx',
        engineVersion: sherpa.version || '',
        enginePath,
        reusedDsh,
      });
    }
    if (req.method === 'POST' && (urlPath === '/v1/audio/transcriptions' || urlPath === '/audio/transcriptions')) {
      if (!hasSttModelInstalled()) {
        return sendJson(res, 503, { error: { message: 'SenseVoice STT model is not installed.' } });
      }
      const body = await readBody(req);
      const { file } = extractMultipartFile(body, req.headers['content-type']);
      if (!file || file.length < 44) return sendJson(res, 400, { error: { message: 'Missing WAV file' } });
      const { sampleRate, samples } = parseWav(file);
      const recognizer = getRecognizer();
      const stream = recognizer.createStream();
      stream.acceptWaveform({ sampleRate, samples });
      recognizer.decode(stream);
      const result = recognizer.getResult(stream);
      const text = (result && result.text ? String(result.text) : '').trim();
      return sendJson(res, 200, { text });
    }
    if (req.method === 'POST' && (urlPath === '/v1/audio/speech' || urlPath === '/audio/speech')) {
      if (!hasTtsModelInstalled()) {
        return sendJson(res, 503, { error: { message: 'Kokoro TTS model is not installed.' } });
      }
      const rawBody = await readBody(req);
      let payload;
      try {
        payload = JSON.parse(rawBody.toString('utf8'));
      } catch {
        return sendJson(res, 400, { error: { message: 'Invalid JSON body' } });
      }
      const text = normalizeTtsText(payload && payload.input);
      if (!text) {
        return sendJson(res, 400, { error: { message: 'Missing input text' } });
      }
      const rawSpeed = Number(payload && payload.speed);
      const speed = Number.isFinite(rawSpeed) ? Math.max(0.5, Math.min(2.0, rawSpeed)) : 1.0;
      const responseFormat = String((payload && payload.response_format) || 'pcm').trim().toLowerCase();

      const tts = getTts();
      const sid = resolveKokoroSpeakerId(payload && payload.voice, text, tts.numSpeakers || 103);
      const ttsSampleRate = tts.sampleRate || TARGET_TTS_SAMPLE_RATE;

      // Prefer non-blocking chunked PCM streaming when sherpa-onnx-node supports generateAsync.
      if (responseFormat !== 'wav' && typeof tts.generateAsync === 'function') {
        let clientAborted = false;
        let streamedAnyChunk = false;
        let headersSent = false;
        const onClientClose = () => { clientAborted = true; };
        req.on('close', onClientClose);
        res.on('close', onClientClose);
        try {
          const audio = await tts.generateAsync({
            text,
            sid,
            speed,
            enableExternalBuffer: true,
            onProgress: (ev) => {
              if (clientAborted || res.destroyed) return 0;
              const chunkSamples = ev && ev.samples;
              if (chunkSamples && chunkSamples.length > 0) {
                const samples24k = resampleLinear(chunkSamples, ttsSampleRate, TARGET_TTS_SAMPLE_RATE);
                const pcmChunk = floatToPcm16Buffer(samples24k);
                if (pcmChunk.length > 0) {
                  if (!headersSent) {
                    headersSent = true;
                    res.writeHead(200, {
                      'Content-Type': 'audio/pcm',
                      'Cache-Control': 'no-cache',
                    });
                    if (typeof res.flushHeaders === 'function') res.flushHeaders();
                  }
                  streamedAnyChunk = true;
                  res.write(pcmChunk);
                }
              }
              return clientAborted || res.destroyed ? 0 : 1;
            },
          });
          if (clientAborted || res.destroyed) {
            if (!res.writableEnded) res.end();
            return;
          }
          if (!streamedAnyChunk) {
            const rawSamples = audio && audio.samples ? audio.samples : new Float32Array(0);
            const srcRate = (audio && audio.sampleRate) || ttsSampleRate;
            const samples24k = resampleLinear(rawSamples, srcRate, TARGET_TTS_SAMPLE_RATE);
            const pcmBuf = floatToPcm16Buffer(samples24k);
            if (!headersSent) {
              res.writeHead(200, {
                'Content-Type': 'audio/pcm',
                'Content-Length': pcmBuf.length,
              });
            }
            return res.end(pcmBuf);
          }
          return res.end();
        } catch (asyncErr) {
          if (headersSent || clientAborted || res.destroyed) {
            if (!res.writableEnded) res.end();
            return;
          }
          // Fall through to synchronous tts.generate below if generateAsync rejected before headers.
        } finally {
          req.off('close', onClientClose);
          res.off('close', onClientClose);
        }
      }

      const audio = tts.generate({ text, sid, speed });
      const rawSamples = audio && audio.samples ? audio.samples : new Float32Array(0);
      const srcRate = (audio && audio.sampleRate) || ttsSampleRate;
      const samples24k = resampleLinear(rawSamples, srcRate, TARGET_TTS_SAMPLE_RATE);
      const pcmBuf = floatToPcm16Buffer(samples24k);

      if (responseFormat === 'wav') {
        const wavBuf = encodeWavFromPcm16(pcmBuf, TARGET_TTS_SAMPLE_RATE);
        res.writeHead(200, {
          'Content-Type': 'audio/wav',
          'Content-Length': wavBuf.length,
        });
        return res.end(wavBuf);
      }
      res.writeHead(200, {
        'Content-Type': 'audio/pcm',
        'Content-Length': pcmBuf.length,
      });
      return res.end(pcmBuf);
    }
    sendJson(res, 404, { error: { message: 'Not found' } });
  } catch (err) {
    sendJson(res, 500, { error: { message: err && err.message ? err.message : String(err) } });
  }
});

fs.mkdirSync(VOICE_DIR, { recursive: true });
server.listen(PORT, HOST, () => {
  console.log(`agclio-voice-server listening on http://${HOST}:${PORT}`);
});

function shutdown() {
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 500).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
