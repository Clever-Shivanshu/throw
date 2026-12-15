import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator,
  ScrollView,
  Share,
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
  PulseLiveDot,
  PulseRadar,
  SuccessBadge,
} from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import {
  ArrowUpIcon,
  BackArrowIcon,
  FileOutlineIcon,
  PhoneOutlineIcon,
  PlusIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import {
  AnywhereProgressEvent,
  AnywhereStateEvent,
  ThrowAnywhere,
} from '../native/ThrowAnywhere';
import { PickedFile, ThrowNearby } from '../native/ThrowNearby';
import { useTheme } from '../theme/brand';
import {
  formatBytes,
  formatDurationMs,
  formatEta,
  formatSpeed,
  getFileKindLabel,
} from '../utils/format';

interface AnywhereSendScreenProps {
  onBack: () => void;
  onOpenSettings: () => void;
  onTransferCompleted?: () => void;
}

function formatCountdown(expiresAtMs: number): string {
  if (!expiresAtMs) return '';
  const diff = Math.max(0, Math.floor((expiresAtMs - Date.now()) / 1000));
  const m = Math.floor(diff / 60);
  const s = diff % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

export function AnywhereSendScreen({
  onBack,
  onOpenSettings,
  onTransferCompleted,
}: AnywhereSendScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const [selectedFiles, setSelectedFiles] = useState<PickedFile[]>([]);
  const [state, setState] = useState<AnywhereStateEvent | null>(null);
  const [progress, setProgress] = useState<AnywhereProgressEvent | null>(null);
  const [picking, setPicking] = useState(false);
  const [copied, setCopied] = useState(false);
  const [serverConfigured, setServerConfigured] = useState(true);
  const [countdown, setCountdown] = useState('');

  const onTransferCompletedRef = useRef(onTransferCompleted);
  onTransferCompletedRef.current = onTransferCompleted;
  const recordedRef = useRef(false);

  const totalSize = useMemo(
    () => selectedFiles.reduce((s, f) => s + (f.size || 0), 0),
    [selectedFiles],
  );

  useEffect(() => {
    ThrowAnywhere.getConfig()
      .then(cfg => {
        setServerConfigured(Boolean(cfg.serverUrl && cfg.serverUrl.trim()));
      })
      .catch(() => {});

    const s1 = ThrowAnywhere.onStateChange(evt => {
      setState(evt);
      if (evt.phase === 'completed' && !recordedRef.current) {
        recordedRef.current = true;
        onTransferCompletedRef.current?.();
      }
    });
    const s2 = ThrowAnywhere.onProgress(evt => {
      if (evt.role === 'send') {
        setProgress(evt);
      }
    });

    return () => {
      s1.remove();
      s2.remove();
      ThrowAnywhere.cancelSession().catch(() => {});
    };
  }, []);

  useEffect(() => {
    if (!state?.expiresAtMs) {
      setCountdown('');
      return;
    }
    setCountdown(formatCountdown(state.expiresAtMs));
    const timer = setInterval(() => {
      setCountdown(formatCountdown(state.expiresAtMs));
    }, 1000);
    return () => clearInterval(timer);
  }, [state?.expiresAtMs]);

  const phase = state?.phase || 'idle';

  const handlePickFiles = async () => {
    setPicking(true);
    try {
      const files = await ThrowNearby.pickFiles();
      if (files && files.length > 0) {
        setSelectedFiles(files);
        setProgress(null);
        recordedRef.current = false;
        if (state && phase !== 'idle') {
          await ThrowAnywhere.cancelSession().catch(() => {});
          setState(null);
        }
      }
    } catch {
      // Cancelled
    } finally {
      setPicking(false);
    }
  };

  const handleCreateShare = async () => {
    if (selectedFiles.length === 0) return;
    recordedRef.current = false;
    setProgress(null);
    await ThrowAnywhere.createShare(selectedFiles).catch(() => {});
  };

  const handleCopyCode = async () => {
    if (!state?.code) return;
    await ThrowAnywhere.copyText(state.code).catch(() => {});
    setCopied(true);
    setTimeout(() => setCopied(false), 1800);
  };

  const handleShareCode = async () => {
    if (!state?.code) return;
    const httpsJoin = `https://throwsb.vercel.app/join/${state.code}`;
    await Share.share({
      message: `Receive my files on THROW Anywhere:\n${httpsJoin}\n\nCode: ${state.code}`,
    }).catch(() => {});
  };

  const handleReset = async () => {
    await ThrowAnywhere.cancelSession().catch(() => {});
    setState(null);
    setProgress(null);
    setSelectedFiles([]);
    recordedRef.current = false;
  };

  const progressFraction = progress?.progress ?? 0;
  const progressPct = Math.round(progressFraction * 100);

  const heroTitle =
    phase === 'waiting_for_peer'
      ? formatBytes(totalSize) || 'Ready'
      : phase === 'transferring'
        ? `${progressPct}%`
        : phase === 'completed'
          ? 'Sent'
          : selectedFiles.length > 0
            ? formatBytes(totalSize)
            : 'Send Far';

  const heroEyebrow =
    state?.peerName && phase !== 'idle'
      ? `Peer · ${state.peerName}`
      : selectedFiles.length > 0
        ? `${selectedFiles.length} ${selectedFiles.length === 1 ? 'file' : 'files'} · E2EE WebRTC`
        : 'Internet P2P · 8-Char Code';

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={295} />

        {/* Header */}
        <View style={styles.topBar}>
          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={onBack}
            activeOpacity={0.8}
            accessibilityLabel="Back">
            <BackArrowIcon color="#FFFFFF" size={18} />
          </TouchableOpacity>

          <View style={styles.headerCapsule}>
            <PulseLiveDot color="#FFFFFF" size={6} active={phase !== 'idle'} />
            <Text style={styles.headerCapsuleText}>Anywhere · Send</Text>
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

        {/* Hero */}
        <AnimatedEntrance delay={20}>
          <View style={styles.heroWrap}>
            <Text style={styles.heroEyebrow} numberOfLines={1}>
              {heroEyebrow}
            </Text>
            <Text
              style={[
                styles.heroValue,
                phase === 'waiting_for_peer' && styles.heroCodeValue,
              ]}
              numberOfLines={1}
              adjustsFontSizeToFit>
              {heroTitle}
            </Text>

            {phase === 'waiting_for_peer' && countdown ? (
              <Text style={styles.heroTimer}>
                Expires in {countdown} · Single-use code
              </Text>
            ) : null}
          </View>
        </AnimatedEntrance>

        {!serverConfigured && (
          <AnimatedEntrance delay={40}>
            <TouchableOpacity
              style={[
                styles.card,
                {
                  backgroundColor: palette.redSoft,
                  borderColor: palette.redBorder,
                },
              ]}
              onPress={onOpenSettings}
              activeOpacity={0.8}>
              <Text style={[styles.cardTitle, { color: palette.ink }]}>
                Signaling Server Required
              </Text>
              <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                Set your Hostinger Node.js URL in Settings → THROW Anywhere
                before creating global share codes.
              </Text>
              <View style={[styles.inlineChip, { backgroundColor: palette.red }]}>
                <Text style={styles.inlineChipText}>Configure Server</Text>
              </View>
            </TouchableOpacity>
          </AnimatedEntrance>
        )}

        {/* IDLE / PICK PHASE */}
        {(phase === 'idle' || phase === 'creating') && (
          <AnimatedEntrance delay={60}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              {selectedFiles.length === 0 ? (
                <View style={styles.centeredBox}>
                  <View
                    style={[
                      styles.iconLg,
                      { backgroundColor: palette.redSoft },
                    ]}>
                    <PlusIcon color={palette.red} size={24} />
                  </View>
                  <Text style={[styles.cardTitle, { color: palette.ink }]}>
                    Pick files to send anywhere
                  </Text>
                  <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                    Direct encrypted WebRTC transfer across Wi-Fi and mobile
                    data using a single-use 8-character code.
                  </Text>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red },
                    ]}
                    disabled={picking}
                    onPress={handlePickFiles}>
                    <Text style={styles.primaryPillBtnText}>
                      {picking ? 'Opening picker...' : 'Select Files'}
                    </Text>
                  </PressScaleButton>
                </View>
              ) : (
                <>
                  <View style={styles.cardHeaderRow}>
                    <Text
                      style={[
                        styles.sectionKicker,
                        { color: palette.inkSecondary },
                      ]}>
                      SELECTED FILES
                    </Text>
                    <TouchableOpacity onPress={handlePickFiles}>
                      <Text
                        style={[styles.linkAction, { color: palette.redDeep }]}>
                        Change
                      </Text>
                    </TouchableOpacity>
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
                          styles.rowIcon,
                          { backgroundColor: palette.redSoft },
                        ]}>
                        <FileOutlineIcon color={palette.red} size={17} />
                      </View>
                      <View style={styles.rowText}>
                        <Text
                          style={[styles.rowTitle, { color: palette.ink }]}
                          numberOfLines={1}>
                          {f.name}
                        </Text>
                        <Text
                          style={[
                            styles.rowSub,
                            { color: palette.inkSecondary },
                          ]}>
                          {getFileKindLabel(f.mimeType, f.name)}
                        </Text>
                      </View>
                      <Text style={[styles.rowMeta, { color: palette.ink }]}>
                        {formatBytes(f.size)}
                      </Text>
                    </View>
                  ))}

                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, marginTop: 10 },
                    ]}
                    disabled={phase === 'creating'}
                    onPress={handleCreateShare}>
                    {phase === 'creating' ? (
                      <ActivityIndicator size="small" color="#FFFFFF" />
                    ) : (
                      <Text style={styles.primaryPillBtnText}>
                        Create Share Code
                      </Text>
                    )}
                  </PressScaleButton>
                </>
              )}
            </View>
          </AnimatedEntrance>
        )}

        {/* WAITING FOR RECEIVER (CLEAN SINGLE CODE + EQUAL COPY/SHARE + RADAR) */}
        {phase === 'waiting_for_peer' && state && (
          <AnimatedEntrance delay={40}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.codeBox}>
                <Text
                  style={[styles.sectionKicker, { color: palette.redDeep }]}>
                  CONNECTION CODE
                </Text>
                <Text style={[styles.bigCode, { color: palette.ink }]}>
                  {state.code}
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  Share this link or enter the code on the receiving device
                </Text>
                <View style={styles.codeActions}>
                  <PressScaleButton
                    containerStyle={styles.flexOne}
                    style={[
                      styles.codeActionBtn,
                      { backgroundColor: palette.red },
                    ]}
                    onPress={handleCopyCode}>
                    <Text style={styles.primaryPillBtnText}>
                      {copied ? 'Copied!' : 'Copy Code'}
                    </Text>
                  </PressScaleButton>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      styles.flexOne,
                      { borderColor: palette.border },
                    ]}
                    onPress={handleShareCode}
                    activeOpacity={0.78}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Share Link
                    </Text>
                  </TouchableOpacity>
                </View>
              </View>

              <View
                style={[styles.waitBox, { borderTopColor: palette.border }]}>
                <PulseRadar size={88} />
                <Text style={[styles.rowTitle, { color: palette.ink }]}>
                  Waiting for receiver...
                </Text>
                {selectedFiles.length > 0 && (
                  <View
                    style={[
                      styles.fileSummaryPill,
                      {
                        backgroundColor: palette.surfaceAlt,
                        borderColor: palette.border,
                      },
                    ]}>
                    <FileOutlineIcon color={palette.redDeep} size={14} />
                    <Text
                      style={[
                        styles.rowSub,
                        { color: palette.inkSecondary, maxWidth: 220 },
                      ]}
                      numberOfLines={1}>
                      {selectedFiles.length === 1
                        ? selectedFiles[0].name
                        : `${selectedFiles.length} files queued`}
                    </Text>
                  </View>
                )}
                <View style={styles.dualRow}>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      styles.flexOne,
                      { borderColor: palette.border },
                    ]}
                    onPress={() =>
                      ThrowAnywhere.renewSession().catch(() => {})
                    }>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Extend (+10m)
                    </Text>
                  </TouchableOpacity>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      styles.flexOne,
                      { borderColor: palette.border },
                    ]}
                    onPress={handleReset}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.redDeep },
                      ]}>
                      Cancel
                    </Text>
                  </TouchableOpacity>
                </View>
              </View>
            </View>
          </AnimatedEntrance>
        )}

        {/* CONNECTING */}
        {phase === 'connecting' && state && (
          <AnimatedEntrance delay={30}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.centeredBox}>
                <PulseRadar size={110} />
                <View style={styles.peerTag}>
                  <PhoneOutlineIcon color={palette.red} size={16} />
                  <Text style={[styles.rowTitle, { color: palette.ink }]}>
                    {state.peerName || 'Receiver joined'}
                  </Text>
                </View>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  {state.statusMessage} (ICE: {state.iceState})
                </Text>
                <TouchableOpacity
                  style={[
                    styles.secondaryPillBtn,
                    { borderColor: palette.border, marginTop: 6 },
                  ]}
                  onPress={handleReset}>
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

        {/* TRANSFERRING / VERIFYING */}
        {(phase === 'transferring' || phase === 'verifying') && (
          <AnimatedEntrance delay={20}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.cardHeaderRow}>
                <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                  {phase === 'verifying'
                    ? 'VERIFYING SHA-256'
                    : 'WEBRTC DIRECT STREAM'}
                </Text>
                <Text style={[styles.kickerRight, { color: palette.ink }]}>
                  ICE · {state?.iceState || 'CONNECTED'}
                </Text>
              </View>

              <Text
                style={[styles.transferFile, { color: palette.ink }]}
                numberOfLines={1}>
                {progress?.fileName || selectedFiles[0]?.name || 'Streaming...'}
              </Text>

              <View style={styles.pctRow}>
                <Text style={[styles.pctBig, { color: palette.ink }]}>
                  {phase === 'verifying' ? '100%' : `${progressPct}%`}
                </Text>
                <Text style={[styles.speedText, { color: palette.redDeep }]}>
                  {formatSpeed(progress?.speedBps || 0)}
                </Text>
              </View>

              <LinearTransferBar
                progress={phase === 'verifying' ? 1 : progressFraction}
              />

              <View style={styles.telemetryRow}>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  {formatBytes(progress?.bytesTransferred || 0)} /{' '}
                  {formatBytes(progress?.totalBytes || totalSize)}
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  {progress?.etaSeconds
                    ? formatEta(progress.etaSeconds)
                    : 'Encrypted DTLS'}
                </Text>
              </View>

              <TouchableOpacity
                style={[
                  styles.secondaryPillBtn,
                  { borderColor: palette.border, marginTop: 14 },
                ]}
                onPress={handleReset}>
                <Text
                  style={[styles.secondaryPillBtnText, { color: palette.ink }]}>
                  Cancel Transfer
                </Text>
              </TouchableOpacity>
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
              <View style={styles.centeredBox}>
                <SuccessBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Delivered &amp; Verified
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  SHA-256 verified by {state?.peerName || 'receiver'} (
                  {formatBytes(totalSize)}
                  {state?.durationMs
                    ? ` in ${formatDurationMs(state.durationMs)}`
                    : ''}
                  ).
                </Text>
                <View style={styles.dualRow}>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    onPress={handleReset}>
                    <Text style={styles.primaryPillBtnText}>Send More</Text>
                  </PressScaleButton>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border, paddingHorizontal: 22 },
                    ]}
                    onPress={onBack}>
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
              <View style={styles.centeredBox}>
                <ErrorBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Anywhere Share Stopped
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  {state?.errorMessage || 'Unable to complete transfer.'}
                </Text>
                <View style={styles.dualRow}>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    onPress={handleCreateShare}>
                    <Text style={styles.primaryPillBtnText}>Retry</Text>
                  </PressScaleButton>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border, paddingHorizontal: 18 },
                    ]}
                    onPress={onOpenSettings}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Settings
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
    paddingBottom: 30,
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
    gap: 7,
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
  heroCodeValue: {
    fontSize: 32,
    letterSpacing: 3,
  },
  heroTimerPill: {
    marginTop: 10,
    paddingHorizontal: 14,
    paddingVertical: 5,
    borderRadius: 999,
    backgroundColor: 'rgba(255,255,255,0.18)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.28)',
  },
  heroTimer: {
    fontSize: 12,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  card: {
    borderRadius: 22,
    borderWidth: 1,
    padding: 18,
    gap: 10,
  },
  centeredBox: {
    alignItems: 'center',
    gap: 10,
    paddingVertical: 6,
  },
  iconLg: {
    width: 56,
    height: 56,
    borderRadius: 28,
    alignItems: 'center',
    justifyContent: 'center',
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
  inlineChip: {
    alignSelf: 'center',
    paddingHorizontal: 18,
    paddingVertical: 9,
    borderRadius: 999,
    marginTop: 4,
  },
  inlineChipText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  cardHeaderRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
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
    paddingVertical: 10,
  },
  rowIcon: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
  rowText: {
    flex: 1,
    gap: 2,
  },
  rowTitle: {
    fontSize: 14,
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
  primaryPillBtn: {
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
    paddingHorizontal: 16,
    borderRadius: 999,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  secondaryPillBtnText: {
    fontSize: 13,
    fontWeight: '700',
  },
  codeBox: {
    alignItems: 'center',
    gap: 10,
    paddingBottom: 12,
  },
  bigCode: {
    fontSize: 34,
    fontWeight: '800',
    letterSpacing: 3.5,
  },
  codeActions: {
    flexDirection: 'row',
    gap: 10,
    width: '100%',
    marginTop: 4,
  },
  codeActionBtn: {
    minHeight: 44,
    paddingHorizontal: 16,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    width: '100%',
  },
  flexOne: {
    flex: 1,
  },
  fileSummaryPill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    paddingHorizontal: 12,
    paddingVertical: 6,
    borderRadius: 999,
    borderWidth: 1,
  },
  waitBox: {
    borderTopWidth: StyleSheet.hairlineWidth,
    paddingTop: 14,
    alignItems: 'center',
    gap: 8,
  },
  dualRow: {
    flexDirection: 'row',
    gap: 10,
    width: '100%',
    marginTop: 4,
  },
  peerTag: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  transferFile: {
    fontSize: 16,
    fontWeight: '700',
  },
  pctRow: {
    flexDirection: 'row',
    alignItems: 'baseline',
    justifyContent: 'space-between',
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
  },
});
