import React, { useEffect, useState } from 'react';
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
  PressScaleButton,
} from '../components/AnimatedProgress';
import { AtmosphereBackdrop } from '../components/AtmosphereBackdrop';
import {
  BackArrowIcon,
  PhoneOutlineIcon,
  SlidersIcon,
  ThemeModeIcon,
} from '../components/MinimalIcons';
import { ThrowAnywhere } from '../native/ThrowAnywhere';
import { EnvironmentStatus, ThrowNearby } from '../native/ThrowNearby';
import {
  SystemGestureState,
  ThrowSystemGesture,
} from '../native/ThrowSystemGesture';
import { ThemePreference, useTheme } from '../theme/brand';

interface SettingsScreenProps {
  envStatus: EnvironmentStatus | null;
  onRefreshEnv: () => void;
  onAnywhereConfigSaved?: () => void;
  onOpenSetup: () => void;
  onBack: () => void;
}

export function SettingsScreen({
  envStatus,
  onRefreshEnv,
  onAnywhereConfigSaved,
  onOpenSetup,
  onBack,
}: SettingsScreenProps) {
  const { palette, preference, setPreference } = useTheme();
  const [gestureState, setGestureState] = useState<SystemGestureState | null>(
    null,
  );
  const [editingName, setEditingName] = useState(false);
  const [nameInput, setNameInput] = useState(envStatus?.deviceName || '');
  const [savingName, setSavingName] = useState(false);
  const [radiosBusy, setRadiosBusy] = useState(false);

  // THROW Anywhere config state
  const [serverUrl, setServerUrl] = useState('');
  const [stunUrl, setStunUrl] = useState('stun:stun.l.google.com:19302');
  const [turnUrl, setTurnUrl] = useState('');
  const [turnUsername, setTurnUsername] = useState('');
  const [turnCredential, setTurnCredential] = useState('');
  const [savingAnywhere, setSavingAnywhere] = useState(false);
  const [healthMessage, setHealthMessage] = useState('');

  const loadGestureState = async () => {
    try {
      const next = await ThrowSystemGesture.getState();
      setGestureState(next);
    } catch {
      // Ignore
    }
  };

  useEffect(() => {
    loadGestureState();
    ThrowAnywhere.getConfig()
      .then(cfg => {
        setServerUrl(cfg.serverUrl || '');
        setStunUrl(cfg.stunUrl || 'stun:stun.l.google.com:19302');
        setTurnUrl(cfg.turnUrl || '');
        setTurnUsername(cfg.turnUsername || '');
        setTurnCredential(cfg.turnCredential || '');
      })
      .catch(() => {});
    const sub = ThrowSystemGesture.onStateChange(setGestureState);
    return () => sub.remove();
  }, []);

  useEffect(() => {
    if (!editingName && envStatus?.deviceName) {
      setNameInput(envStatus.deviceName);
    }
  }, [envStatus?.deviceName, editingName]);

  const handleSaveName = async () => {
    setSavingName(true);
    try {
      await ThrowNearby.setCustomDeviceName(nameInput.trim());
      setEditingName(false);
      onRefreshEnv();
    } finally {
      setSavingName(false);
    }
  };

  const handleResetName = async () => {
    setSavingName(true);
    try {
      const resolved = await ThrowNearby.setCustomDeviceName(null);
      setNameInput(resolved);
      setEditingName(false);
      onRefreshEnv();
    } finally {
      setSavingName(false);
    }
  };

  const handleEnableRadios = async () => {
    setRadiosBusy(true);
    try {
      await ThrowNearby.requestRequiredPermissions().catch(() => {});
      await ThrowNearby.ensureRadiosEnabledWithPopups().catch(() => {});
      onRefreshEnv();
    } finally {
      setRadiosBusy(false);
    }
  };

  const btOn = envStatus?.bluetoothEnabled ?? false;
  const wifiOn = envStatus?.wifiEnabled ?? false;
  const corePermsOk = Boolean(
    gestureState?.hasCameraPermission &&
      gestureState?.hasMediaPermission &&
      gestureState?.hasOverlayPermission,
  );

  const permRows = [
    {
      key: 'perms',
      title: 'Camera, Media & Overlay',
      status: corePermsOk ? 'Ready' : 'Allow',
      ok: corePermsOk,
      onPress: async () => {
        if (!gestureState?.hasOverlayPermission) {
          await ThrowSystemGesture.requestOverlayPermission().catch(() => {});
        } else {
          await ThrowSystemGesture.requestGestureSharePermissions().catch(
            () => {},
          );
        }
        loadGestureState();
      },
    },
    {
      key: 'a11y',
      title: 'Zero-Tap Grab (Accessibility)',
      status: gestureState?.hasAccessibilityEnabled ? 'Enabled' : 'Enable',
      ok: Boolean(gestureState?.hasAccessibilityEnabled),
      onPress: () => {
        ThrowSystemGesture.openAccessibilitySettings().catch(() => {});
      },
    },
    {
      key: 'files',
      title: 'Local PDF Access (All Files)',
      status: gestureState?.hasAllFilesPermission ? 'Ready' : 'Allow',
      ok: Boolean(gestureState?.hasAllFilesPermission),
      onPress: () => {
        ThrowSystemGesture.openAllFilesAccessSettings().catch(() => {});
      },
    },
    {
      key: 'tile',
      title: 'Quick Settings Panel Tile',
      status: 'Add Tile',
      ok: true,
      onPress: () => {
        ThrowSystemGesture.requestAddQuickSettingsTile().catch(() => {});
      },
    },
    {
      key: 'restricted',
      title: 'Oppo / OnePlus Restricted Settings',
      status: 'App Info',
      ok: true,
      onPress: () => {
        ThrowSystemGesture.openAppInfoSettings().catch(() => {});
      },
    },
  ];

  return (
    <View style={[styles.root, { backgroundColor: palette.bg }]}>
      <ScrollView
        contentContainerStyle={styles.scroll}
        showsVerticalScrollIndicator={false}>
        <AtmosphereBackdrop height={265} />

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
            <SlidersIcon color="#FFFFFF" size={14} />
            <Text style={styles.headerCapsuleText}>Settings</Text>
          </View>

          <View style={styles.topSpacer} />
        </View>

        <AnimatedEntrance delay={20}>
          <View style={styles.heroWrap}>
            <Text style={styles.heroEyebrow}>Visible on nearby phones as</Text>
            <Text style={styles.heroValue} numberOfLines={1} adjustsFontSizeToFit>
              {envStatus?.deviceName || 'THROW Device'}
            </Text>
          </View>
        </AnimatedEntrance>

        {/* DEVICE NAME CARD */}
        <AnimatedEntrance delay={50}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            <View style={styles.cardHeaderRow}>
              <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
                DEVICE NAME
              </Text>
              {!editingName && (
                <TouchableOpacity onPress={() => setEditingName(true)}>
                  <Text style={[styles.linkAction, { color: palette.redDeep }]}>
                    Change
                  </Text>
                </TouchableOpacity>
              )}
            </View>

            {!editingName ? (
              <TouchableOpacity
                style={styles.nameDisplayRow}
                onPress={() => setEditingName(true)}
                activeOpacity={0.76}>
                <View
                  style={[
                    styles.rowIcon,
                    { backgroundColor: palette.redSoft },
                  ]}>
                  <PhoneOutlineIcon color={palette.red} size={18} />
                </View>
                <View style={styles.rowText}>
                  <Text style={[styles.rowTitle, { color: palette.ink }]}>
                    {envStatus?.deviceName || 'Android Device'}
                  </Text>
                  <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                    Shown during nearby discovery and Air Share
                  </Text>
                </View>
              </TouchableOpacity>
            ) : (
              <View style={styles.editBox}>
                <TextInput
                  style={[
                    styles.input,
                    {
                      color: palette.ink,
                      backgroundColor: palette.surfaceAlt,
                      borderColor: palette.redBorder,
                    },
                  ]}
                  value={nameInput}
                  onChangeText={setNameInput}
                  placeholder="Enter device name"
                  placeholderTextColor={palette.inkSubtle}
                  maxLength={40}
                  autoFocus
                  returnKeyType="done"
                  onSubmitEditing={handleSaveName}
                />
                <View style={styles.editBtns}>
                  <PressScaleButton
                    style={[
                      styles.primaryPillBtn,
                      { backgroundColor: palette.red, flex: 1 },
                    ]}
                    disabled={savingName}
                    onPress={handleSaveName}>
                    <Text style={styles.primaryPillBtnText}>
                      {savingName ? 'Saving...' : 'Save Name'}
                    </Text>
                  </PressScaleButton>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border },
                    ]}
                    disabled={savingName}
                    onPress={handleResetName}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.ink },
                      ]}>
                      Default
                    </Text>
                  </TouchableOpacity>
                  <TouchableOpacity
                    style={[
                      styles.secondaryPillBtn,
                      { borderColor: palette.border },
                    ]}
                    onPress={() => {
                      setNameInput(envStatus?.deviceName || '');
                      setEditingName(false);
                    }}>
                    <Text
                      style={[
                        styles.secondaryPillBtnText,
                        { color: palette.inkSecondary },
                      ]}>
                      Cancel
                    </Text>
                  </TouchableOpacity>
                </View>
              </View>
            )}
          </View>
        </AnimatedEntrance>

        {/* APPEARANCE CARD */}
        <AnimatedEntrance delay={85}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            <View style={styles.cardHeaderRow}>
              <Text style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
                APPEARANCE
              </Text>
              <ThemeModeIcon
                isDark={palette.isDark}
                color={palette.inkSecondary}
                size={15}
              />
            </View>

            <View style={styles.themeRow}>
              {(['dark', 'light', 'system'] as ThemePreference[]).map(mode => {
                const active = preference === mode;
                const label =
                  mode === 'dark' ? 'Dark' : mode === 'light' ? 'Light' : 'Auto';
                return (
                  <TouchableOpacity
                    key={mode}
                    style={[
                      styles.themePill,
                      {
                        backgroundColor: active
                          ? palette.red
                          : palette.surfaceAlt,
                        borderColor: active ? palette.red : palette.border,
                      },
                    ]}
                    onPress={() => setPreference(mode)}
                    activeOpacity={0.8}>
                    <Text
                      style={[
                        styles.themePillText,
                        { color: active ? '#FFFFFF' : palette.ink },
                      ]}>
                      {label}
                    </Text>
                  </TouchableOpacity>
                );
              })}
            </View>
          </View>
        </AnimatedEntrance>

        {/* OFFLINE RADIOS CARD */}
        <AnimatedEntrance delay={120}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            <Text style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
              CONNECTIVITY &amp; RADIOS
            </Text>

            <View style={styles.radioSummaryRow}>
              <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                Bluetooth: {btOn ? 'ON' : 'OFF'} · Wi-Fi: {wifiOn ? 'ON' : 'OFF'} ·
                Location: {envStatus?.locationEnabled ? 'ON' : 'OFF'}
              </Text>
            </View>

            <View style={styles.editBtns}>
              <PressScaleButton
                style={[
                  styles.primaryPillBtn,
                  { backgroundColor: palette.red, flex: 1 },
                ]}
                disabled={radiosBusy}
                onPress={handleEnableRadios}>
                {radiosBusy ? (
                  <ActivityIndicator size="small" color="#FFFFFF" />
                ) : (
                  <Text style={styles.primaryPillBtnText}>
                    Check Radios &amp; Permissions
                  </Text>
                )}
              </PressScaleButton>

              {!envStatus?.locationEnabled && (
                <TouchableOpacity
                  style={[
                    styles.secondaryPillBtn,
                    { borderColor: palette.border },
                  ]}
                  onPress={() =>
                    ThrowNearby.openSettings('location').catch(() => {})
                  }>
                  <Text
                    style={[
                      styles.secondaryPillBtnText,
                      { color: palette.ink },
                    ]}>
                    Location
                  </Text>
                </TouchableOpacity>
              )}
            </View>
          </View>
        </AnimatedEntrance>

        {/* THROW ANYWHERE SERVER & TURN RELAY */}
        <AnimatedEntrance delay={140}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            <Text style={[styles.sectionKicker, { color: palette.redDeep }]}>
              THROW ANYWHERE · SERVER &amp; TURN
            </Text>

            <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
              Signaling Backend URL (HTTPS)
            </Text>
            <TextInput
              style={[
                styles.input,
                {
                  color: palette.ink,
                  backgroundColor: palette.surfaceAlt,
                  borderColor: palette.border,
                },
              ]}
              value={serverUrl}
              onChangeText={setServerUrl}
              placeholder="https://assured-yellow-armadillo-23.hostingersite.com"
              placeholderTextColor={palette.inkSubtle}
              autoCapitalize="none"
              autoCorrect={false}
              keyboardType="url"
            />

            <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
              STUN Server URL
            </Text>
            <TextInput
              style={[
                styles.input,
                {
                  color: palette.ink,
                  backgroundColor: palette.surfaceAlt,
                  borderColor: palette.border,
                },
              ]}
              value={stunUrl}
              onChangeText={setStunUrl}
              placeholder="stun:stun.l.google.com:19302"
              placeholderTextColor={palette.inkSubtle}
              autoCapitalize="none"
              autoCorrect={false}
            />

            <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
              Optional TURN Relay URL, Username &amp; Credential
            </Text>
            <TextInput
              style={[
                styles.input,
                {
                  color: palette.ink,
                  backgroundColor: palette.surfaceAlt,
                  borderColor: palette.border,
                },
              ]}
              value={turnUrl}
              onChangeText={setTurnUrl}
              placeholder="turn:your-turn-host:3478"
              placeholderTextColor={palette.inkSubtle}
              autoCapitalize="none"
              autoCorrect={false}
            />
            <View style={styles.editBtns}>
              <TextInput
                style={[
                  styles.input,
                  {
                    flex: 1,
                    color: palette.ink,
                    backgroundColor: palette.surfaceAlt,
                    borderColor: palette.border,
                  },
                ]}
                value={turnUsername}
                onChangeText={setTurnUsername}
                placeholder="TURN user"
                placeholderTextColor={palette.inkSubtle}
                autoCapitalize="none"
                autoCorrect={false}
              />
              <TextInput
                style={[
                  styles.input,
                  {
                    flex: 1,
                    color: palette.ink,
                    backgroundColor: palette.surfaceAlt,
                    borderColor: palette.border,
                  },
                ]}
                value={turnCredential}
                onChangeText={setTurnCredential}
                placeholder="TURN key"
                placeholderTextColor={palette.inkSubtle}
                autoCapitalize="none"
                autoCorrect={false}
                secureTextEntry
              />
            </View>

            {healthMessage ? (
              <Text style={[styles.rowSub, { color: palette.redDeep }]}>
                {healthMessage}
              </Text>
            ) : null}

            <View style={styles.editBtns}>
              <PressScaleButton
                style={[
                  styles.primaryPillBtn,
                  { backgroundColor: palette.red, flex: 1 },
                ]}
                disabled={savingAnywhere}
                onPress={async () => {
                  setSavingAnywhere(true);
                  setHealthMessage('');
                  try {
                    await ThrowAnywhere.setConfig({
                      serverUrl,
                      stunUrl,
                      turnUrl,
                      turnUsername,
                      turnCredential,
                    });
                    onAnywhereConfigSaved?.();
                    setHealthMessage('Anywhere settings saved.');
                  } finally {
                    setSavingAnywhere(false);
                  }
                }}>
                <Text style={styles.primaryPillBtnText}>
                  {savingAnywhere ? 'Saving...' : 'Save Anywhere'}
                </Text>
              </PressScaleButton>

              <TouchableOpacity
                style={[
                  styles.secondaryPillBtn,
                  { borderColor: palette.border },
                ]}
                onPress={async () => {
                  if (!serverUrl.trim()) {
                    setHealthMessage('Enter your HTTPS server URL first.');
                    return;
                  }
                  setHealthMessage('Checking /health...');
                  try {
                    const res = await ThrowAnywhere.checkBackendHealth(
                      serverUrl.trim(),
                    );
                    setHealthMessage(
                      `Online · ${res.status} (${res.engine || 'db'}) v${res.version}`,
                    );
                  } catch (err: any) {
                    setHealthMessage(
                      err?.message || 'Unable to reach /health endpoint.',
                    );
                  }
                }}>
                <Text
                  style={[
                    styles.secondaryPillBtnText,
                    { color: palette.ink },
                  ]}>
                  Test /health
                </Text>
              </TouchableOpacity>
            </View>
          </View>
        </AnimatedEntrance>

        {/* AIR GESTURE PERMISSIONS */}
        <AnimatedEntrance delay={155}>
          <View
            style={[
              styles.card,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}>
            <Text style={[styles.sectionKicker, { color: palette.inkSecondary }]}>
              AIR SHARE &amp; SYSTEM ACCESS
            </Text>

            {permRows.map((row, idx) => (
              <TouchableOpacity
                key={row.key}
                style={[
                  styles.permRow,
                  idx > 0 && {
                    borderTopWidth: StyleSheet.hairlineWidth,
                    borderTopColor: palette.border,
                  },
                ]}
                onPress={row.onPress}
                activeOpacity={0.76}>
                <Text style={[styles.rowTitle, { color: palette.ink, flex: 1 }]}>
                  {row.title}
                </Text>
                <View
                  style={[
                    styles.statusChip,
                    {
                      backgroundColor: row.ok
                        ? palette.surfaceAlt
                        : palette.redSoft,
                      borderColor: row.ok ? palette.border : palette.redBorder,
                    },
                  ]}>
                  <Text
                    style={[
                      styles.statusChipText,
                      { color: row.ok ? palette.inkSecondary : palette.redDeep },
                    ]}>
                    {row.status}
                  </Text>
                </View>
              </TouchableOpacity>
            ))}
          </View>
        </AnimatedEntrance>

        {/* SETUP & VERSION */}
        <AnimatedEntrance delay={185}>
          <TouchableOpacity
            style={[
              styles.card,
              styles.setupStrip,
              { backgroundColor: palette.surface, borderColor: palette.border },
            ]}
            onPress={onOpenSetup}
            activeOpacity={0.78}>
            <View>
              <Text style={[styles.rowTitle, { color: palette.ink }]}>
                Setup Walkthrough Guide
              </Text>
              <Text style={[styles.rowSub, { color: palette.inkSecondary }]}>
                THROW v1.0 · Offline Encrypted P2P
              </Text>
            </View>
            <Text style={[styles.linkAction, { color: palette.redDeep }]}>
              Open ›
            </Text>
          </TouchableOpacity>
        </AnimatedEntrance>
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  scroll: {
    paddingHorizontal: 16,
    paddingTop: 14,
    paddingBottom: 32,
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
  topSpacer: {
    width: 38,
    height: 38,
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
    paddingTop: 14,
    paddingBottom: 8,
  },
  heroEyebrow: {
    fontSize: 13,
    fontWeight: '600',
    color: 'rgba(255,255,255,0.85)',
  },
  heroValue: {
    marginTop: 4,
    fontSize: 32,
    fontWeight: '800',
    color: '#FFFFFF',
    letterSpacing: -0.8,
  },
  card: {
    borderRadius: 22,
    borderWidth: 1,
    padding: 18,
    gap: 10,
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
  nameDisplayRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingTop: 2,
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
    fontSize: 15,
    fontWeight: '600',
  },
  rowSub: {
    fontSize: 12,
  },
  editBox: {
    gap: 10,
  },
  input: {
    height: 46,
    borderRadius: 14,
    borderWidth: 1,
    paddingHorizontal: 14,
    fontSize: 15,
    fontWeight: '600',
  },
  editBtns: {
    flexDirection: 'row',
    gap: 8,
  },
  primaryPillBtn: {
    minHeight: 42,
    paddingHorizontal: 16,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  primaryPillBtnText: {
    fontSize: 13,
    fontWeight: '700',
    color: '#FFFFFF',
  },
  secondaryPillBtn: {
    minHeight: 42,
    paddingHorizontal: 14,
    borderRadius: 999,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  secondaryPillBtnText: {
    fontSize: 12,
    fontWeight: '700',
  },
  themeRow: {
    flexDirection: 'row',
    gap: 8,
  },
  themePill: {
    flex: 1,
    height: 40,
    borderRadius: 999,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  themePillText: {
    fontSize: 13,
    fontWeight: '700',
  },
  radioSummaryRow: {
    paddingVertical: 2,
  },
  permRow: {
    minHeight: 48,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 10,
    paddingVertical: 6,
  },
  statusChip: {
    paddingHorizontal: 12,
    paddingVertical: 5,
    borderRadius: 999,
    borderWidth: 1,
  },
  statusChipText: {
    fontSize: 12,
    fontWeight: '700',
  },
  setupStrip: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
});
