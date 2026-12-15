/**
 * Parses THROW Anywhere deep links and extracts an 8-character XXXX-XXXX share code.
 * Supports:
 * - throw://join/WE4C-DCLW
 * - throw://join?code=WE4C-DCLW
 * - https://assured-yellow-armadillo-23.hostingersite.com/join/WE4C-DCLW
 * - https://.../join?code=WE4C-DCLW
 */
export function parseThrowDeepLink(rawUrl: string | null | undefined): string | null {
  if (!rawUrl || typeof rawUrl !== 'string') return null;
  const trimmed = rawUrl.trim();
  if (!trimmed) return null;

  let candidate = '';
  const queryMatch = trimmed.match(/[?&]code=([^&#]+)/i);
  if (queryMatch && queryMatch[1]) {
    candidate = decodeURIComponent(queryMatch[1]);
  } else {
    const pathMatch = trimmed.match(/\/join\/([^/?#]+)/i);
    if (pathMatch && pathMatch[1]) {
      candidate = decodeURIComponent(pathMatch[1]);
    }
  }

  if (!candidate) return null;
  const clean = candidate
    .toUpperCase()
    .replace(/[^A-HJ-NP-Z2-9]/g, '');

  if (clean.length !== 8) return null;
  return `${clean.slice(0, 4)}-${clean.slice(4)}`;
}
