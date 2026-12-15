'use strict';

const crypto = require('crypto');

// 32 unambiguous uppercase chars (excludes O, 0, I, 1) -> 8 chars = 40 bits entropy
const ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const CODE_LENGTH = 8;

/**
 * Generates an 8-character connection code formatted as XXXX-XXXX
 * using cryptographically secure unbiased rejection sampling.
 */
function generateShareCode() {
  let raw = '';
  // 256 is divisible by 32 (256 = 8 * 32), so single-byte modulo has zero bias
  const bytes = crypto.randomBytes(CODE_LENGTH);
  for (let i = 0; i < CODE_LENGTH; i++) {
    raw += ALPHABET[bytes[i] & 31];
  }
  return {
    canonical: raw,
    formatted: `${raw.slice(0, 4)}-${raw.slice(4, 8)}`,
  };
}

/**
 * Normalizes user input by trimming spaces/hyphens and uppercasing,
 * returning null if it does not strictly match 8 chars in our 32-char alphabet.
 */
function normalizeShareCode(input) {
  if (typeof input !== 'string') return null;
  const cleaned = input.trim().toUpperCase().replace(/[-\s]/g, '');
  if (cleaned.length !== CODE_LENGTH) return null;
  for (let i = 0; i < cleaned.length; i++) {
    if (!ALPHABET.includes(cleaned[i])) {
      return null;
    }
  }
  return cleaned;
}

function generateSecretToken() {
  return crypto.randomBytes(32).toString('hex');
}

function hashToken(token) {
  return crypto.createHash('sha256').update(String(token)).digest('hex');
}

function tokensEqual(rawToken, storedHash) {
  if (!rawToken || !storedHash) return false;
  const candidate = Buffer.from(hashToken(rawToken), 'hex');
  const expected = Buffer.from(storedHash, 'hex');
  if (candidate.length !== expected.length) return false;
  return crypto.timingSafeEqual(candidate, expected);
}

module.exports = {
  ALPHABET,
  CODE_LENGTH,
  generateShareCode,
  normalizeShareCode,
  generateSecretToken,
  hashToken,
  tokensEqual,
};
