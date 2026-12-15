import React, { useEffect, useState } from 'react';
import {
  ScrollView,
  StyleSheet,
  Text,
  TouchableOpacity,
  View,
} from 'react-native';
import Animated, {
  Easing,
  FadeIn,
  interpolateColor,
  useAnimatedStyle,
  useSharedValue,
  withSpring,
  withTiming,
} from 'react-native-reanimated';
import {
  AnimatedEntrance,
  PressScaleButton,
  PulseLiveDot,
} from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import { isEnvironmentReady } from '../components/EnvironmentBanner';
import {
  AirWaveIcon,
  ArrowDownIcon,
  ArrowUpIcon,
  CatBrandMark,
  ClockIcon,
  SlidersIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import {
  ActiveNearbySessionState,
  EnvironmentStatus,
  TransferHistoryItem,
} from '../native/ThrowNearby';
import {
  AccentMode,
  BLUE_DARK_PALETTE,
  BLUE_LIGHT_PALETTE,
  DARK_PALETTE,
  LIGHT_PALETTE,
  useTheme,
} from '../theme/brand';
import { formatBytes } from '../utils/format';

interface HomeScreenProps {
  mode: AccentMode;
  onChangeMode: (mode: AccentMode) => void;
  envStatus: EnvironmentStatus | null;
  airShareActive?: boolean;
  anywhereConfigured?: boolean;
  backgroundTransfer?: ActiveNearbySessionState | null;
  onResumeTransfer?: (role: 'send' | 'receive') => void;
  historyItems?: TransferHistoryItem[];
  onRefreshEnv: () => void;
  onTriggerRadiosPopup: () => void;
  onSelectSend: () => void;
  onSelectReceive: () => void;
  onSelectAnywhereSend: () => void;
  onSelectAnywhereReceive: () => void;
  onSelectSystemGesture: () => void;
  onOpenHistory: () => void;
  onOpenSettings: () => void;
  onOpenHistoryItem?: (item: TransferHistoryItem) => void;
}

function formatTimeShort(ts: number): string {
  if (!ts) return '';
  const d = new Date(ts);
  const hh = `${d.getHours()}`.padStart(2, '0');
  const mm = `${d.getMinutes()}`.padStart(2, '0');
  return `${hh}:${mm}`;
}

export function HomeScreen({
  mode,
  onChangeMode,
  envStatus,
  airShareActive = false,
  anywhereConfigured = false,
  backgroundTransfer = null,
  onResumeTransfer,
  historyItems = [],
  onRefreshEnv,
  onTriggerRadiosPopup,
  onSelectSend,
  onSelectReceive,
  onSelectAnywhereSend,
  onSelectAnywhereReceive,
  onSelectSystemGesture,
  onOpenHistory,
  onOpenSettings,
  onOpenHistoryItem,
}: HomeScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const isAnywhere = mode === 'anywhere';
  const [tabWidth, setTabWidth] = useState(112);

  const modeAnim = useSharedValue(isAnywhere ? 1 : 0);
  const contentOffset = useSharedValue(0);
  const contentOpacity = useSharedValue(1);

  useEffect(() => {
    const target = isAnywhere ? 1 : 0;
    modeAnim.value = withSpring(target, {
      damping: 19,
      stiffness: 210,
      mass: 0.85,
    });
    contentOffset.value = isAnywhere ? 18 : -18;
    contentOpacity.value = 0.25;
    contentOffset.value = withTiming(0, {
      duration: 280,
      easing: Easing.out(Easing.cubic),
    });
    contentOpacity.value = withTiming(1, {
      duration: 260,
      easing: Easing.out(Easing.cubic),
    });
  }, [isAnywhere, modeAnim, contentOffset, contentOpacity]);

  const redAccent = palette.isDark ? DARK_PALETTE.red : LIGHT_PALETTE.red;
  const blueAccent = palette.isDark
    ? BLUE_DARK_PALETTE.red
    : BLUE_LIGHT_PALETTE.red;

  const sliderStyle = useAnimatedStyle(() => ({
    transform: [{ translateX: modeAnim.value * 122 }],
    width: 118,
  }));

  const sendCircleAnimStyle = useAnimatedStyle(() => ({
    backgroundColor: interpolateColor(
      modeAnim.value,
      [0, 1],
      [redAccent, blueAccent],
    ),
  }));

  const nearbyTextStyle = useAnimatedStyle(() => ({
    color: interpolateColor(
      modeAnim.value,
      [0, 0.55],
      [redAccent, 'rgba(255,255,255,0.92)'],
    ),
  }));

  const anywhereTextStyle = useAnimatedStyle(() => ({
    color: interpolateColor(
      modeAnim.value,
      [0.45, 1],
      ['rgba(255,255,255,0.92)', blueAccent],
    ),
  }));

  const contentTransitionStyle = useAnimatedStyle(() => ({
    opacity: contentOpacity.value,
    transform: [{ translateX: contentOffset.value }],
  }));

  const ready = isEnvironmentReady(envStatus);
  const deviceName = envStatus?.deviceName || 'This device';
  const btOn = envStatus?.bluetoothEnabled ?? false;
  const wifiOn = envStatus?.wifiEnabled ?? false;
  const hotspotOn = envStatus?.hotspotActive ?? false;

  const pillText = isAnywhere
    ? anywhereConfigured
      ? 'THROW · ANYWHERE'
      : 'SERVER NOT SET'
    : !envStatus
      ? 'THROW · CHECKING'
      : !ready
        ? !btOn || !wifiOn
          ? 'RADIOS OFF'
          : 'NEEDS ACCESS'
        : airShareActive
          ? 'AIR SHARE LIVE'
          : hotspotOn
            ? 'HOTSPOT P2P'
            : 'THROW · P2P';

  const heroTitle = isAnywhere
    ? anywhereConfigured
      ? 'Far Away'
      : 'Setup URL'
    : !ready
      ? 'Radios Off'
      : airShareActive
        ? 'Air Live'
        : 'Ready';

  const heroEyebrow = isAnywhere
    ? `${deviceName} · Global WebRTC`
    : `${deviceName} · Direct Wi-Fi`;

  const heroPillText = isAnywhere
    ? anywhereConfigured
      ? '8-Char Encrypted P2P'
      : 'Set Signaling URL'
    : !ready
      ? 'Enable Wi-Fi & BT'
      : airShareActive
        ? 'Air Mode · ON'
        : 'Offline Encrypted';

  const quickCircleBg = palette.isDark
    ? 'rgba(255,255,255,0.14)'
    : palette.surface;
  const quickCircleBorder = palette.isDark
    ? 'rgba(255,255,255,0.12)'
    : palette.border;
  const quickIconColor = palette.isDark ? '#FFFFFF' : palette.ink;

  const modeFilteredHistory = isAnywhere
    ? historyItems.filter(i => i.viaAnywhere)
    : historyItems.filter(i => !i.viaAnywhere);
  const recentPreview = modeFilteredHistory.slice(0, 3);

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={385} />

        {/* Top Bar */}
        <View style={styles.topBar}>
          <TouchableOpacity
            style={styles.avatarCircle}
            onPress={onOpenSettings}
            activeOpacity={0.82}
            accessibilityLabel="Device Settings">
            <CatBrandMark size={26} />
            {airShareActive && (
              <View
                style={[
                  styles.avatarDot,
                  { backgroundColor: palette.red, borderColor: '#FFFFFF' },
                ]}
              />
            )}
          </TouchableOpacity>

          <View style={styles.centerPillWrap}>
            <PressScaleButton
              style={styles.statusCapsulePill}
              onPress={
                isAnywhere
                  ? anywhereConfigured
                    ? onOpenSettings
                    : onOpenSettings
                  : ready
                    ? onRefreshEnv
                    : onTriggerRadiosPopup
              }>
              <PulseLiveDot
                color={
                  isAnywhere
                    ? anywhereConfigured
                      ? '#FFFFFF'
                      : '#FFD166'
                    : ready
                      ? '#FFFFFF'
                      : '#FFD166'
                }
                size={7}
                active={isAnywhere ? anywhereConfigured : ready || airShareActive}
              />
              <Text style={styles.statusCapsuleText} numberOfLines={1}>
                {pillText}
              </Text>
            </PressScaleButton>
          </View>

          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={toggleTheme}
            activeOpacity={0.8}
            accessibilityLabel="Toggle Light or Dark mode">
            <ThemeModeIcon
              isDark={palette.isDark}
              color="#FFFFFF"
              size={16}
            />
          </TouchableOpacity>

          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={onOpenSettings}
            activeOpacity={0.8}
            accessibilityLabel="Open Settings">
            <SlidersIcon color="#FFFFFF" size={16} />
          </TouchableOpacity>
        </View>

        {/* Top Segmented Tabs: Nearby (Red) vs Far Away (Blue) */}
        <View style={styles.topTabsWrap}>
          <View style={styles.topTabsTrack}>
            <Animated.View
              pointerEvents="none"
              style={[styles.topTabIndicator, sliderStyle]}
            />
            <TouchableOpacity
              style={styles.topTabBtn}
              onPress={() => onChangeMode('nearby')}
              activeOpacity={0.85}>
              <Animated.Text style={[styles.topTabText, nearbyTextStyle]}>
                Nearby
              </Animated.Text>
            </TouchableOpacity>

            <TouchableOpacity
              style={styles.topTabBtn}
              onPress={() => onChangeMode('anywhere')}
              activeOpacity={0.85}>
              <Animated.Text style={[styles.topTabText, anywhereTextStyle]}>
                Far Away
              </Animated.Text>
            </TouchableOpacity>
          </View>
        </View>

        {/* Centered Hero + Actions (Animated Smooth Mode Switch) */}
        <Animated.View style={contentTransitionStyle}>
          <View style={styles.heroWrap}>
            <Text style={styles.heroEyebrow} numberOfLines={1}>
              {heroEyebrow}
            </Text>
            <Text style={styles.heroValue} numberOfLines={1} adjustsFontSizeToFit>
              {heroTitle}
            </Text>

            <PressScaleButton
              style={styles.heroCapsule}
              onPress={
                isAnywhere
                  ? anywhereConfigured
                    ? onSelectAnywhereSend
                    : onOpenSettings
                  : ready
                    ? onSelectSystemGesture
                    : onTriggerRadiosPopup
              }>
              <Text style={styles.heroCapsuleText}>{heroPillText}</Text>
            </PressScaleButton>
          </View>

          {/* Circular Quick Actions */}
          <View style={styles.actionsRow}>
            <TouchableOpacity
              style={styles.actionCol}
              onPress={isAnywhere ? onSelectAnywhereSend : onSelectSend}
              activeOpacity={0.78}>
              <Animated.View
                style={[
                  styles.actionCircle,
                  sendCircleAnimStyle,
                  { borderColor: 'rgba(255,255,255,0.26)' },
                ]}>
                <ArrowUpIcon color="#FFFFFF" size={22} />
              </Animated.View>
              <Text style={[styles.actionLabel, { color: palette.ink }]}>
                Send
              </Text>
            </TouchableOpacity>

            <TouchableOpacity
              style={styles.actionCol}
              onPress={isAnywhere ? onSelectAnywhereReceive : onSelectReceive}
              activeOpacity={0.78}>
              <View
                style={[
                  styles.actionCircle,
                  {
                    backgroundColor: quickCircleBg,
                    borderColor: quickCircleBorder,
                  },
                ]}>
                <ArrowDownIcon color={quickIconColor} size={22} />
              </View>
              <Text style={[styles.actionLabel, { color: palette.ink }]}>
                Receive
              </Text>
            </TouchableOpacity>

            {!isAnywhere && (
              <Animated.View entering={FadeIn.duration(220)} style={styles.actionCol}>
                <TouchableOpacity
                  style={styles.actionColFull}
                  onPress={onSelectSystemGesture}
                  activeOpacity={0.78}>
                  <View
                    style={[
                      styles.actionCircle,
                      {
                        backgroundColor: airShareActive
                          ? palette.redSoft
                          : quickCircleBg,
                        borderColor: airShareActive
                          ? palette.red
                          : quickCircleBorder,
                      },
                    ]}>
                    <AirWaveIcon
                      color={airShareActive ? palette.red : quickIconColor}
                      size={22}
                    />
                  </View>
                  <Text style={[styles.actionLabel, { color: palette.ink }]}>
                    Air
                  </Text>
                </TouchableOpacity>
              </Animated.View>
            )}

            <TouchableOpacity
              style={styles.actionCol}
              onPress={onOpenHistory}
              activeOpacity={0.78}>
              <View
                style={[
                  styles.actionCircle,
                  {
                    backgroundColor: quickCircleBg,
                    borderColor: quickCircleBorder,
                  },
                ]}>
                <ClockIcon color={quickIconColor} size={21} />
              </View>
              <Text style={[styles.actionLabel, { color: palette.ink }]}>
                History
              </Text>
            </TouchableOpacity>
          </View>
        </Animated.View>

        {/* Active Background Transfer Banner (Tap to Reopen) */}
        {backgroundTransfer &&
          backgroundTransfer.role !== 'idle' &&
          backgroundTransfer.state !== 'idle' &&
          backgroundTransfer.state !== 'completed' &&
          backgroundTransfer.state !== 'error' && (
            <AnimatedEntrance delay={40}>
              <TouchableOpacity
                style={[
                  styles.bgBanner,
                  {
                    backgroundColor: palette.redSoft,
                    borderColor: palette.redBorder,
                  },
                ]}
                onPress={() =>
                  onResumeTransfer?.(
                    backgroundTransfer.role === 'receive' ? 'receive' : 'send',
                  )
                }
                activeOpacity={0.82}>
                <PulseLiveDot color={palette.red} size={8} active />
                <View style={styles.bgBannerText}>
                  <Text
                    style={[styles.txTitle, { color: palette.ink }]}
                    numberOfLines={1}>
                    {backgroundTransfer.state === 'transferring' &&
                    backgroundTransfer.progress
                      ? `${
                          backgroundTransfer.role === 'send'
                            ? 'Sending'
                            : 'Receiving'
                        } ${Math.round(
                          backgroundTransfer.progress.progress * 100,
                        )}% · ${backgroundTransfer.progress.fileName || 'File'}`
                      : backgroundTransfer.role === 'receive'
                        ? 'Receiving in background'
                        : 'Sending in background'}
                  </Text>
                  <Text
                    style={[styles.txSub, { color: palette.inkSecondary }]}
                    numberOfLines={1}>
                    {backgroundTransfer.peerName
                      ? `Peer: ${backgroundTransfer.peerName} · Tap to open`
                      : 'Running in background · Tap to open'}
                  </Text>
                </View>
                <Text style={[styles.seeAllLink, { color: palette.redDeep }]}>
                  Open
                </Text>
              </TouchableOpacity>
            </AnimatedEntrance>
          )}

        {/* Single Recent Transfers Card */}
        <AnimatedEntrance delay={120}>
          <View
            style={[
              styles.mainCard,
              {
                backgroundColor: palette.surface,
                borderColor: palette.border,
              },
            ]}>
            <View style={styles.cardHeaderRow}>
              <Text
                style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
                {isAnywhere ? 'FAR AWAY TRANSFERS' : 'RECENT TRANSFERS'}
              </Text>
              {historyItems.length > 0 && (
                <TouchableOpacity onPress={onOpenHistory}>
                  <Text style={[styles.seeAllLink, { color: palette.redDeep }]}>
                    See all
                  </Text>
                </TouchableOpacity>
              )}
            </View>

            {recentPreview.length > 0 ? (
              recentPreview.map((item, idx) => {
                const isSent = item.direction === 'sent';
                const canOpen =
                  !isSent && Boolean(item.uri && onOpenHistoryItem);
                return (
                  <TouchableOpacity
                    key={`${item.id}-${idx}`}
                    style={[
                      styles.txRow,
                      idx > 0 && {
                        borderTopWidth: StyleSheet.hairlineWidth,
                        borderTopColor: palette.border,
                      },
                    ]}
                    disabled={!canOpen}
                    onPress={() => canOpen && onOpenHistoryItem?.(item)}
                    activeOpacity={0.75}>
                    <View
                      style={[
                        styles.txIconCircle,
                        {
                          backgroundColor: isSent
                            ? palette.redSoft
                            : palette.surfaceAlt,
                        },
                      ]}>
                      {isSent ? (
                        <ArrowUpIcon color={palette.red} size={16} />
                      ) : (
                        <ArrowDownIcon color={palette.ink} size={16} />
                      )}
                    </View>

                    <View style={styles.txInfo}>
                      <Text
                        style={[styles.txTitle, { color: palette.ink }]}
                        numberOfLines={1}>
                        {item.title}
                      </Text>
                      <Text
                        style={[styles.txSub, { color: palette.inkSecondary }]}
                        numberOfLines={1}>
                        {formatTimeShort(item.timestampMs)} · {item.subtitle}
                        {item.viaAir ? ' · Air' : ''}
                        {item.viaAnywhere ? ' · Anywhere' : ''}
                      </Text>
                    </View>

                    <View style={styles.txRight}>
                      <Text
                        style={[
                          styles.txSize,
                          {
                            color: isSent ? palette.ink : palette.redDeep,
                          },
                        ]}>
                        {item.size > 1
                          ? `${isSent ? '-' : '+'}${formatBytes(item.size)}`
                          : 'Link'}
                      </Text>
                      <Text style={[styles.txTag, { color: palette.inkSubtle }]}>
                        {isSent ? 'Sent' : canOpen ? 'Open' : 'Saved'}
                      </Text>
                    </View>
                  </TouchableOpacity>
                );
              })
            ) : (
              <View style={styles.emptyCard}>
                <Text style={[styles.emptyTitle, { color: palette.ink }]}>
                  {isAnywhere ? 'Share across any network' : 'No transfers yet'}
                </Text>
                <Text
                  style={[styles.emptySub, { color: palette.inkSecondary }]}>
                  {isAnywhere
                    ? 'Send or receive files globally with an 8-character code over encrypted WebRTC.'
                    : 'Sent and received files will appear here automatically.'}
                </Text>
              </View>
            )}
          </View>
        </AnimatedEntrance>
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {
    flex: 1,
  },
  scroll: {
    paddingHorizontal: 16,
    paddingTop: 14,
    paddingBottom: 28,
  },
  topBar: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  avatarCircle: {
    width: 38,
    height: 38,
    borderRadius: 19,
    backgroundColor: '#FFFFFF',
    alignItems: 'center',
    justifyContent: 'center',
  },
  avatarDot: {
    position: 'absolute',
    top: -1,
    right: -1,
    width: 10,
    height: 10,
    borderRadius: 5,
    borderWidth: 2,
  },
  centerPillWrap: {
    flex: 1,
    alignItems: 'center',
  },
  statusCapsulePill: {
    height: 34,
    borderRadius: 17,
    backgroundColor: 'rgba(255,255,255,0.20)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.32)',
    paddingHorizontal: 14,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 7,
  },
  statusCapsuleText: {
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 0.7,
    color: '#FFFFFF',
  },
  topCircleBtn: {
    width: 38,
    height: 38,
    borderRadius: 19,
    backgroundColor: 'rgba(255,255,255,0.20)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.24)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  topTabsWrap: {
    alignItems: 'center',
    marginTop: 16,
  },
  topTabsTrack: {
    position: 'relative',
    flexDirection: 'row',
    padding: 4,
    borderRadius: 999,
    backgroundColor: 'rgba(255,255,255,0.18)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.24)',
    gap: 4,
  },
  topTabIndicator: {
    position: 'absolute',
    top: 4,
    bottom: 4,
    left: 4,
    borderRadius: 999,
    backgroundColor: '#FFFFFF',
  },
  topTabBtn: {
    width: 118,
    paddingVertical: 8,
    borderRadius: 999,
    alignItems: 'center',
    zIndex: 1,
  },
  topTabText: {
    fontSize: 13,
    fontWeight: '700',
    color: 'rgba(255,255,255,0.92)',
  },
  heroWrap: {
    alignItems: 'center',
    paddingTop: 22,
    paddingBottom: 24,
  },
  heroEyebrow: {
    fontSize: 13,
    fontWeight: '600',
    color: 'rgba(255,255,255,0.88)',
    letterSpacing: 0.2,
  },
  heroValue: {
    marginTop: 6,
    fontSize: 44,
    fontWeight: '800',
    color: '#FFFFFF',
    letterSpacing: -1.2,
  },
  heroCapsule: {
    marginTop: 14,
    paddingHorizontal: 18,
    paddingVertical: 8,
    borderRadius: 999,
    backgroundColor: 'rgba(255,255,255,0.20)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.30)',
  },
  heroCapsuleText: {
    fontSize: 12,
    fontWeight: '700',
    letterSpacing: 0.3,
    color: '#FFFFFF',
  },
  actionsRow: {
    flexDirection: 'row',
    justifyContent: 'space-around',
    paddingHorizontal: 6,
    marginBottom: 22,
  },
  actionCol: {
    flex: 1,
    alignItems: 'center',
    gap: 8,
  },
  actionColFull: {
    alignItems: 'center',
    gap: 8,
  },
  actionCircle: {
    width: 56,
    height: 56,
    borderRadius: 28,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  actionLabel: {
    fontSize: 12,
    fontWeight: '600',
  },
  mainCard: {
    borderRadius: 22,
    borderWidth: 1,
    paddingHorizontal: 16,
    paddingTop: 14,
    paddingBottom: 8,
  },
  cardHeaderRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    marginBottom: 4,
  },
  sectionKicker: {
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
  },
  seeAllLink: {
    fontSize: 13,
    fontWeight: '700',
  },
  txRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingVertical: 13,
  },
  txIconCircle: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
  txInfo: {
    flex: 1,
    gap: 3,
  },
  txTitle: {
    fontSize: 14,
    fontWeight: '600',
  },
  txSub: {
    fontSize: 12,
  },
  txRight: {
    alignItems: 'flex-end',
    gap: 2,
  },
  txSize: {
    fontSize: 13,
    fontWeight: '700',
    fontVariant: ['tabular-nums'],
  },
  txTag: {
    fontSize: 11,
    fontWeight: '500',
  },
  emptyCard: {
    paddingVertical: 20,
    alignItems: 'center',
    gap: 4,
  },
  emptyTitle: {
    fontSize: 14,
    fontWeight: '700',
  },
  emptySub: {
    fontSize: 12,
    textAlign: 'center',
    paddingHorizontal: 8,
  },
  bgBanner: {
    borderRadius: 18,
    borderWidth: 1,
    paddingHorizontal: 14,
    paddingVertical: 12,
    marginBottom: 14,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  bgBannerText: {
    flex: 1,
    gap: 2,
  },
});
