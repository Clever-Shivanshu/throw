export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) {
    return '0 B';
  }
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.min(
    units.length - 1,
    Math.floor(Math.log(bytes) / Math.log(1024)),
  );
  const value = bytes / Math.pow(1024, i);
  const decimals = i === 0 ? 0 : value >= 100 ? 0 : value >= 10 ? 1 : 2;
  return `${value.toFixed(decimals)} ${units[i]}`;
}

export function formatSpeed(bytesPerSecond: number): string {
  if (!Number.isFinite(bytesPerSecond) || bytesPerSecond <= 0) {
    return 'Calculating...';
  }
  return `${formatBytes(bytesPerSecond)}/s`;
}

export function formatEta(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) {
    return '';
  }
  const rounded = Math.ceil(seconds);
  if (rounded < 60) {
    return `${rounded}s left`;
  }
  const mins = Math.floor(rounded / 60);
  const secs = rounded % 60;
  return `${mins}m ${secs}s left`;
}

export function formatDurationMs(ms?: number): string {
  if (!ms || ms <= 0) return '0s';
  const totalSec = ms / 1000;
  if (totalSec < 60) {
    return `${totalSec.toFixed(1)}s`;
  }
  const mins = Math.floor(totalSec / 60);
  const secs = Math.round(totalSec % 60);
  return `${mins}m ${secs}s`;
}

export function getFileKindLabel(mimeType?: string, fileName?: string): string {
  const mime = (mimeType || '').toLowerCase();
  const ext = (fileName || '').split('.').pop()?.toUpperCase() || '';

  if (mime.startsWith('image/')) {
    return ext && ext.length <= 5 ? `IMAGE · ${ext}` : 'IMAGE';
  }
  if (mime.startsWith('video/')) {
    return ext && ext.length <= 5 ? `VIDEO · ${ext}` : 'VIDEO';
  }
  if (mime.startsWith('audio/')) {
    return ext && ext.length <= 5 ? `AUDIO · ${ext}` : 'AUDIO';
  }
  if (mime === 'application/pdf' || ext === 'PDF') {
    return 'DOCUMENT · PDF';
  }
  if (
    mime.includes('word') ||
    mime.includes('document') ||
    mime.includes('text') ||
    mime.includes('spreadsheet') ||
    mime.includes('presentation')
  ) {
    return ext && ext.length <= 5 ? `DOCUMENT · ${ext}` : 'DOCUMENT';
  }
  if (mime.includes('zip') || mime.includes('archive') || ext === 'APK') {
    return ext && ext.length <= 5 ? `ARCHIVE · ${ext}` : 'FILE';
  }
  return ext && ext.length <= 5 ? `FILE · ${ext}` : 'FILE';
}
