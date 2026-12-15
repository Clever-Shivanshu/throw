import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator,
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
  ArrowUpIcon,
  BackArrowIcon,
  FileOutlineIcon,
  PhoneOutlineIcon,
  PlusIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import {
  BandwidthQuality,
  DiscoveredDevice,
  EnvironmentStatus,
  NearbyStateEvent,
  PickedFile,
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

interface SendScreenProps {
  envStatus: EnvironmentStatus | null;
  onRefreshEnv: () => void;
  onBack: () => void;
  onMinimize?: () => void;
  onTransferCompleted?: () => void;
}

type SendPhase =
  | 'pick'
  | 'discovering'
  | 'connecting'
  | 'transferring'
  | 'completed'
  | 'error';

export function SendScreen({
  envStatus,
  onRefreshEnv,
  onBack,
  onMinimize,
  onTransferCompleted,
}: SendScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const [phase, setPhase] = useState<SendPhase>('pick');
  const [selectedFiles, setSelectedFiles] = useState<PickedFile[]>([]);
  const [devices, setDevices] = useState<DiscoveredDevice[]>([]);
  const [targetDevice, setTargetDevice] = useState<DiscoveredDevice | null>(null);
  const [statusMessage, setStatusMessage] = useState('Pick files to throw offline');
  const [errorMessage, setErrorMessage] = useState('');
  const [progress, setProgress] = useState<TransferProgressEvent | null>(null);
  const [completedDurationMs, setCompletedDurationMs] = useState<number | undefined>();
  const [bandwidth, setBandwidth] = useState<BandwidthQuality>('unknown');
  const [picking, setPicking] = useState(false);

  const ready = isEnvironmentReady(envStatus);
  const onTransferCompletedRef = useRef(onTransferCompleted);
  onTransferCompletedRef.current = onTransferCompleted;
  const recordedCompletionRef = useRef(false);
  const keepAliveOnUnmountRef = useRef(false);

  const totalSize = useMemo(
    () => selectedFiles.reduce((acc, f) => acc + (f.size || 0), 0),
    [selectedFiles],
  );

  useEffect(() => {
    ThrowNearby.getActiveSessionState()
      .then(snap => {
        if (snap && snap.role === 'send' && snap.state !== 'idle') {
          if (snap.selectedFiles && snap.selectedFiles.length > 0) {
            setSelectedFiles(snap.selectedFiles);
          }
          if (snap.peerName) {
            setTargetDevice({ endpointId: '', deviceName: snap.peerName });
          }
          if (snap.bandwidth) {
            setBandwidth(snap.bandwidth);
          }
          if (snap.progress) {
            setProgress(snap.progress);
          }
          if (snap.state === 'discovering') {
            setPhase('discovering');
            setStatusMessage('Searching nearby receivers...');
          } else if (snap.state === 'connecting' || snap.state === 'connected') {
            setPhase('connecting');
            setStatusMessage(`Connecting to ${snap.peerName || 'receiver'}...`);
          } else if (snap.state === 'transferring' || snap.state === 'verifying') {
            setPhase('transferring');
            setStatusMessage('Transferring directly...');
          }
        }
      })
      .catch(() => {});

    const subs = [
      ThrowNearby.onDeviceFound(device => {
        setDevices(prev => {
          const exists = prev.some(d => d.endpointId === device.endpointId);
          return exists
            ? prev.map(d => (d.endpointId === device.endpointId ? device : d))
            : [...prev, device];
        });
      }),
      ThrowNearby.onDeviceLost(evt => {
        setDevices(prev => prev.filter(d => d.endpointId !== evt.endpointId));
      }),
      ThrowNearby.onBandwidthChanged(evt => {
        setBandwidth(evt.quality);
      }),
      ThrowNearby.onTransferProgress(evt => {
        if (evt.role === 'send') {
          setProgress(evt);
          setPhase('transferring');
        }
      }),
      ThrowNearby.onStateChange((evt: NearbyStateEvent) => {
        switch (evt.state) {
          case 'discovering':
            setPhase('discovering');
            setStatusMessage(evt.message || 'Searching nearby devices...');
            break;
          case 'connecting':
          case 'connected':
            setPhase('connecting');
            setStatusMessage(
              evt.message ||
                `Connecting to ${evt.deviceName || 'receiver'}...`,
            );
            break;
          case 'transferring':
            setPhase('transferring');
            setStatusMessage(evt.message || 'Transferring directly...');
            break;
          case 'completed':
            setPhase('completed');
            setCompletedDurationMs(evt.durationMs);
            setStatusMessage(evt.message || 'All files delivered');
            if (!recordedCompletionRef.current) {
              recordedCompletionRef.current = true;
              onTransferCompletedRef.current?.();
            }
            break;
          case 'error':
            setPhase('error');
            setErrorMessage(
              evt.message || 'Connection lost before transfer finished.',
            );
            break;
          default:
            break;
        }
      }),
    ];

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

  const handlePickFiles = async () => {
    setPicking(true);
    try {
      const files = await ThrowNearby.pickFiles();
      if (files && files.length > 0) {
        setSelectedFiles(files);
        setErrorMessage('');
        recordedCompletionRef.current = false;
        setProgress(null);
        setCompletedDurationMs(undefined);
        setDevices([]);
        setPhase('discovering');
        setStatusMessage('Searching nearby THROW receivers...');
        await ThrowNearby.startDiscovery();
      }
    } catch (err: any) {
      setErrorMessage(err?.message || 'Could not select files.');
      setPhase('error');
    } finally {
      setPicking(false);
    }
  };

  const handleRefreshDiscovery = async () => {
    setDevices([]);
    setPhase('discovering');
    setStatusMessage('Scanning nearby THROW devices...');
    try {
      await ThrowNearby.stopDiscovery().catch(() => {});
      await ThrowNearby.startDiscovery();
    } catch (err: any) {
      setPhase('error');
      setErrorMessage(err?.message || 'Could not start nearby scan.');
    }
  };

  const handleSendToDevice = async (device: DiscoveredDevice) => {
    if (selectedFiles.length === 0) return;
    recordedCompletionRef.current = false;
    setTargetDevice(device);
    setProgress(null);
    setCompletedDurationMs(undefined);
    setBandwidth('unknown');
    setErrorMessage('');
    setPhase('connecting');
    setStatusMessage(`Connecting to ${device.deviceName}...`);
    try {
      await ThrowNearby.sendFilesToDevice(
        device.endpointId,
        device.deviceName,
        selectedFiles,
      );
    } catch (err: any) {
      setPhase('error');
      setErrorMessage(err?.message || 'Transfer interrupted.');
    }
  };

  const handleCancel = async () => {
    await ThrowNearby.cancelTransfer().catch(() => {});
    setPhase(selectedFiles.length > 0 ? 'discovering' : 'pick');
    if (selectedFiles.length > 0) {
      ThrowNearby.startDiscovery().catch(() => {});
    }
  };

  const handleSendMore = () => {
    recordedCompletionRef.current = false;
    setSelectedFiles([]);
    setDevices([]);
    setTargetDevice(null);
    setProgress(null);
    setCompletedDurationMs(undefined);
    setErrorMessage('');
    setPhase('pick');
    setStatusMessage('Pick files to throw offline');
    ThrowNearby.stopAll().catch(() => {});
  };

  const heroHeadline =
    selectedFiles.length > 0
      ? formatBytes(totalSize)
      : ready
        ? 'Select Files'
        : 'Radios Off';

  const heroEyebrow =
    selectedFiles.length > 0
      ? `${selectedFiles.length} ${selectedFiles.length === 1 ? 'file' : 'files'} selected`
      : 'Direct Wi-Fi P2P';

  const progressFraction = progress?.progress ?? 0;
  const progressDisplayPct = Math.round(progressFraction * 100);
  const bwLabel =
    bandwidth === 'high'
      ? 'High-Speed Wi-Fi'
      : bandwidth === 'medium'
        ? 'Local Wi-Fi'
        : bandwidth === 'low'
          ? 'Bluetooth'
          : 'Local P2P';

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
            <ArrowUpIcon color="#FFFFFF" size={14} />
            <Text style={styles.headerCapsuleText}>Send Offline</Text>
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

        {/* Centered Hero — No duplicate Choose button during pick phase */}
        <AnimatedEntrance delay={20}>
          <View style={styles.heroWrap}>
            <Text style={styles.heroEyebrow}>{heroEyebrow}</Text>
            <Text style={styles.heroValue} numberOfLines={1} adjustsFontSizeToFit>
              {heroHeadline}
            </Text>

            {selectedFiles.length > 0 &&
              phase !== 'transferring' &&
              phase !== 'completed' && (
                <TouchableOpacity
                  style={styles.heroPillBtn}
                  onPress={handlePickFiles}
                  disabled={picking}
                  activeOpacity={0.82}>
                  <Text style={styles.heroPillText}>
                    {picking ? 'Opening Picker...' : 'Change Files'}
                  </Text>
                </TouchableOpacity>
              )}
          </View>
        </AnimatedEntrance>

        {envStatus && (
          <EnvironmentBanner status={envStatus} onRefresh={onRefreshEnv} />
        )}

        {/* PICK CARD */}
        {phase === 'pick' && (
          <AnimatedEntrance delay={60}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.emptyCardInner}>
                <View
                  style={[
                    styles.circleIconLg,
                    { backgroundColor: palette.redSoft },
                  ]}>
                  <PlusIcon color={palette.red} size={24} />
                </View>
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Pick photos, 4K videos, or PDFs
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  Full-quality files stream directly over encrypted local Wi-Fi
                  with zero internet or compression.
                </Text>
                <PressScaleButton
                  style={[
                    styles.primaryPillBtn,
                    { backgroundColor: palette.red },
                  ]}
                  onPress={handlePickFiles}
                  disabled={picking}>
                  <Text style={styles.primaryPillBtnText}>
                    {picking ? 'Opening picker...' : 'Select Files to Throw'}
                  </Text>
                </PressScaleButton>
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {/* SELECTED FILES SUMMARY */}
        {selectedFiles.length > 0 && phase !== 'completed' && (
          <AnimatedEntrance delay={40}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.cardHeaderRow}>
                <Text
                  style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
                  SELECTED QUEUE
                </Text>
                <Text style={[styles.kickerRight, { color: palette.redDeep }]}>
                  {selectedFiles.length} items · {formatBytes(totalSize)}
                </Text>
              </View>

              {selectedFiles.slice(0, 4).map((f, idx) => (
                <View
                  key={`${f.uri}-${idx}`}
                  style={[
                    styles.fileRow,
                    idx > 0 && {
                      borderTopWidth: StyleSheet.hairlineWidth,
                      borderTopColor: palette.border,
                    },
                  ]}>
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
                      {f.name}
                    </Text>
                    <Text
                      style={[styles.rowSub, { color: palette.inkSecondary }]}>
                      {getFileKindLabel(f.mimeType, f.name)}
                    </Text>
                  </View>
                  <Text style={[styles.rowMeta, { color: palette.ink }]}>
                    {formatBytes(f.size)}
                  </Text>
                </View>
              ))}
              {selectedFiles.length > 4 && (
                <Text style={[styles.moreHint, { color: palette.inkSubtle }]}>
                  +{selectedFiles.length - 4} more files queued
                </Text>
              )}
            </View>
          </AnimatedEntrance>
        )}

        {/* DISCOVERY LIST CARD */}
        {phase === 'discovering' && (
          <AnimatedEntrance delay={70}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.cardHeaderRow}>
                <Text
                  style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
                  NEARBY RECEIVERS
                </Text>
                <TouchableOpacity onPress={handleRefreshDiscovery}>
                  <Text style={[styles.linkAction, { color: palette.redDeep }]}>
                    Rescan
                  </Text>
                </TouchableOpacity>
              </View>

              {devices.length === 0 ? (
                <View style={styles.radarBox}>
                  <PulseRadar size={104} />
                  <Text style={[styles.radarTitle, { color: palette.ink }]}>
                    Searching nearby phones...
                  </Text>
                  <Text
                    style={[styles.radarSub, { color: palette.inkSecondary }]}>
                    Ask the other person to open THROW and tap Receive.
                  </Text>
                </View>
              ) : (
                devices.map((dev, idx) => (
                  <TouchableOpacity
                    key={dev.endpointId}
                    style={[
                      styles.deviceRow,
                      idx > 0 && {
                        borderTopWidth: StyleSheet.hairlineWidth,
                        borderTopColor: palette.border,
                      },
                    ]}
                    onPress={() => handleSendToDevice(dev)}
                    activeOpacity={0.78}>
                    <View
                      style={[
                        styles.rowIconCircle,
                        { backgroundColor: palette.surfaceAlt },
                      ]}>
                      <PhoneOutlineIcon color={palette.ink} size={18} />
                    </View>
                    <View style={styles.rowTextWrap}>
                      <Text
                        style={[styles.rowTitle, { color: palette.ink }]}
                        numberOfLines={1}>
                        {dev.deviceName || 'Android Device'}
                      </Text>
                      <Text
                        style={[styles.rowSub, { color: palette.inkSecondary }]}>
                        Tap to throw directly
                      </Text>
                    </View>
                    <View
                      style={[styles.throwChip, { backgroundColor: palette.red }]}>
                      <Text style={styles.throwChipText}>Throw</Text>
                    </View>
                  </TouchableOpacity>
                ))
              )}
            </View>
          </AnimatedEntrance>
        )}

        {/* CONNECTING CARD */}
        {phase === 'connecting' && (
          <AnimatedEntrance delay={40}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.radarBox}>
                <PulseRadar size={112} />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  {statusMessage}
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  Opening high-speed Wi-Fi Direct channel with{' '}
                  {targetDevice?.deviceName || 'receiver'}...
                </Text>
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
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {/* TRANSFERRING CARD */}
        {phase === 'transferring' && (
          <AnimatedEntrance delay={30}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.cardHeaderRow}>
                <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                  THROWING DIRECTLY
                </Text>
                <Text style={[styles.kickerRight, { color: palette.ink }]}>
                  {bwLabel}
                </Text>
              </View>

              <Text
                style={[styles.transferFileName, { color: palette.ink }]}
                numberOfLines={1}>
                {progress?.fileName ||
                  selectedFiles[0]?.name ||
                  'Sending file...'}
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
                  {formatBytes(progress?.totalBytes || totalSize)}
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  {progress?.etaSeconds
                    ? formatEta(progress.etaSeconds)
                    : 'Active'}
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

        {/* COMPLETED CARD */}
        {phase === 'completed' && (
          <AnimatedEntrance delay={20}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.emptyCardInner}>
                <SuccessBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Thrown Successfully
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  Delivered {selectedFiles.length}{' '}
                  {selectedFiles.length === 1 ? 'file' : 'files'} (
                  {formatBytes(totalSize)}) to{' '}
                  {targetDevice?.deviceName || 'receiver'}
                  {completedDurationMs
                    ? ` in ${formatDurationMs(completedDurationMs)}`
                    : ''}
                  .
                </Text>
                <View style={styles.dualBtns}>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    onPress={handleSendMore}>
                    <Text style={styles.primaryPillBtnText}>Send More</Text>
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
            </View>
          </AnimatedEntrance>
        )}

        {/* ERROR CARD */}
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
              <View style={styles.emptyCardInner}>
                <ErrorBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Transfer Stopped
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  {errorMessage || 'Connection interrupted before completion.'}
                </Text>
                <View style={styles.dualBtns}>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    onPress={handleRefreshDiscovery}>
                    <Text style={styles.primaryPillBtnText}>Scan Again</Text>
                  </PressScaleButton>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border, paddingHorizontal: 20 },
                    ]}
                    onPress={handleSendMore}
                    activeOpacity={0.78}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Reset
                    </Text>
                  </TouchableOpacity>
                </View>
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {picking && (
          <View style={styles.pickingRow}>
            <ActivityIndicator size="small" color={palette.red} />
            <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
              Reading file metadata...
            </Text>
          </View>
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
  emptyCardInner: {
    alignItems: 'center',
    gap: 10,
    paddingVertical: 8,
  },
  circleIconLg: {
    width: 56,
    height: 56,
    borderRadius: 28,
    alignItems: 'center',
    justifyContent: 'center',
    marginBottom: 4,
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
  primaryPillBtn: {
    marginTop: 6,
    minHeight: 46,
    paddingHorizontal: 22,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    width: '100%',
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
  linkAction: {
    fontSize: 13,
    fontWeight: '700',
  },
  fileRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingVertical: 11,
  },
  deviceRow: {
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
  rowMeta: {
    fontSize: 13,
    fontWeight: '700',
    fontVariant: ['tabular-nums'],
  },
  moreHint: {
    fontSize: 12,
    textAlign: 'center',
    marginTop: 4,
  },
  radarBox: {
    alignItems: 'center',
    paddingVertical: 12,
    gap: 8,
  },
  radarTitle: {
    fontSize: 16,
    fontWeight: '700',
    marginTop: 6,
  },
  radarSub: {
    fontSize: 13,
    textAlign: 'center',
  },
  throwChip: {
    paddingHorizontal: 14,
    paddingVertical: 8,
    borderRadius: 999,
  },
  throwChipText: {
    fontSize: 12,
    fontWeight: '700',
    color: '#FFFFFF',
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
  dualBtns: {
    flexDirection: 'row',
    gap: 10,
    width: '100%',
    marginTop: 6,
  },
  pickingRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 8,
  },
});
