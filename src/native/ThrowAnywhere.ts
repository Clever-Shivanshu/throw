import { NativeEventEmitter, NativeModules } from 'react-native';

export interface AnywhereConfig {
  serverUrl: string;
  stunUrl: string;
  turnUrl: string;
  turnUsername: string;
  turnCredential: string;
}

export interface AnywhereHealthResult {
  ok: boolean;
  status: string;
  version: string;
  engine: string;
}

export interface AnywhereFileItem {
  uri: string;
  name: string;
  size: number;
  mimeType: string;
}

export interface AnywhereSavedFile {
  fileName: string;
  fileSize: number;
  savedUri: string;
  displayPath: string;
  mimeType: string;
  sha256: string;
}

export type AnywherePhase =
  | 'idle'
  | 'creating'
  | 'waiting_for_peer'
  | 'joining'
  | 'awaiting_acceptance'
  | 'connecting'
  | 'transferring'
  | 'verifying'
  | 'completed'
  | 'error';

export interface AnywhereStateEvent {
  role: 'idle' | 'send' | 'receive';
  phase: AnywherePhase;
  roomId: string;
  code: string;
  expiresAtMs: number;
  peerName: string;
  iceState: string;
  statusMessage: string;
  errorMessage: string;
  files: AnywhereFileItem[];
  savedFiles: AnywhereSavedFile[];
  durationMs: number;
}

export interface AnywhereProgressEvent {
  role: 'send' | 'receive';
  fileIndex: number;
  fileCount: number;
  fileName: string;
  fileBytesTransferred: number;
  fileTotalBytes: number;
  bytesTransferred: number;
  totalBytes: number;
  progress: number;
  speedBps: number;
  etaSeconds: number;
}

interface ThrowAnywhereNative {
  getConfig(): Promise<AnywhereConfig>;
  setConfig(
    serverUrl: string,
    stunUrl: string,
    turnUrl: string,
    turnUsername: string,
    turnCredential: string,
  ): Promise<boolean>;
  checkBackendHealth(overrideUrl?: string | null): Promise<AnywhereHealthResult>;
  getState(): Promise<AnywhereStateEvent>;
  createShare(files: AnywhereFileItem[]): Promise<boolean>;
  joinShare(code: string): Promise<boolean>;
  acceptIncomingTransfer(): Promise<boolean>;
  rejectIncomingTransfer(): Promise<boolean>;
  renewSession(): Promise<boolean>;
  cancelSession(): Promise<boolean>;
  copyText(text: string): Promise<boolean>;
}

const native = NativeModules.ThrowAnywhere as ThrowAnywhereNative;
const emitter = new NativeEventEmitter(NativeModules.ThrowAnywhere);

export const ThrowAnywhere = {
  getConfig: () => native.getConfig(),
  setConfig: (cfg: AnywhereConfig) =>
    native.setConfig(
      cfg.serverUrl,
      cfg.stunUrl,
      cfg.turnUrl,
      cfg.turnUsername,
      cfg.turnCredential,
    ),
  checkBackendHealth: (overrideUrl?: string | null) =>
    native.checkBackendHealth(overrideUrl ?? null),
  getState: () => native.getState(),
  createShare: (files: AnywhereFileItem[]) => native.createShare(files),
  joinShare: (code: string) => native.joinShare(code),
  acceptIncomingTransfer: () => native.acceptIncomingTransfer(),
  rejectIncomingTransfer: () => native.rejectIncomingTransfer(),
  renewSession: () => native.renewSession(),
  cancelSession: () => native.cancelSession(),
  copyText: (text: string) => native.copyText(text),

  onStateChange: (cb: (event: AnywhereStateEvent) => void) =>
    emitter.addListener('onAnywhereStateChange', cb),
  onProgress: (cb: (event: AnywhereProgressEvent) => void) =>
    emitter.addListener('onAnywhereProgress', cb),
};
