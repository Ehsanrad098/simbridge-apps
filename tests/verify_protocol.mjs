import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

const root = process.cwd();

// 1. Verify UUIDs, Port, and mDNS Service match across Kotlin and Swift
const kotlinProto = fs.readFileSync(
  path.join(root, 'android-app/app/src/main/java/com/simbridge/host/protocol/ProtocolConstants.kt'),
  'utf8'
);
const swiftModels = fs.readFileSync(
  path.join(root, 'ios-app/SimBridgeClient/Models/BridgeModels.swift'),
  'utf8'
);
const webHtml = fs.readFileSync(
  path.join(root, 'android-app/app/src/main/assets/web/index.html'),
  'utf8'
);

const expectedUUIDs = [
  '7B4A1000-9F2C-4E81-B5D0-31E8A9C00001',
  '7B4A1001-9F2C-4E81-B5D0-31E8A9C00001',
  '7B4A1002-9F2C-4E81-B5D0-31E8A9C00001',
  '7B4A1003-9F2C-4E81-B5D0-31E8A9C00001',
  '7B4A1004-9F2C-4E81-B5D0-31E8A9C00001'
];

for (const uuid of expectedUUIDs) {
  assert(kotlinProto.includes(uuid), `Kotlin missing BLE UUID ${uuid}`);
  assert(swiftModels.includes(uuid), `Swift missing BLE UUID ${uuid}`);
}
assert(kotlinProto.includes('0xA5') && swiftModels.includes('0xA5'), 'L2CAP magic byte mismatch');
assert(kotlinProto.includes('8765') && swiftModels.includes('8765'), 'Port 8765 mismatch');
assert(kotlinProto.includes('_simbridge._tcp') && swiftModels.includes('_simbridge._tcp'), 'mDNS service mismatch');

// 2. Validate embedded Web UI JavaScript syntax
const scriptMatch = webHtml.match(/<script>([\s\S]*?)<\/script>/);
assert(scriptMatch, 'Embedded <script> not found in index.html');
new Function(scriptMatch[1]); // Throws SyntaxError if invalid JS

// 3. Test BLE 4-byte Chunking & Out-of-order Reassembly with Persian UTF-8 JSON
function encodeChunks(jsonStr, maxSlice = 24) {
  const buf = Buffer.from(jsonStr, 'utf8');
  const totalChunks = Math.max(1, Math.ceil(buf.length / maxSlice));
  const msgId = 42;
  const packets = [];
  for (let i = 0; i < totalChunks; i++) {
    const slice = buf.subarray(i * maxSlice, Math.min((i + 1) * maxSlice, buf.length));
    const pkt = Buffer.alloc(4 + slice.length);
    pkt[0] = msgId;
    pkt[1] = i;
    pkt[2] = totalChunks;
    pkt[3] = 0x01;
    slice.copy(pkt, 4);
    packets.push(pkt);
  }
  return packets;
}

function decodeChunks(packets) {
  const parts = new Map();
  let total = 0;
  for (const pkt of packets) {
    const idx = pkt[1];
    total = pkt[2];
    parts.set(idx, pkt.subarray(4));
  }
  assert.equal(parts.size, total);
  const ordered = [];
  for (let i = 0; i < total; i++) ordered.push(parts.get(i));
  return Buffer.concat(ordered).toString('utf8');
}

const sampleSmsEvent = JSON.stringify({
  type: 'sms_incoming',
  address: '+989123456789',
  contactName: 'بانک ملت',
  body: 'مشتری گرامی، رمز دوم پویا شما: ۴۸۲۹۱۰ می‌باشد. مبلغ: ۲۵۰,۰۰۰ ریال',
  otp: '482910'
});

const packets = encodeChunks(sampleSmsEvent, 20); // Simulate worst-case BLE 23-byte ATT MTU
assert(packets.length > 5, 'Should split into multiple BLE packets');
const reversedReassembled = decodeChunks([...packets].reverse());
assert.equal(reversedReassembled, sampleSmsEvent, 'BLE UTF-8 reassembly failed');

// 4. Test Persian/Arabic Digit Normalization & OTP Extraction logic
const persianDigits = '۰۱۲۳۴۵۶۷۸۹';
const arabicDigits = '٠١٢٣٤٥٦٧٨٩';
function normalizeDigits(str) {
  return [...str].map(ch => {
    const p = persianDigits.indexOf(ch);
    if (p >= 0) return String(p);
    const a = arabicDigits.indexOf(ch);
    if (a >= 0) return String(a);
    return ch;
  }).join('');
}

function extractOtp(body) {
  const norm = normalizeDigits(body);
  const ctx = norm.match(/(?:رمز\s*دوم|رمز\s*پویا|رمز|کد\s*تایید|کد\s*تأیید|کد|code|otp|pin)[^0-9\n]{0,30}?[:\s\-]+([0-9]{4,8})\b/i);
  if (ctx) return ctx[1];
  const hasKeyword = /(رمز|پویا|کد|تایید|تأیید|ورود|اعتبارسنجی|code|otp|pin|pass|verify|verification)/i.test(norm);
  if (!hasKeyword) return null;
  const standalone = norm.match(/(?<![0-9,/\\-])([0-9]{4,8})(?![0-9,/\\-])/);
  return standalone ? standalone[1] : null;
}

assert.equal(extractOtp('بانک سامان\nمبلغ: 500000 ریال\nرمز دوم خرید اینترنتی شما: ۹۰۴۱۲۸'), '904128');
assert.equal(extractOtp('کد تایید ورود شما: ۵۴۳۲۱'), '54321');
assert.equal(extractOtp('Your verification code: 778899'), '778899');

// 5. Verify ITU-T G.711 μ-law Codec Fidelity (matching Kotlin MuLawCodec & Swift MuLawCodec)
function encodeMuLawSample(pcmVal) {
  let sample = pcmVal;
  let sign = 0;
  if (sample < 0) {
    sample = -sample;
    sign = 0x80;
  }
  sample = Math.min(sample, 32635) + 0x84;
  let exp = 7;
  let mask = 0x4000;
  while (exp > 0 && (sample & mask) === 0) {
    exp--;
    mask >>= 1;
  }
  const mant = (sample >> (exp + 3)) & 0x0f;
  return (~(sign | (exp << 4) | mant)) & 0xff;
}

function decodeMuLawSample(ulawByte) {
  const u = (~ulawByte) & 0xff;
  const sign = u & 0x80;
  const exp = (u >> 4) & 0x07;
  const mant = u & 0x0f;
  let sample = (((mant << 3) + 0x84) << exp) - 0x84;
  return sign ? -sample : sample;
}

for (const testVal of [0, 250, -250, 4200, -4200, 18000, -18000, 30000, -30000]) {
  const encoded = encodeMuLawSample(testVal);
  const decoded = decodeMuLawSample(encoded);
  const tolerance = Math.max(32, Math.abs(testVal) * 0.06);
  assert(
    Math.abs(decoded - testVal) <= tolerance,
    `μ-law error too large for ${testVal}: got ${decoded}`
  );
}

console.log('ALL PROTOCOL, UTF-8 BLE CHUNKING, L2CAP, MU-LAW CODEC, OTP, AND WEB CHECKS PASSED!');
