#!/usr/bin/env node
/**
 * Agclio local offline STT server (OpenAI-compatible /v1/audio/transcriptions).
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
const MODEL_DIR = path.join(VOICE_DIR, 'models', 'sensevoice-small-int8');
const MODEL_FILE = path.join(MODEL_DIR, 'model.int8.onnx');
const TOKENS_FILE = path.join(MODEL_DIR, 'tokens.txt');
const PID_FILE = path.join(VOICE_DIR, 'server.pid');
const MAX_BODY_BYTES = 16 * 1024 * 1024;
const MODEL_ID = 'sensevoice-small-int8';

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
  const hasModel = fs.existsSync(MODEL_FILE) && fs.statSync(MODEL_FILE).size > 1_000_000 &&
    fs.existsSync(TOKENS_FILE) && fs.statSync(TOKENS_FILE).size > 0;
  console.log(JSON.stringify({
    hasEngine: Boolean(enginePath),
    enginePath: enginePath || '',
    reusedDsh: Boolean(enginePath && enginePath.includes('@deepseek-ai/dsh')),
    hasModel,
    modelDir: MODEL_DIR,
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

const { mod: sherpa, enginePath, reusedDsh } = loadSherpa();
if (!fs.existsSync(MODEL_FILE) || !fs.existsSync(TOKENS_FILE)) {
  console.error('SenseVoice model files missing under', MODEL_DIR);
  process.exit(2);
}

const numThreads = Math.max(1, Math.min(4, (os.cpus() && os.cpus().length) || 2));
const recognizer = new sherpa.OfflineRecognizer({
  featConfig: { sampleRate: 16000, featureDim: 80 },
  modelConfig: {
    senseVoice: {
      model: MODEL_FILE,
      language: 'auto',
      useItn: 1,
    },
    tokens: TOKENS_FILE,
    numThreads,
    provider: 'cpu',
    debug: 0,
  },
});

const server = http.createServer(async (req, res) => {
  try {
    const urlPath = (req.url || '/').split('?')[0];
    if (req.method === 'GET' && urlPath === '/health') {
      return sendJson(res, 200, {
        ok: true,
        model: MODEL_ID,
        engine: 'sherpa-onnx',
        engineVersion: sherpa.version || '',
        enginePath,
        reusedDsh,
      });
    }
    if (req.method === 'POST' && (urlPath === '/v1/audio/transcriptions' || urlPath === '/audio/transcriptions')) {
      const body = await readBody(req);
      const { file } = extractMultipartFile(body, req.headers['content-type']);
      if (!file || file.length < 44) return sendJson(res, 400, { error: { message: 'Missing WAV file' } });
      const { sampleRate, samples } = parseWav(file);
      const stream = recognizer.createStream();
      stream.acceptWaveform({ sampleRate, samples });
      recognizer.decode(stream);
      const result = recognizer.getResult(stream);
      const text = (result && result.text ? String(result.text) : '').trim();
      return sendJson(res, 200, { text });
    }
    sendJson(res, 404, { error: { message: 'Not found' } });
  } catch (err) {
    sendJson(res, 500, { error: { message: err && err.message ? err.message : String(err) } });
  }
});

fs.mkdirSync(VOICE_DIR, { recursive: true });
server.listen(PORT, HOST, () => {
  fs.writeFileSync(PID_FILE, String(process.pid));
  console.log(`agclio-voice-server listening on http://${HOST}:${PORT} (${MODEL_ID})`);
});

function shutdown() {
  try { fs.unlinkSync(PID_FILE); } catch { /* ignore */ }
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 500).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
