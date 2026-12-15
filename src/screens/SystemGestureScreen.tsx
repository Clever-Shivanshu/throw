import React, { useEffect, useState } from 'react';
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
  LinearTransferBar,
  PressScaleButton,
  PulseLiveDot,
} from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import {
  ArrowDownIcon,
  ArrowUpIcon,
  BackArrowIcon,
  CatEarsGlyph,
  PhoneOutlineIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import {
  SystemGestureState,
  ThrowSystemGesture,
} from '../native/ThrowSystemGesture';
import { useTheme } from '../theme/brand';

interface SystemGestureScreenProps {
  onBack: () => void;
  onOpenSettings: () => void;
  onAirStateChange?: (active: boolean) => void;
}

export function SystemGestureScreen({
  onBack,
  onOpenSettings,
  onAirStateChange,
}: SystemGestureScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const [state, setState] = useState<SystemGestureState | null>(null);
  const [busy, setBusy] = useState(false);

  const refreshState = async () => {
    try {
      const next = await ThrowSystemGesture.getState();
      setState(next);
      onAirStateChange?.(Boolean(next.serviceRunning));
    } catch {
      // Ignore transient bridge reads
    }
  };

  useEffect(() => {
    refreshState();
    const sub = ThrowSystemGesture.onStateChange(next => {
      setState(next);
      onAirStateChange?.(Boolean(next.serviceRunning));
    });
    return () => sub.remove();
  }, []);

  const isRunning = Boolean(state?.serviceRunning);
  const sessionPhase = state?.sessionPhase || 'standby';
  const candidates = state?.candidates || [];

  const handleToggleAirMode = async () => {
    setBusy(true);
    try {
      if (isRunning) {
        await ThrowSystemGesture.stopGestureMode();
        await ThrowSystemGesture.restoreRadiosAfterGestureMode().catch(() => {});
      } else {
        await ThrowSystemGesture.requestGestureSharePermissions();
        await ThrowSystemGesture.prepareRadiosForGestureMode().catch(() => {});
        await ThrowSystemGesture.startGestureMode();
      }
      await refreshState();
    } finally {
      setBusy(false);
    }
  };

  const progressPct = Math.round((state?.progress ?? 0) * 100);

  const statusLabel = (() => {
    switch (sessionPhase) {
      case 'identifying':
        return 'Identifying screen media...';
      case 'discovering':
        return 'Searching nearby receivers...';
      case 'select_receiver':
        return 'Choose a receiver below';
      case 'advertising':
        return 'Waiting for sender throw...';
      case 'connecting':
        return 'Opening encrypted P2P channel...';
      case 'transferring':
      case 'saving':
        return `Transferring · ${progressPct}%`;
      case 'completed':
        return 'Air transfer finished';
      case 'error':
        return state?.statusMessage || 'Air transfer stopped';
      default:
        return isRunning
          ? 'Detector active across Gallery, Drive, YouTube & Spotify'
          : 'Enable Air Mode to transfer seamlessly with hand gestures';
    }
  })();

  const missingSetup =
    state !== null &&
    (!state.hasCameraPermission ||
      !state.hasOverlayPermission ||
      !state.hasMediaPermission ||
      !state.hasAccessibilityEnabled);

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={310} />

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
            <CatEarsGlyph color="#FFFFFF" size={14} />
            <Text style={styles.headerCapsuleText}>Air Gesture Share</Text>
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
            <View style={styles.eyebrowRow}>
              <PulseLiveDot
                color="#FFFFFF"
                size={6}
                active={isRunning}
              />
              <Text style={styles.heroEyebrow}>Zero-Tap Hand Detector</Text>
            </View>
            <Text style={styles.heroValue} numberOfLines={1} adjustsFontSizeToFit>
              {isRunning ? 'Air Active' : 'Air Standby'}
            </Text>

            <PressScaleButton
              style={[
                styles.heroMainBtn,
                {
                  backgroundColor: isRunning
                    ? 'rgba(255,255,255,0.22)'
                    : palette.white,
                  borderWidth: 1,
                  borderColor: isRunning
                    ? 'rgba(255,255,255,0.34)'
                    : 'transparent',
                },
              ]}
              disabled={busy}
              onPress={handleToggleAirMode}>
              {busy ? (
                <ActivityIndicator
                  size="small"
                  color={isRunning ? '#FFFFFF' : palette.red}
                />
              ) : (
                <Text
                  style={[
                    styles.heroMainBtnText,
                    { color: isRunning ? '#FFFFFF' : palette.red },
                  ]}>
                  {isRunning ? 'Turn Off Air Mode' : 'Turn On Air Mode'}
                </Text>
              )}
            </PressScaleButton>

            <Text style={styles.heroHint} numberOfLines={2}>
              {statusLabel}
            </Text>
          </View>
        </AnimatedEntrance>

        {/* LIVE SESSION CARD (Only appears when an actual gesture session is active) */}
        {sessionPhase !== 'standby' && (
          <AnimatedEntrance delay={40}>
            <View
              style={[
                styles.card,
                {
                  backgroundColor: palette.surface,
                  borderColor:
                    sessionPhase === 'error'
                      ? palette.redBorder
                      : palette.border,
                },
              ]}>
              <View style={styles.cardHeaderRow}>
                <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                  ACTIVE TRANSFER · {sessionPhase.toUpperCase()}
                </Text>
                <TouchableOpacity
                  onPress={() =>
                    ThrowSystemGesture.cancelActiveSession().catch(() => {})
                  }>
                  <Text
                    style={[styles.linkAction, { color: palette.inkSecondary }]}>
                    Dismiss
                  </Text>
                </TouchableOpacity>
              </View>

              <Text style={[styles.sessionTitle, { color: palette.ink }]}>
                {state?.statusMessage || statusLabel}
              </Text>

              {(sessionPhase === 'identifying' ||
                sessionPhase === 'transferring' ||
                sessionPhase === 'saving') && (
                <View style={styles.progressWrap}>
                  <LinearTransferBar progress={state?.progress ?? 0.12} />
                  <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                    {progressPct}% · {state?.peerDeviceName || 'Local Wi-Fi'}
                  </Text>
                </View>
              )}

              {candidates.length > 0 && sessionPhase === 'select_receiver' && (
                <View style={styles.candidateList}>
                  {candidates.map(cand => (
                    <TouchableOpacity
                      key={cand.endpointId}
                      style={[
                        styles.candidateRow,
                        {
                          backgroundColor: palette.surfaceAlt,
                          borderColor: palette.border,
                        },
                      ]}
                      onPress={() =>
                        ThrowSystemGesture.selectReceiverCandidate(
                          cand.endpointId,
                        ).catch(() => {})
                      }>
                      <PhoneOutlineIcon color={palette.red} size={18} />
                      <Text
                        style={[
                          styles.rowTitle,
                          { color: palette.ink, flex: 1 },
                        ]}>
                        {cand.deviceName}
                      </Text>
                      <View
                        style={[
                          styles.sendPill,
                          { backgroundColor: palette.red },
                        ]}>
                        <Text style={styles.sendPillText}>Send</Text>
                      </View>
                    </TouchableOpacity>
                  ))}
                </View>
              )}

              {sessionPhase === 'completed' && state?.savedUri ? (
                <PressScaleButton
                  style={[
                    styles.primaryPillBtn,
                    { backgroundColor: palette.red },
                  ]}
                  onPress={() =>
                    ThrowSystemGesture.openSavedTarget(state.savedUri).catch(
                      () => {},
                    )
                  }>
                  <Text style={styles.primaryPillBtnText}>
                    Open Received Item
                  </Text>
                </PressScaleButton>
              ) : null}
            </View>
          </AnimatedEntrance>
        )}

        {/* PRODUCTION HOW-IT-WORKS CARD */}
        <AnimatedEntrance delay={80}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            <Text style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
              HOW TO USE AIR GESTURES
            </Text>

            <View style={styles.guideRow}>
              <View
                style={[styles.guideCircle, { backgroundColor: palette.redSoft }]}>
                <ArrowUpIcon color={palette.red} size={17} />
              </View>
              <View style={styles.rowTextWrap}>
                <Text style={[styles.rowTitle, { color: palette.ink }]}>
                  Open → Close Palm to Send
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  Show an open palm facing the front camera, then close your
                  fist while viewing any photo, video, Drive PDF, YouTube
                  Short, or Spotify song.
                </Text>
              </View>
            </View>

            <View
              style={[
                styles.guideRow,
                styles.guideDivider,
                { borderTopColor: palette.border },
              ]}>
              <View
                style={[
                  styles.guideCircle,
                  { backgroundColor: palette.surfaceAlt },
                ]}>
                <ArrowDownIcon color={palette.ink} size={17} />
              </View>
              <View style={styles.rowTextWrap}>
                <Text style={[styles.rowTitle, { color: palette.ink }]}>
                  Closed → Open Palm to Receive
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  On the second phone, show a closed fist and open your hand to
                  catch the incoming transfer directly over local Wi-Fi.
                </Text>
              </View>
            </View>
          </View>
        </AnimatedEntrance>

        {/* ONLY SHOWN WHEN REQUIRED PERMISSIONS ARE MISSING */}
        {missingSetup && (
          <AnimatedEntrance delay={120}>
            <TouchableOpacity
              style={[
                styles.card,
                styles.setupBanner,
                {
                  backgroundColor: palette.redSoft,
                  borderColor: palette.redBorder,
                },
              ]}
              onPress={onOpenSettings}
              activeOpacity={0.78}>
              <View style={styles.rowTextWrap}>
                <Text style={[styles.rowTitle, { color: palette.ink }]}>
                  Finish Air Share Permissions
                </Text>
                <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                  Camera, Overlay &amp; Accessibility setup is managed in
                  Settings.
                </Text>
              </View>
              <Text style={[styles.linkAction, { color: palette.redDeep }]}>
                Settings ›
              </Text>
            </TouchableOpacity>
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
    paddingHorizontal: 14,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.22)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.28)',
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
    paddingTop: 18,
    paddingBottom: 14,
  },
  eyebrowRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 7,
  },
  heroEyebrow: {
    fontSize: 13,
    fontWeight: '600',
    color: 'rgba(255,255,255,0.88)',
  },
  heroValue: {
    marginTop: 6,
    fontSize: 42,
    fontWeight: '800',
    color: '#FFFFFF',
    letterSpacing: -1.1,
  },
  heroMainBtn: {
    marginTop: 16,
    minHeight: 46,
    paddingHorizontal: 26,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  heroMainBtnText: {
    fontSize: 14,
    fontWeight: '700',
  },
  heroHint: {
    marginTop: 12,
    fontSize: 12,
    fontWeight: '600',
    color: 'rgba(255,255,255,0.82)',
    textAlign: 'center',
    paddingHorizontal: 16,
  },
  card: {
    borderRadius: 22,
    borderWidth: 1,
    padding: 18,
    gap: 12,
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
  linkAction: {
    fontSize: 13,
    fontWeight: '700',
  },
  sessionTitle: {
    fontSize: 15,
    fontWeight: '600',
  },
  progressWrap: {
    gap: 8,
  },
  candidateList: {
    gap: 8,
  },
  candidateRow: {
    minHeight: 48,
    borderRadius: 14,
    borderWidth: 1,
    paddingHorizontal: 12,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  sendPill: {
    paddingHorizontal: 14,
    paddingVertical: 7,
    borderRadius: 999,
  },
  sendPillText: {
    fontSize: 12,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  primaryPillBtn: {
    minHeight: 44,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  primaryPillBtnText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  guideRow: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 12,
    paddingTop: 2,
  },
  guideDivider: {
    borderTopWidth: StyleSheet.hairlineWidth,
    paddingTop: 14,
  },
  guideCircle: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
  rowTextWrap: {
    flex: 1,
    gap: 3,
  },
  rowTitle: {
    fontSize: 15,
    fontWeight: '600',
  },
  rowSub: {
    fontSize: 12,
    lineHeight: 18,
  },
  setupBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
});
