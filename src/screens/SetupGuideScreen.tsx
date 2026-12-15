import React, { useEffect, useState } from 'react';
import {
  ActivityIndicator,
  ScrollView,
  StyleSheet,
  Text,
  TouchableOpacity,
  View,
} from 'react-native';
import { PressScaleButton } from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import {
  BackArrowIcon,
  CatBrandMark,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import { EnvironmentStatus, ThrowNearby } from '../native/ThrowNearby';
import {
  SystemGestureState,
  ThrowSystemGesture,
} from '../native/ThrowSystemGesture';
import { useTheme } from '../theme/brand';

interface SetupGuideScreenProps {
  envStatus: EnvironmentStatus | null;
  onRefreshEnv: () => void;
  onDone: () => void;
}

export function SetupGuideScreen({
  envStatus,
  onRefreshEnv,
  onDone,
}: SetupGuideScreenProps) {
  const { palette, toggleTheme } = useTheme();
  const [gestureState, setGestureState] = useState<SystemGestureState | null>(
    null,
  );
  const [busyStep, setBusyStep] = useState<string | null>(null);
  const [showRestrictedHelp, setShowRestrictedHelp] = useState(false);

  const refreshAll = async () => {
    onRefreshEnv();
    try {
      const next = await ThrowSystemGesture.getState();
      setGestureState(next);
    } catch {
      // Ignore transient bridge errors
    }
  };

  useEffect(() => {
    refreshAll();
    const sub = ThrowSystemGesture.onStateChange(next => {
      setGestureState(next);
    });
    return () => sub.remove();
  }, []);

  const handleGrantCore = async () => {
    setBusyStep('core');
    try {
      await ThrowNearby.requestRequiredPermissions().catch(() => {});
      await ThrowNearby.ensureRadiosEnabledWithPopups().catch(() => {});
      await ThrowSystemGesture.requestGestureSharePermissions().catch(() => {});
      await refreshAll();
    } finally {
      setBusyStep(null);
    }
  };

  const nearbyPermsOk = Boolean(envStatus?.permissionsGranted);
  const radiosOk = Boolean(
    envStatus?.bluetoothEnabled && envStatus?.wifiEnabled,
  );
  const cameraOk = Boolean(gestureState?.hasCameraPermission);
  const overlayOk = Boolean(gestureState?.hasOverlayPermission);
  const allFilesOk = Boolean(gestureState?.hasAllFilesPermission);
  const a11yOk = Boolean(gestureState?.hasAccessibilityEnabled);

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={300} />
        {/* Top Bar */}
        <View style={styles.topBar}>
          <TouchableOpacity
            style={styles.topCircleBtn}
            onPress={onDone}
            activeOpacity={0.8}
            accessibilityLabel="Close setup">
            <BackArrowIcon color="#FFFFFF" size={18} />
          </TouchableOpacity>

          <View style={styles.headerPill}>
            <Text style={styles.headerPillText}>Quick Setup</Text>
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

        {/* Hero with Cat Mascot */}
        <View style={styles.heroWrap}>
          <View style={styles.heroAvatar}>
            <CatBrandMark size={40} />
          </View>
          <Text style={styles.heroTitle}>Welcome to THROW</Text>
          <Text style={styles.heroSub}>
            Zero cloud. Pure local Wi-Fi + Bluetooth sharing across devices.
          </Text>
        </View>

        {/* STEP 01 */}
        <View
          style={[
            styles.card,
            { backgroundColor: palette.surface, borderColor: palette.border },
          ]}>
          <View style={styles.cardHeaderRow}>
            <Text style={[styles.stepTag, { color: palette.redDeep }]}>
              STEP 01 · RADIOS &amp; FILES
            </Text>
            <Text
              style={[
                styles.stepBadge,
                {
                  color:
                    nearbyPermsOk && radiosOk && cameraOk && allFilesOk
                      ? palette.inkSecondary
                      : palette.redDeep,
                },
              ]}>
              {nearbyPermsOk && radiosOk && cameraOk && allFilesOk
                ? 'Ready'
                : 'Action needed'}
            </Text>
          </View>

          <View style={styles.checkList}>
            <StatusLine label="Nearby & Location Access" ok={nearbyPermsOk} />
            <StatusLine label="Wi-Fi & Bluetooth Radios" ok={radiosOk} />
            <StatusLine label="Front Camera (Air Gestures)" ok={cameraOk} />
            <StatusLine label="Local PDFs (All Files Access)" ok={allFilesOk} />
            <StatusLine label="Floating Transfer Overlay" ok={overlayOk} />
          </View>

          <PressScaleButton
            style={[styles.primaryPillBtn, { backgroundColor: palette.red }]}
            disabled={busyStep === 'core'}
            onPress={handleGrantCore}>
            {busyStep === 'core' ? (
              <ActivityIndicator size="small" color="#FFFFFF" />
            ) : (
              <Text style={styles.primaryPillBtnText}>
                Grant Permissions &amp; Turn On Radios
              </Text>
            )}
          </PressScaleButton>

          <View style={styles.secondaryRow}>
            {!allFilesOk && (
              <TouchableOpacity
                style={[styles.chipBtn, { borderColor: palette.border }]}
                onPress={() =>
                  ThrowSystemGesture.openAllFilesAccessSettings().catch(
                    () => {},
                  )
                }>
                <Text style={[styles.chipBtnText, { color: palette.ink }]}>
                  Allow Local PDFs
                </Text>
              </TouchableOpacity>
            )}
            {!overlayOk && (
              <TouchableOpacity
                style={[styles.chipBtn, { borderColor: palette.border }]}
                onPress={() =>
                  ThrowSystemGesture.requestOverlayPermission().catch(() => {})
                }>
                <Text style={[styles.chipBtnText, { color: palette.ink }]}>
                  Allow Overlay
                </Text>
              </TouchableOpacity>
            )}
          </View>
        </View>

        {/* STEP 02 */}
        <View
          style={[
            styles.card,
            { backgroundColor: palette.surface, borderColor: palette.border },
          ]}>
          <View style={styles.cardHeaderRow}>
            <Text style={[styles.stepTag, { color: palette.redDeep }]}>
              STEP 02 · ZERO-TAP &amp; QUICK TILE
            </Text>
            <Text
              style={[
                styles.stepBadge,
                { color: a11yOk ? palette.inkSecondary : palette.redDeep },
              ]}>
              {a11yOk ? 'Enabled' : 'Optional'}
            </Text>
          </View>

          <Text style={[styles.cardBody, { color: palette.inkSecondary }]}>
            Enable Accessibility so THROW automatically identifies Gallery
            photos, Drive PDFs, YouTube Shorts, or Spotify songs when you grab.
          </Text>

          <View style={styles.secondaryRow}>
            <TouchableOpacity
              style={[
                styles.chipBtn,
                {
                  borderColor: a11yOk ? palette.border : palette.redBorder,
                  backgroundColor: a11yOk ? palette.surfaceAlt : palette.redSoft,
                },
              ]}
              onPress={() =>
                ThrowSystemGesture.openAccessibilitySettings().catch(() => {})
              }>
              <Text
                style={[
                  styles.chipBtnText,
                  { color: a11yOk ? palette.ink : palette.redDeep },
                ]}>
                {a11yOk ? 'Accessibility On' : 'Enable Accessibility'}
              </Text>
            </TouchableOpacity>

            <TouchableOpacity
              style={[styles.chipBtn, { borderColor: palette.border }]}
              onPress={() =>
                ThrowSystemGesture.requestAddQuickSettingsTile().catch(
                  () => {},
                )
              }>
              <Text style={[styles.chipBtnText, { color: palette.ink }]}>
                Add Quick Tile
              </Text>
            </TouchableOpacity>
          </View>

          <TouchableOpacity
            style={styles.restrictedToggle}
            onPress={() => setShowRestrictedHelp(v => !v)}>
            <Text style={[styles.restrictedTitle, { color: palette.redDeep }]}>
              Oppo / OnePlus &quot;Restricted setting&quot; blocked?{' '}
              {showRestrictedHelp ? '▲' : '▼'}
            </Text>
          </TouchableOpacity>

          {showRestrictedHelp && (
            <View
              style={[
                styles.helpBox,
                {
                  backgroundColor: palette.surfaceAlt,
                  borderColor: palette.border,
                },
              ]}>
              <Text style={[styles.helpText, { color: palette.inkSecondary }]}>
                1. Tap Open App Info below.{'\n'}
                2. Tap the three-dots (⋮) menu in the top-right corner.{'\n'}
                3. Tap &quot;Allow restricted settings&quot;, confirm PIN, then
                enable Accessibility.
              </Text>
              <TouchableOpacity
                style={[
                  styles.chipBtn,
                  { borderColor: palette.redBorder, alignSelf: 'flex-start' },
                ]}
                onPress={() =>
                  ThrowSystemGesture.openAppInfoSettings().catch(() => {})
                }>
                <Text style={[styles.chipBtnText, { color: palette.redDeep }]}>
                  Open App Info
                </Text>
              </TouchableOpacity>
            </View>
          )}
        </View>

        {/* STEP 03 */}
        <View
          style={[
            styles.card,
            { backgroundColor: palette.surface, borderColor: palette.border },
          ]}>
          <Text style={[styles.stepTag, { color: palette.redDeep }]}>
            STEP 03 · HOW TO THROW
          </Text>
          <Text style={[styles.cardBody, { color: palette.inkSecondary }]}>
            Classic Mode: Tap Send on Phone A, Receive on Phone B.{'\n'}
            Air Gesture Mode: Open palm → Close fist to grab; Closed fist →
            Open palm on Phone B to catch.
          </Text>

          <PressScaleButton
            style={[styles.primaryPillBtn, { backgroundColor: palette.ink }]}
            onPress={onDone}>
            <Text style={[styles.primaryPillBtnText, { color: palette.bg }]}>
              Enter THROW
            </Text>
          </PressScaleButton>
        </View>
      </ScrollView>
    </View>
  );
}

function StatusLine({ label, ok }: { label: string; ok: boolean }) {
  const { palette } = useTheme();
  return (
    <View style={styles.statusLine}>
      <View
        style={[
          styles.statusDot,
          { backgroundColor: ok ? palette.red : palette.inkSubtle },
        ]}
      />
      <Text style={[styles.statusLabel, { color: palette.ink }]}>{label}</Text>
      <Text
        style={[
          styles.statusValue,
          { color: ok ? palette.redDeep : palette.inkSecondary },
        ]}>
        {ok ? 'OK' : 'Pending'}
      </Text>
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
    backgroundColor: 'rgba(255,255,255,0.20)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  headerPill: {
    height: 36,
    paddingHorizontal: 16,
    borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.20)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  headerPillText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  heroWrap: {
    alignItems: 'center',
    paddingTop: 12,
    paddingBottom: 10,
    gap: 8,
  },
  heroAvatar: {
    width: 60,
    height: 60,
    borderRadius: 30,
    backgroundColor: '#FFFFFF',
    alignItems: 'center',
    justifyContent: 'center',
  },
  heroTitle: {
    fontSize: 28,
    fontWeight: '800',
    color: '#FFFFFF',
    letterSpacing: -0.6,
  },
  heroSub: {
    fontSize: 13,
    color: 'rgba(255,255,255,0.85)',
    textAlign: 'center',
    paddingHorizontal: 12,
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
  stepTag: {
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
  },
  stepBadge: {
    fontSize: 12,
    fontWeight: '700',
  },
  cardBody: {
    fontSize: 13,
    lineHeight: 19,
  },
  checkList: {
    gap: 8,
  },
  statusLine: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 9,
  },
  statusDot: {
    width: 7,
    height: 7,
    borderRadius: 4,
  },
  statusLabel: {
    flex: 1,
    fontSize: 13,
    fontWeight: '600',
  },
  statusValue: {
    fontSize: 12,
    fontWeight: '700',
  },
  primaryPillBtn: {
    minHeight: 46,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 18,
  },
  primaryPillBtnText: {
    fontSize: 14,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  secondaryRow: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 8,
  },
  chipBtn: {
    minHeight: 38,
    paddingHorizontal: 14,
    borderRadius: 999,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  chipBtnText: {
    fontSize: 12,
    fontWeight: '700',
  },
  restrictedToggle: {
    paddingTop: 4,
  },
  restrictedTitle: {
    fontSize: 12,
    fontWeight: '700',
  },
  helpBox: {
    borderRadius: 14,
    borderWidth: 1,
    padding: 12,
    gap: 10,
  },
  helpText: {
    fontSize: 12,
    lineHeight: 18,
  },
});
