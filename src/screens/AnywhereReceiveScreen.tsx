import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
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
  ArrowDownIcon,
  BackArrowIcon,
  FileOutlineIcon,
  PhoneOutlineIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import {
  AnywhereProgressEvent,
  AnywhereSavedFile,
  AnywhereStateEvent,
  ThrowAnywhere,
} from '../native/ThrowAnywhere';
import { ThrowNearby } from '../native/ThrowNearby';
import { useTheme } from '../theme/brand';
import {
  formatBytes,
  formatDurationMs,
  formatEta,
  formatSpeed,
  getFileKindLabel,
} from '../utils/format';

interface AnywhereReceiveScreenProps {
  initialCode?: string | null;
  deepLinkNonce?: number;
  onBack: () => void;
  onOpenSettings: () => void;
  onTransferCompleted?: () => void;
}

function formatCodeInput(raw: string): string {
  const clean = raw
    .toUpperCase()
    .replace(/[^A-HJ-NP-Z2-9]/g, '')
    .slice(0, 8);
  if (clean.length > 4) {
    return `${clean.slice(0, 4)}-${clean.slice(4)}`;
  }
  return clean;
}

export function AnywhereReceiveScreen({
  initialCode,
  deepLinkNonce = 0,
  onBack,
  onOpenSettings,
  onTransferCompleted,
}: AnywhereReceiveScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const [codeInput, setCodeInput] = useState(
    initialCode ? formatCodeInput(initialCode) : '',
  );
  const [state, setState] = useState<AnywhereStateEvent | null>(null);
  const [progress, setProgress] = useState<AnywhereProgressEvent | null>(null);
  const [serverConfigured, setServerConfigured] = useState(true);

  const onTransferCompletedRef = useRef(onTransferCompleted);
  onTransferCompletedRef.current = onTransferCompleted;
  const recordedRef = useRef(false);
  const autoJoinedNonceRef = useRef<number>(-1);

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
      if (evt.role === 'receive') {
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
    if (!initialCode) return;
    const formatted = formatCodeInput(initialCode);
    if (formatted.replace(/-/g, '').length !== 8) return;
    setCodeInput(formatted);
    if (autoJoinedNonceRef.current !== deepLinkNonce) {
      autoJoinedNonceRef.current = deepLinkNonce;
      recordedRef.current = false;
      setProgress(null);
      ThrowAnywhere.cancelSession()
        .catch(() => {})
        .finally(() => {
          ThrowAnywhere.joinShare(formatted).catch(() => {});
        });
    }
  }, [initialCode, deepLinkNonce]);

  const phase = state?.phase || 'idle';
  const incomingFiles = state?.files || [];
  const totalBytes = useMemo(
    () => incomingFiles.reduce((s, f) => s + (f.size || 0), 0),
    [incomingFiles],
  );

  const handleJoin = async () => {
    const clean = codeInput.replace(/-/g, '');
    if (clean.length !== 8) return;
    recordedRef.current = false;
    setProgress(null);
    await ThrowAnywhere.joinShare(codeInput).catch(() => {});
  };

  const handleReset = async () => {
    await ThrowAnywhere.cancelSession().catch(() => {});
    setState(null);
    setProgress(null);
    setCodeInput('');
    recordedRef.current = false;
  };

  const handleOpenSaved = (sf: AnywhereSavedFile) => {
    ThrowNearby.openReceivedFile(sf.savedUri, sf.mimeType).catch(() => {});
  };

  const progressFraction = progress?.progress ?? 0;
  const progressPct = Math.round(progressFraction * 100);
  const canSubmitCode = codeInput.replace(/-/g, '').length === 8;

  const heroTitle =
    phase === 'awaiting_acceptance'
      ? formatBytes(totalBytes)
      : phase === 'transferring'
        ? `${progressPct}%`
        : phase === 'completed'
          ? 'Saved'
          : 'Enter Code';

  const heroEyebrow =
    state?.peerName && phase !== 'idle'
      ? `From ${state.peerName} · WebRTC P2P`
      : 'Internet P2P · 8-Char Code';

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}
        keyboardShouldPersistTaps="handled">
        <AtmosphereBackdrop height={295} />

        {/* Top Bar */}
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
            <Text style={styles.headerCapsuleText}>Anywhere · Receive</Text>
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
            <Text style={styles.heroValue} numberOfLines={1} adjustsFontSizeToFit>
              {heroTitle}
            </Text>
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
                before entering a share code.
              </Text>
              <View style={[styles.inlineChip, { backgroundColor: palette.red }]}>
                <Text style={styles.inlineChipText}>Configure Server</Text>
              </View>
            </TouchableOpacity>
          </AnimatedEntrance>
        )}

        {/* IDLE / JOINING CODE ENTRY */}
        {(phase === 'idle' || phase === 'joining') && (
          <AnimatedEntrance delay={60}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                8-CHARACTER CONNECTION CODE
              </Text>
              <TextInput
                style={[
                  styles.codeInput,
                  {
                    color: palette.ink,
                    backgroundColor: palette.surfaceAlt,
                    borderColor: canSubmitCode
                      ? palette.red
                      : palette.border,
                  },
                ]}
                value={codeInput}
                onChangeText={t => setCodeInput(formatCodeInput(t))}
                placeholder="K7M4-P9QX"
                placeholderTextColor={palette.inkSubtle}
                autoCapitalize="characters"
                autoCorrect={false}
                maxLength={9}
                returnKeyType="go"
                onSubmitEditing={handleJoin}
              />
              <Text style={[styles.helperText, { color: palette.inkSecondary }]}>
                Enter the 8-character code shown on the sender&apos;s phone
                (excludes O, 0, I, 1).
              </Text>

              <PressScaleButton
                style={[
                  styles.primaryPillBtn,
                  { backgroundColor: palette.red },
                ]}
                disabled={!canSubmitCode || phase === 'joining'}
                onPress={handleJoin}>
                {phase === 'joining' ? (
                  <ActivityIndicator size="small" color="#FFFFFF" />
                ) : (
                  <Text style={styles.primaryPillBtnText}>
                    Connect &amp; Verify Code
                  </Text>
                )}
              </PressScaleButton>
            </View>
          </AnimatedEntrance>
        )}

        {/* AWAITING EXPLICIT ACCEPTANCE */}
        {phase === 'awaiting_acceptance' && state && (
          <AnimatedEntrance delay={30}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.peerRow}>
                <View
                  style={[styles.rowIcon, { backgroundColor: palette.redSoft }]}>
                  <PhoneOutlineIcon color={palette.red} size={18} />
                </View>
                <View style={styles.rowText}>
                  <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                    INCOMING FROM
                  </Text>
                  <Text style={[styles.peerTitle, { color: palette.ink }]}>
                    {state.peerName}
                  </Text>
                </View>
              </View>

              {incomingFiles.map((f, idx) => (
                <View
                  key={`${f.name}-${idx}`}
                  style={[
                    styles.fileRow,
                    {
                      borderTopWidth: StyleSheet.hairlineWidth,
                      borderTopColor: palette.border,
                    },
                  ]}>
                  <View
                    style={[
                      styles.rowIcon,
                      { backgroundColor: palette.surfaceAlt },
                    ]}>
                    <FileOutlineIcon color={palette.ink} size={17} />
                  </View>
                  <View style={styles.rowText}>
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

              <View style={styles.dualRow}>
                <PressScaleButton
                  style={[
                    styles.primaryPillBtn,
                    { backgroundColor: palette.red, flex: 1 },
                  ]}
                  onPress={() =>
                    ThrowAnywhere.acceptIncomingTransfer().catch(() => {})
                  }>
                  <Text style={styles.primaryPillBtnText}>
                    Accept &amp; Receive
                  </Text>
                </PressScaleButton>
                <TouchableOpacity
                  style={[
                    styles.secondaryPillBtn,
                    { borderColor: palette.border, paddingHorizontal: 18 },
                  ]}
                  onPress={() =>
                    ThrowAnywhere.rejectIncomingTransfer().catch(() => {})
                  }>
                  <Text
                    style={[
                      styles.secondaryPillBtnText,
                      { color: palette.redDeep },
                    ]}>
                    Decline
                  </Text>
                </TouchableOpacity>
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
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Connecting to {state.peerName}
                </Text>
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
                    : 'RECEIVING DIRECT P2P'}
                </Text>
                <Text style={[styles.kickerRight, { color: palette.ink }]}>
                  ICE · {state?.iceState || 'CONNECTED'}
                </Text>
              </View>

              <Text
                style={[styles.transferFile, { color: palette.ink }]}
                numberOfLines={1}>
                {progress?.fileName || incomingFiles[0]?.name || 'Receiving...'}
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
                  {formatBytes(progress?.totalBytes || totalBytes)}
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  {progress?.etaSeconds
                    ? formatEta(progress.etaSeconds)
                    : 'Saving'}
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
        {phase === 'completed' && state && (
          <AnimatedEntrance delay={20}>
            <View
              style={[
                styles.card,
                { backgroundColor: palette.surface, borderColor: palette.border },
              ]}>
              <View style={styles.centeredBox}>
                <SuccessBadge />
                <Text style={[styles.cardTitle, { color: palette.ink }]}>
                  Saved to Downloads/THROW
                </Text>
                <Text style={[styles.cardSub, { color: palette.inkSecondary }]}>
                  SHA-256 verified from {state.peerName}
                  {state.durationMs
                    ? ` · ${formatDurationMs(state.durationMs)}`
                    : ''}
                </Text>
              </View>

              {state.savedFiles.map((sf, idx) => (
                <TouchableOpacity
                  key={`${sf.savedUri}-${idx}`}
                  style={[
                    styles.fileRow,
                    {
                      borderTopWidth: StyleSheet.hairlineWidth,
                      borderTopColor: palette.border,
                    },
                  ]}
                  onPress={() => handleOpenSaved(sf)}
                  activeOpacity={0.76}>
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
                      {sf.fileName}
                    </Text>
                    <Text
                      style={[styles.rowSub, { color: palette.inkSecondary }]}>
                      {getFileKindLabel(sf.mimeType, sf.fileName)} ·{' '}
                      {formatBytes(sf.fileSize)}
                    </Text>
                  </View>
                  <View
                    style={[styles.openPill, { backgroundColor: palette.red }]}>
                    <Text style={styles.openPillText}>Open</Text>
                  </View>
                </TouchableOpacity>
              ))}

              <View style={styles.dualRow}>
                <PressScaleButton
                  style={[
                    styles.primaryPillBtn,
                    { backgroundColor: palette.red, flex: 1 },
                  ]}
                  onPress={handleReset}>
                  <Text style={styles.primaryPillBtnText}>Receive Another</Text>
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
                  Connection Failed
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
                    onPress={handleReset}>
                    <Text style={styles.primaryPillBtnText}>Try Another Code</Text>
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
  sectionKicker: {
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
  },
  codeInput: {
    height: 58,
    borderRadius: 16,
    borderWidth: 1.5,
    paddingHorizontal: 16,
    fontSize: 26,
    fontWeight: '800',
    letterSpacing: 3,
    textAlign: 'center',
  },
  helperText: {
    fontSize: 12,
    lineHeight: 17,
    textAlign: 'center',
  },
  primaryPillBtn: {
    minHeight: 46,
    paddingHorizontal: 20,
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
  peerRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingBottom: 4,
  },
  peerTitle: {
    fontSize: 17,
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
  dualRow: {
    flexDirection: 'row',
    gap: 10,
    width: '100%',
    marginTop: 6,
  },
  cardHeaderRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  kickerRight: {
    fontSize: 12,
    fontWeight: '700',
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
});
