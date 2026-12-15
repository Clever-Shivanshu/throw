import { NativeEventEmitter, NativeModules } from 'react-native';

export interface ActiveMediaInfo {
  uri: string;
  name: string;
  size: number;
  mimeType: string;
  source: string;
  durationMs?: number;
  pageCount?: number;
  aspectRatio?: number;
}

export interface ReceiverCandidate {
  endpointId: string;
  deviceName: string;
}

export interface SystemGestureState {
  serviceRunning: boolean;
  gestureModeEnabled: boolean;
  cameraStatus: 'stopped' | 'starting' | 'streaming' | 'restricted' | 'error';
  cameraDetail: string;
  currentGesture: 'OPEN_PALM' | 'CLOSED_FIST' | 'UNKNOWN';
  gestureConfidence: number;
  handDetected: boolean;
  transitionHint?: string;
  sessionRole: 'idle' | 'send' | 'receive';
  sessionPhase:
    | 'standby'
    | 'identifying'
    | 'discovering'
    | 'select_receiver'
    | 'advertising'
    | 'connecting'
    | 'transferring'
    | 'saving'
    | 'completed'
    | 'error';
  transferStage?: string;
  statusMessage: string;
  peerDeviceName: string;
  candidates: ReceiverCandidate[];
  progress: number;
  bytesTransferred: number;
  totalBytes: number;
  speedBps: number;
  currentFileIndex?: number;
  fileCount?: number;
  savedDisplayPath: string;
  savedUri: string;
  hasScreenCaptureConsent: boolean;
  pendingOpenGestureShare?: boolean;
  activeMedia: ActiveMediaInfo | null;
  activeMediaList?: ActiveMediaInfo[];
  hasCameraPermission: boolean;
  hasOverlayPermission: boolean;
  hasNotificationPermission: boolean;
  hasMediaPermission: boolean;
  hasAllFilesPermission?: boolean;
  hasAccessibilityEnabled: boolean;
  supportsAutoAddTile: boolean;
}

export interface RadioRestoreStatus {
  btWasOffBefore: boolean;
  btRestoredOff: boolean;
  btStillOn: boolean;
  wifiWasOffBefore: boolean;
  wifiRestoredOff: boolean;
  wifiStillOn: boolean;
}

interface ThrowSystemGestureNative {
  getState(): Promise<SystemGestureState>;
  hasCompletedSetup(): Promise<boolean>;
  setSetupCompleted(completed: boolean): Promise<boolean>;
  getThemeMode(): Promise<'system' | 'light' | 'dark'>;
  setThemeMode(mode: 'system' | 'light' | 'dark'): Promise<boolean>;
  applySystemBarAppearance(isDark: boolean): Promise<boolean>;
  consumePendingShareNavigation(): Promise<boolean>;
  prepareRadiosForGestureMode(): Promise<boolean>;
  restoreRadiosAfterGestureMode(): Promise<RadioRestoreStatus>;
  startGestureMode(): Promise<boolean>;
  stopGestureMode(): Promise<boolean>;
  pickMedia(): Promise<ActiveMediaInfo>;
  clearMedia(): Promise<boolean>;
  requestOverlayPermission(): Promise<boolean>;
  requestScreenCaptureConsent(): Promise<boolean>;
  clearScreenCaptureConsent(): Promise<boolean>;
  requestGestureSharePermissions(): Promise<boolean>;
  openAccessibilitySettings(): Promise<boolean>;
  openAllFilesAccessSettings(): Promise<boolean>;
  openAppInfoSettings(): Promise<boolean>;
  requestAddQuickSettingsTile(): Promise<
    'added' | 'already_added' | 'declined' | 'manual'
  >;
  selectReceiverCandidate(endpointId: string): Promise<boolean>;
  triggerSendSession(): Promise<boolean>;
  triggerReceiveSession(): Promise<boolean>;
  cancelActiveSession(): Promise<boolean>;
  openSavedTarget(uri: string, mimeType?: string): Promise<boolean>;
}

const native = NativeModules.ThrowSystemGesture as ThrowSystemGestureNative;
const emitter = new NativeEventEmitter(NativeModules.ThrowSystemGesture);

export const ThrowSystemGesture = {
  getState: () => native.getState(),
  hasCompletedSetup: () => native.hasCompletedSetup(),
  setSetupCompleted: (completed: boolean) => native.setSetupCompleted(completed),
  getThemeMode: () => native.getThemeMode(),
  setThemeMode: (mode: 'system' | 'light' | 'dark') => native.setThemeMode(mode),
  applySystemBarAppearance: (isDark: boolean) =>
    native.applySystemBarAppearance(isDark),
  consumePendingShareNavigation: () => native.consumePendingShareNavigation(),
  prepareRadiosForGestureMode: () => native.prepareRadiosForGestureMode(),
  restoreRadiosAfterGestureMode: () => native.restoreRadiosAfterGestureMode(),
  startGestureMode: () => native.startGestureMode(),
  stopGestureMode: () => native.stopGestureMode(),
  pickMedia: () => native.pickMedia(),
  clearMedia: () => native.clearMedia(),
  requestOverlayPermission: () => native.requestOverlayPermission(),
  requestScreenCaptureConsent: () => native.requestScreenCaptureConsent(),
  clearScreenCaptureConsent: () => native.clearScreenCaptureConsent(),
  requestGestureSharePermissions: () => native.requestGestureSharePermissions(),
  openAccessibilitySettings: () => native.openAccessibilitySettings(),
  openAllFilesAccessSettings: () => native.openAllFilesAccessSettings(),
  openAppInfoSettings: () => native.openAppInfoSettings(),
  requestAddQuickSettingsTile: () => native.requestAddQuickSettingsTile(),
  selectReceiverCandidate: (endpointId: string) =>
    native.selectReceiverCandidate(endpointId),
  triggerSendSession: () => native.triggerSendSession(),
  triggerReceiveSession: () => native.triggerReceiveSession(),
  cancelActiveSession: () => native.cancelActiveSession(),
  openSavedTarget: (uri: string, mimeType?: string) =>
    native.openSavedTarget(uri, mimeType),

  onStateChange: (cb: (state: SystemGestureState) => void) =>
    emitter.addListener('onSystemGestureState', cb),
};
