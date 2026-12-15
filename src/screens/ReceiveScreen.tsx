import React, { useEffect, useRef, useState } from 'react';
import {
  ScrollView,
  StyleSheet,
  Text,
  TouchableOpacity,
  View,
} from 'react-native';
import {
  AnimatedEntrance,
  ErrorBadge,
  LinearTransferBar,
  PressScaleButton,
  PulseRadar,
  SuccessBadge,
} from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import {
  EnvironmentBanner,
  isEnvironmentReady,
} from '../components/EnvironmentBanner';
import {
  ArrowDownIcon,
  BackArrowIcon,
  FileOutlineIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import {
  BandwidthQuality,
  EnvironmentStatus,
  NearbyStateEvent,
  ReceivedFileSummary,
  ThrowNearby,
  TransferProgressEvent,
} from '../native/ThrowNearby';
import { useTheme } from '../theme/brand';
import {
  formatBytes,
  formatDurationMs,
  formatEta,
  formatSpeed,
  getFileKindLabel,
} from '../utils/format';

interface ReceiveScreenProps {
  envStatus: EnvironmentStatus | null;
  onRefreshEnv: () => void;
  onBack: () => void;
  onMinimize?: () => void;
  onTransferCompleted?: () => void;
}

type ReceivePhase =
  | 'advertising'
  | 'connecting'
  | 'transferring'
  | 'completed'
  | 'error';

export function ReceiveScreen({
  envStatus,
  onRefreshEnv,
  onBack,
  onMinimize,
  onTransferCompleted,
}: ReceiveScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const [phase, setPhase] = useState<ReceivePhase>('advertising');
  const [senderName, setSenderName] = useState<string>('');
  const [statusMessage, setStatusMessage] = useState('Waiting for nearby sender...');
  const [errorMessage, setErrorMessage] = useState('');
  const [progress, setProgress] = useState<TransferProgressEvent | null>(null);
  const [completedDurationMs, setCompletedDurationMs] = useState<number | undefined>();
  const [bandwidth, setBandwidth] = useState<BandwidthQuality>('unknown');
  const [receivedFiles, setReceivedFiles] = useState<ReceivedFileSummary[]>([]);
  const [savedFolder, setSavedFolder] = useState('Downloads/THROW');

  const onTransferCompletedRef = useRef(onTransferCompleted);
  onTransferCompletedRef.current = onTransferCompleted;
  const recordedRef = useRef(false);
  const keepAliveOnUnmountRef = useRef(false);

  const ready = isEnvironmentReady(envStatus);
  const deviceName = envStatus?.deviceName || 'This device';

  const beginAdvertising = async () => {
    recordedRef.current = false;
    setErrorMessage('');
    setProgress(null);
    setCompletedDurationMs(undefined);
    setReceivedFiles([]);
    setPhase('advertising');
    setStatusMessage('Discoverable to nearby THROW senders');
    try {
      await ThrowNearby.startAdvertising();
    } catch (err: any) {
      setPhase('error');
      setErrorMessage(err?.message || 'Could not start Receive mode.');
    }
  };

  useEffect(() => {
    const subs = [
      ThrowNearby.onBandwidthChanged(evt => {
        setBandwidth(evt.quality);
      }),
      ThrowNearby.onTransferProgress(evt => {
        if (evt.role === 'receive') {
          setProgress(evt);
          setPhase('transferring');
        }
      }),
      ThrowNearby.onStateChange((evt: NearbyStateEvent) => {
        if (evt.deviceName) {
          setSenderName(evt.deviceName);
        }
        switch (evt.state) {
          case 'advertising':
            setPhase('advertising');
            setStatusMessage(evt.message || 'Waiting for nearby sender...');
            break;
          case 'connecting':
          case 'connected':
            setPhase('connecting');
            setStatusMessage(
              evt.message ||
                `Connecting with ${evt.deviceName || 'sender'}...`,
            );
            break;
          case 'transferring':
          case 'saving':
            setPhase('transferring');
            setStatusMessage(evt.message || 'Receiving directly...');
            break;
          case 'completed': {
            setPhase('completed');
            setCompletedDurationMs(evt.durationMs);
            setStatusMessage(evt.message || 'Received & saved');
            if (evt.displayPath) {
              setSavedFolder(evt.displayPath);
            }
            const files: ReceivedFileSummary[] =
              evt.files && evt.files.length > 0
                ? evt.files
                : evt.savedUri && evt.fileName
                  ? [
                      {
                        fileName: evt.fileName,
                        fileSize: evt.fileSize || evt.totalBytes || 0,
                        savedUri: evt.savedUri,
                        displayPath: evt.displayPath || 'Downloads/THROW',
                        mimeType: evt.mimeType || '*/*',
                      },
                    ]
                  : [];
            setReceivedFiles(files);
            if (!recordedRef.current && files.length > 0) {
              recordedRef.current = true;
              onTransferCompletedRef.current?.();
            }
            break;
          }
          case 'error':
            setPhase('error');
            setErrorMessage(
              evt.message || 'Connection interrupted before completion.',
            );
            break;
          default:
            break;
        }
      }),
    ];

    ThrowNearby.getActiveSessionState()
      .then(snap => {
        if (snap && snap.role === 'receive' && snap.state !== 'idle' && snap.state !== 'completed' && snap.state !== 'error') {
          if (snap.peerName) setSenderName(snap.peerName);
          if (snap.bandwidth) setBandwidth(snap.bandwidth);
          if (snap.progress) setProgress(snap.progress);
          if (snap.state === 'advertising') {
            setPhase('advertising');
            setStatusMessage('Discoverable to nearby THROW senders');
          } else if (snap.state === 'connecting' || snap.state === 'connected') {
            setPhase('connecting');
            setStatusMessage(`Connecting with ${snap.peerName || 'sender'}...`);
          } else if (snap.state === 'transferring' || snap.state === 'verifying') {
            setPhase('transferring');
            setStatusMessage('Receiving directly...');
          }
          return;
        }
        beginAdvertising();
      })
      .catch(() => {
        beginAdvertising();
      });

    return () => {
      subs.forEach(s => s.remove());
      if (!keepAliveOnUnmountRef.current) {
        ThrowNearby.stopAll().catch(() => {});
      }
    };
  }, []);

  const handleMinimize = () => {
    keepAliveOnUnmountRef.current = true;
    if (onMinimize) {
      onMinimize();
    } else {
      onBack();
    }
  };

  const handleOpenFile = (file: ReceivedFileSummary) => {
    ThrowNearby.openReceivedFile(file.savedUri, file.mimeType).catch(() => {});
  };

  const handleCancel = async () => {
    await ThrowNearby.cancelTransfer().catch(() => {});
    await beginAdvertising();
  };

  const progressFraction = progress?.progress ?? 0;
  const progressDisplayPct = Math.round(progressFraction * 100);
  const bwLabel =
    bandwidth === 'high'
      ? 'High-Speed Wi-Fi'
      : bandwidth === 'medium'
        ? 'Local Wi-Fi'
        : bandwidth === 'low'
          ? 'Bluetooth'
          : 'Wi-Fi Direct';

  const heroHeadline =
    phase === 'transferring'
      ? `${progressDisplayPct}%`
      : phase === 'completed'
        ? 'Received'
        : phase === 'error'
          ? 'Stopped'
          : ready
            ? 'Listening'
            : 'Radios Off';

  const heroEyebrow =
    senderName && phase !== 'advertising'
      ? `From ${senderName}`
      : `${deviceName} · Visible Nearby`;

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={285} />

        {/* Top Header — NO cat logos */}
        <View style={styles.topBar}>
          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={onBack}
            activeOpacity={0.8}
            accessibilityLabel="Back">
            <BackArrowIcon color="#FFFFFF" size={18} />
          </TouchableOpacity>

          <View style={styles.headerCapsule}>
            <ArrowDownIcon color="#FFFFFF" size={14} />
            <Text style={styles.headerCapsuleText}>Receive Offline</Text>
          </View>

          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={toggleTheme}
            activeOpacity={0.8}
            accessibilityLabel="Toggle theme">
            <ThemeModeIcon
              isDark={palette.isDark}
              color="#FFFFFF"
              size={16}
            />
          </TouchableOpacity>
        </View>

        {/* Centered Hero */}
        <AnimatedEntrance delay={20}>
          <View style={styles.heroWrap}>
            <Text style={styles.heroEyebrow} numberOfLines={1}>
              {heroEyebrow}
            </Text>
            <Text style={styles.heroValue} numberOfLines={1} adjustsFontSizeToFit>
              {heroHeadline}
            </Text>
            {phase !== 'transferring' && (
              <TouchableOpacity
                style={styles.heroPillBtn}
                onPress={beginAdvertising}
                activeOpacity={0.82}>
                <Text style={styles.heroPillText}>Refresh Discoverability</Text>
              </TouchableOpacity>
            )}
          </View>
        </AnimatedEntrance>

        {envStatus && (
          <EnvironmentBanner status={envStatus} onRefresh={onRefreshEnv} />
        )}

        {/* ADVERTISING / CONNECTING */}
        {(phase === 'advertising' || phase === 'connecting') && (
          <AnimatedEntrance delay={50}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.radarBox}>
                <PulseRadar size={116} />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  {phase === 'connecting'
                    ? `Connecting to ${senderName || 'sender'}...`
                    : 'Waiting for nearby sender'}
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  {statusMessage}. Files automatically accept while Receive mode
                  is open and save to {savedFolder}.
                </Text>
                {phase === 'connecting' && (
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border },
                    ]}
                    onPress={handleCancel}
                    activeOpacity={0.78}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Cancel
                    </Text>
                  </TouchableOpacity>
                )}
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {/* TRANSFERRING */}
        {phase === 'transferring' && (
          <AnimatedEntrance delay={30}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.cardHeaderRow}>
                <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                  INCOMING STREAM
                </Text>
                <Text style={[styles.kickerRight, { color: palette.ink }]}>
                  {bwLabel}
                </Text>
              </View>

              <Text
                style={[styles.transferFileName, { color: palette.ink }]}
                numberOfLines={1}>
                {progress?.fileName || 'Receiving file...'}
              </Text>

              <View style={styles.pctRow}>
                <Text style={[styles.pctBig, { color: palette.ink }]}>
                  {progressDisplayPct}%
                </Text>
                <Text style={[styles.speedText, { color: palette.redDeep }]}>
                  {formatSpeed(progress?.speedBps || 0)}
                </Text>
              </View>

              <LinearTransferBar progress={progressFraction} />

              <View style={styles.telemetryRow}>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  {formatBytes(progress?.bytesTransferred || 0)} /{' '}
                  {formatBytes(progress?.totalBytes || 0)}
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  {progress?.etaSeconds
                    ? formatEta(progress.etaSeconds)
                    : 'Saving'}
                </Text>
              </View>

              <View style={[styles.dualBtns, { marginTop: 14 }]}>
                {onMinimize && (
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    onPress={handleMinimize}>
                    <Text style={styles.primaryPillBtnText}>
                      Minimize
                    </Text>
                  </PressScaleButton>
                )}
                <TouchableOpacity
                  style={[
                    styles.secondaryPillBtn,
                    { borderColor: palette.border, flex: onMinimize ? 1 : undefined },
                  ]}
                  onPress={handleCancel}
                  activeOpacity={0.78}>
                  <Text
                    style={[styles.secondaryPillBtnText, { color: palette.ink }]}>
                    Cancel
                  </Text>
                </TouchableOpacity>
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {/* COMPLETED */}
        {phase === 'completed' && (
          <AnimatedEntrance delay={20}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.completedTop}>
                <SuccessBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Saved to {savedFolder}
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  From {senderName || 'nearby sender'}
                  {completedDurationMs
                    ? ` · ${formatDurationMs(completedDurationMs)}`
                    : ''}
                </Text>
              </View>

              {receivedFiles.map((file, idx) => (
                <TouchableOpacity
                  key={`${file.savedUri}-${idx}`}
                  style={[
                    styles.fileRow,
                    {
                      borderTopWidth: StyleSheet.hairlineWidth,
                      borderTopColor: palette.border,
                    },
                  ]}
                  onPress={() => handleOpenFile(file)}
                  activeOpacity={0.76}>
                  <View
                    style={[
                      styles.rowIconCircle,
                      { backgroundColor: palette.redSoft },
                    ]}>
                    <FileOutlineIcon color={palette.red} size={17} />
                  </View>
                  <View style={styles.rowTextWrap}>
                    <Text
                      style={[styles.rowTitle, { color: palette.ink }]}
                      numberOfLines={1}>
                      {file.fileName}
                    </Text>
                    <Text
                      style={[styles.rowSub, { color: palette.inkSecondary }]}>
                      {getFileKindLabel(file.mimeType, file.fileName)} ·{' '}
                      {formatBytes(file.fileSize)}
                    </Text>
                  </View>
                  <View
                    style={[styles.openPill, { backgroundColor: palette.red }]}>
                    <Text style={styles.openPillText}>Open</Text>
                  </View>
                </TouchableOpacity>
              ))}

              <View style={styles.dualBtns}>
                <PressScaleButton
                  style={[
                    styles.primaryPillBtn,
                    { backgroundColor: palette.red, flex: 1 },
                  ]}
                  onPress={beginAdvertising}>
                  <Text style={styles.primaryPillBtnText}>Receive More</Text>
                </PressScaleButton>
                <TouchableOpacity
                  style={[
                    styles.secondaryPillBtn,
                    { borderColor: palette.border, paddingHorizontal: 22 },
                  ]}
                  onPress={onBack}
                  activeOpacity={0.78}>
                  <Text
                    style={[
                      styles.secondaryPillBtnText,
                      { color: palette.ink },
                    ]}>
                    Home
                  </Text>
                </TouchableOpacity>
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {/* ERROR */}
        {phase === 'error' && (
          <AnimatedEntrance delay={20}>
            <View
              style={[
                styles.card,
                {
                  backgroundColor: palette.surface,
                  borderColor: palette.redBorder,
                },
              ]}>
              <View style={styles.radarBox}>
                <ErrorBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Receive Interrupted
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  {errorMessage || 'Sender disconnected before file completion.'}
                </Text>
                <View style={styles.dualBtns}>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    onPress={beginAdvertising}>
                    <Text style={styles.primaryPillBtnText}>Listen Again</Text>
                  </PressScaleButton>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border, paddingHorizontal: 20 },
                    ]}
                    onPress={onBack}
                    activeOpacity={0.78}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Home
                    </Text>
                  </TouchableOpacity>
                </View>
              </View>
            </View>
          </AnimatedEntrance>
        )}
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  scroll: {
    paddingHorizontal: 16,
    paddingTop: 14,
    paddingBottom: 28,
    gap: 14,
  },
  topBar: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  topCircleBtn: {
    width: 38,
    height: 38,
    borderRadius: 19,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.24)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  headerCapsule: {
    height: 36,
    paddingHorizontal: 16,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.26)',
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  headerCapsuleText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  heroWrap: {
    alignItems: 'center',
    paddingTop: 16,
    paddingBottom: 14,
  },
  heroEyebrow: {
    fontSize: 13,
    fontWeight: '600',
    color: 'rgba(255,255,255,0.88)',
  },
  heroValue: {
    marginTop: 4,
    fontSize: 38,
    fontWeight: '800',
    color: '#FFFFFF',
    letterSpacing: -1,
  },
  heroPillBtn: {
    marginTop: 12,
    paddingHorizontal: 18,
    paddingVertical: 8,
    borderRadius: 20,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.28)',
  },
  heroPillText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  card: {
    borderRadius: 22,
    borderWidth: 1,
    padding: 18,
  },
  radarBox: {
    alignItems: 'center',
    paddingVertical: 10,
    gap: 10,
  },
  completedTop: {
    alignItems: 'center',
    gap: 8,
    paddingBottom: 14,
  },
  cardTitle: {
    fontSize: 18,
    fontWeight: '700',
    textAlign: 'center',
  },
  cardSub: {
    fontSize: 13,
    lineHeight: 19,
    textAlign: 'center',
  },
  cardHeaderRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    marginBottom: 8,
  },
  sectionKicker: {
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
  },
  kickerRight: {
    fontSize: 12,
    fontWeight: '700',
  },
  transferFileName: {
    fontSize: 16,
    fontWeight: '700',
    marginBottom: 10,
  },
  pctRow: {
    flexDirection: 'row',
    alignItems: 'baseline',
    justifyContent: 'space-between',
    marginBottom: 8,
  },
  pctBig: {
    fontSize: 32,
    fontWeight: '800',
    fontVariant: ['tabular-nums'],
  },
  speedText: {
    fontSize: 14,
    fontWeight: '700',
    fontVariant: ['tabular-nums'],
  },
  telemetryRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginTop: 8,
  },
  fileRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingVertical: 12,
  },
  rowIconCircle: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
  rowTextWrap: {
    flex: 1,
    gap: 2,
  },
  rowTitle: {
    fontSize: 15,
    fontWeight: '600',
  },
  rowSub: {
    fontSize: 12,
  },
  openPill: {
    paddingHorizontal: 14,
    paddingVertical: 8,
    borderRadius: 999,
  },
  openPillText: {
    fontSize: 12,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  primaryPillBtn: {
    minHeight: 46,
    paddingHorizontal: 22,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  primaryPillBtnText: {
    fontSize: 14,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  secondaryPillBtn: {
    minHeight: 44,
    paddingHorizontal: 20,
    borderRadius: 999,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  secondaryPillBtnText: {
    fontSize: 13,
    fontWeight: '700',
  },
  dualBtns: {
    flexDirection: 'row',
    gap: 10,
    width: '100%',
    marginTop: 12,
  },
});
