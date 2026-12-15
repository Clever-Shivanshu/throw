import { NativeEventEmitter, NativeModules } from 'react-native';

export interface EnvironmentStatus {
  bluetoothEnabled: boolean;
  wifiEnabled: boolean;
  hotspotActive?: boolean;
  locationEnabled: boolean;
  locationRequired: boolean;
  permissionsGranted: boolean;
  missingPermissions: string[];
  sdkInt: number;
  deviceName: string;
}

export interface PickedFile {
  uri: string;
  name: string;
  size: number;
  mimeType: string;
}

export interface DiscoveredDevice {
  endpointId: string;
  deviceName: string;
}

export type BandwidthQuality = 'unknown' | 'low' | 'medium' | 'high';

export interface TransferProgressEvent {
  sessionId: string;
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

export type NearbyStateName =
  | 'idle'
  | 'discovering'
  | 'advertising'
  | 'connecting'
  | 'connected'
  | 'transferring'
  | 'saving'
  | 'completed'
  | 'error';

export interface ReceivedFileSummary {
  fileName: string;
  fileSize: number;
  savedUri: string;
  displayPath: string;
  mimeType: string;
}

export interface TransferHistoryItem {
  id: string;
  direction: 'sent' | 'received';
  title: string;
  subtitle: string;
  peerName: string;
  size: number;
  viaAir: boolean;
  viaAnywhere?: boolean;
  timestampMs: number;
  uri: string;
  mimeType: string;
}

export interface NearbyStateEvent {
  state: NearbyStateName;
  deviceName?: string;
  endpointId?: string;
  sessionId?: string;
  fileIndex?: number;
  fileCount?: number;
  fileName?: string;
  fileSize?: number;
  totalBytes?: number;
  mimeType?: string;
  savedUri?: string;
  displayPath?: string;
  durationMs?: number;
  files?: ReceivedFileSummary[];
  code?: string;
  message?: string;
}

export interface ActiveNearbySessionState {
  role: 'idle' | 'send' | 'receive';
  state: string;
  peerName: string;
  bandwidth: BandwidthQuality;
  selectedFiles: PickedFile[];
  progress: TransferProgressEvent | null;
}

interface ThrowNearbyNativeModule {
  getDeviceName(): Promise<string>;
  setCustomDeviceName(name: string | null): Promise<string>;
  getTransferHistory(): Promise<TransferHistoryItem[]>;
  clearTransferHistory(): Promise<boolean>;
  getEnvironmentStatus(): Promise<EnvironmentStatus>;
  requestRequiredPermissions(): Promise<{ granted: boolean; missing: string[] }>;
  trySilentRadiosOnStart(): Promise<{
    bluetoothEnabled: boolean;
    wifiEnabled: boolean;
    hotspotActive: boolean;
  }>;
  consumePendingTransferRoute(): Promise<string | null>;
  getActiveSessionState(): Promise<ActiveNearbySessionState>;
  ensureRadiosEnabledWithPopups(): Promise<{
    bluetoothEnabled: boolean;
    wifiEnabled: boolean;
    hotspotActive: boolean;
  }>;
  openSettings(target: 'bluetooth' | 'wifi' | 'location' | 'app'): Promise<boolean>;
  pickFiles(): Promise<PickedFile[]>;
  startDiscovery(): Promise<boolean>;
  stopDiscovery(): Promise<boolean>;
  startAdvertising(customName?: string | null): Promise<string>;
  stopAll(): Promise<boolean>;
  sendFilesToDevice(
    endpointId: string,
    targetDeviceName: string,
    files: PickedFile[],
  ): Promise<string>;
  cancelTransfer(): Promise<boolean>;
  openReceivedFile(uriString: string, mimeType?: string | null): Promise<boolean>;
}

const nativeModule = NativeModules.ThrowNearby as ThrowNearbyNativeModule;
const emitter = new NativeEventEmitter(NativeModules.ThrowNearby);

export const ThrowNearby = {
  getDeviceName: () => nativeModule.getDeviceName(),
  setCustomDeviceName: (name: string | null) =>
    nativeModule.setCustomDeviceName(name),
  getTransferHistory: () => nativeModule.getTransferHistory(),
  clearTransferHistory: () => nativeModule.clearTransferHistory(),
  getEnvironmentStatus: () => nativeModule.getEnvironmentStatus(),
  requestRequiredPermissions: () => nativeModule.requestRequiredPermissions(),
  trySilentRadiosOnStart: () => nativeModule.trySilentRadiosOnStart(),
  consumePendingTransferRoute: () => nativeModule.consumePendingTransferRoute(),
  getActiveSessionState: () => nativeModule.getActiveSessionState(),
  ensureRadiosEnabledWithPopups: () => nativeModule.ensureRadiosEnabledWithPopups(),
  openSettings: (target: 'bluetooth' | 'wifi' | 'location' | 'app') =>
    nativeModule.openSettings(target),
  pickFiles: () => nativeModule.pickFiles(),
  startDiscovery: () => nativeModule.startDiscovery(),
  stopDiscovery: () => nativeModule.stopDiscovery(),
  startAdvertising: (customName?: string | null) =>
    nativeModule.startAdvertising(customName ?? null),
  stopAll: () => nativeModule.stopAll(),
  sendFilesToDevice: (
    endpointId: string,
    targetDeviceName: string,
    files: PickedFile[],
  ) => nativeModule.sendFilesToDevice(endpointId, targetDeviceName, files),
  cancelTransfer: () => nativeModule.cancelTransfer(),
  openReceivedFile: (uriString: string, mimeType?: string | null) =>
    nativeModule.openReceivedFile(uriString, mimeType ?? null),

  onDeviceFound: (cb: (device: DiscoveredDevice) => void) =>
    emitter.addListener('onDeviceFound', cb),
  onDeviceLost: (cb: (event: { endpointId: string }) => void) =>
    emitter.addListener('onDeviceLost', cb),
  onStateChange: (cb: (event: NearbyStateEvent) => void) =>
    emitter.addListener('onStateChange', cb),
  onTransferProgress: (cb: (event: TransferProgressEvent) => void) =>
    emitter.addListener('onTransferProgress', cb),
  onBandwidthChanged: (cb: (event: { quality: BandwidthQuality }) => void) =>
    emitter.addListener('onBandwidthChanged', cb),
};
