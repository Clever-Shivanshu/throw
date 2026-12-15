import React, { useMemo, useState } from 'react';
import { StyleSheet, Text, View } from 'react-native';
import { EnvironmentStatus, ThrowNearby } from '../native/ThrowNearby';
import { BrandPalette, useTheme } from '../theme/brand';
import { PressScaleButton } from './AnimatedProgress';

interface EnvironmentBannerProps {
  status: EnvironmentStatus;
  onRefresh: () => void;
}

export function isEnvironmentReady(status: EnvironmentStatus | null): boolean {
  if (!status) return false;
  if (!status.permissionsGranted) return false;
  if (!status.bluetoothEnabled) return false;
  if (!status.wifiEnabled) return false;
  if (status.locationRequired && !status.locationEnabled) return false;
  return true;
}

export function EnvironmentBanner({ status, onRefresh }: EnvironmentBannerProps) {
  const { palette } = useTheme();
  const styles = useMemo(() => createStyles(palette), [palette]);
  const [busy, setBusy] = useState(false);

  const ready = isEnvironmentReady(status);
  if (ready && !status.hotspotActive) {
    return null;
  }

  const handleRequestPermsAndRadios = async () => {
    setBusy(true);
    try {
      if (!status.permissionsGranted) {
        await ThrowNearby.requestRequiredPermissions();
      }
      await ThrowNearby.ensureRadiosEnabledWithPopups();
    } finally {
      setBusy(false);
      onRefresh();
    }
  };

  if (ready && status.hotspotActive) {
    return (
      <View style={styles.hintBox}>
        <Text style={styles.hintHeading}>PERSONAL HOTSPOT ACTIVE</Text>
        <Text style={styles.sub}>
          For fastest Wi-Fi Direct transfers, turn off Mobile Hotspot or join the
          same hotspot on the second device.
        </Text>
      </View>
    );
  }

  const needsRadios = !status.bluetoothEnabled || !status.wifiEnabled;

  return (
    <View style={styles.container}>
      <View style={styles.rowHeader}>
        <View style={styles.dotBadge} />
        <Text style={styles.heading}>LOCAL P2P SETUP</Text>
      </View>
      <Text style={styles.sub}>
        THROW needs Bluetooth, Wi-Fi &amp; Nearby access to discover nearby
        phones offline.
      </Text>

      <View style={styles.pillRow}>
        <RadioChip label="Bluetooth" on={status.bluetoothEnabled} styles={styles} />
        <RadioChip label="Wi-Fi" on={status.wifiEnabled} styles={styles} />
        {status.locationRequired && (
          <RadioChip label="Location" on={status.locationEnabled} styles={styles} />
        )}
      </View>

      <View style={styles.actions}>
        {(!status.permissionsGranted || needsRadios) && (
          <PressScaleButton
            disabled={busy}
            style={styles.primaryBtn}
            onPress={handleRequestPermsAndRadios}>
            <Text style={styles.primaryBtnText}>
              {!status.permissionsGranted
                ? 'Grant Permissions & Turn On Radios'
                : 'Turn On Wi-Fi & Bluetooth'}
            </Text>
          </PressScaleButton>
        )}

        {status.locationRequired && !status.locationEnabled && (
          <PressScaleButton
            style={styles.secondaryBtn}
            onPress={() => ThrowNearby.openSettings('location')}>
            <Text style={styles.secondaryBtnText}>Turn On Location</Text>
          </PressScaleButton>
        )}
      </View>
    </View>
  );
}

function RadioChip({
  label,
  on,
  styles,
}: {
  label: string;
  on: boolean;
  styles: ReturnType<typeof createStyles>;
}) {
  return (
    <View style={[styles.chip, on ? styles.chipOn : styles.chipOff]}>
      <Text style={[styles.chipText, on ? styles.chipTextOn : styles.chipTextOff]}>
        {on ? `✓ ${label}` : `${label} Off`}
      </Text>
    </View>
  );
}

function createStyles(p: BrandPalette) {
  return StyleSheet.create({
    container: {
      borderWidth: 1,
      borderColor: p.redBorder,
      borderRadius: 22,
      padding: 18,
      backgroundColor: p.redSoft,
      gap: 10,
    },
    hintBox: {
      borderWidth: 1,
      borderColor: p.border,
      borderRadius: 20,
      padding: 16,
      backgroundColor: p.surface,
      gap: 4,
    },
    rowHeader: {
      flexDirection: 'row',
      alignItems: 'center',
      gap: 7,
    },
    dotBadge: {
      width: 8,
      height: 8,
      borderRadius: 4,
      backgroundColor: p.red,
    },
    heading: {
      fontSize: 11,
      fontWeight: '800',
      letterSpacing: 1.3,
      color: p.redDeep,
    },
    hintHeading: {
      fontSize: 10,
      fontWeight: '800',
      letterSpacing: 1.2,
      color: p.inkSecondary,
    },
    sub: {
      fontSize: 13,
      lineHeight: 19,
      color: p.inkSecondary,
    },
    pillRow: {
      flexDirection: 'row',
      flexWrap: 'wrap',
      gap: 6,
    },
    chip: {
      paddingHorizontal: 10,
      paddingVertical: 4,
      borderRadius: 999,
      backgroundColor: p.surface,
      borderWidth: 1,
    },
    chipOn: {
      borderColor: p.redBorder,
    },
    chipOff: {
      borderColor: p.border,
    },
    chipText: {
      fontSize: 11,
      fontWeight: '700',
    },
    chipTextOn: {
      color: p.redDeep,
    },
    chipTextOff: {
      color: p.inkSecondary,
    },
    actions: {
      marginTop: 2,
      gap: 8,
    },
    primaryBtn: {
      backgroundColor: p.red,
      paddingVertical: 13,
      borderRadius: 999,
      alignItems: 'center',
    },
    primaryBtnText: {
      color: p.white,
      fontSize: 13,
      fontWeight: '700',
      letterSpacing: 0.2,
    },
    secondaryBtn: {
      backgroundColor: p.surface,
      borderWidth: 1,
      borderColor: p.redBorder,
      paddingVertical: 11,
      borderRadius: 999,
      alignItems: 'center',
    },
    secondaryBtnText: {
      color: p.redDeep,
      fontSize: 13,
      fontWeight: '700',
    },
  });
}
