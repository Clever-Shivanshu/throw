import React from 'react';
import { Image, StyleSheet, View } from 'react-native';
import { BRAND, CAT_LOGO_TRANSPARENT } from '../theme/brand';

interface IconProps {
  color?: string;
  size?: number;
}

export function CatBrandMark({ size = 32 }: { size?: number }) {
  return (
    <Image
      source={CAT_LOGO_TRANSPARENT}
      style={{ width: size, height: size }}
      resizeMode="contain"
    />
  );
}

export function CatEarsGlyph({
  color = BRAND.red,
  size = 18,
}: IconProps) {
  const ear = Math.max(4, Math.round(size * 0.28));
  const headW = Math.round(size * 0.78);
  const headH = Math.round(size * 0.56);
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: headW,
          height: headH,
          borderRadius: headH / 2,
          backgroundColor: color,
          marginTop: size * 0.14,
          alignItems: 'center',
          justifyContent: 'center',
          flexDirection: 'row',
          gap: Math.max(2, Math.round(size * 0.14)),
        }}>
        <View
          style={{
            width: Math.max(2, Math.round(size * 0.13)),
            height: Math.max(2, Math.round(size * 0.16)),
            borderRadius: 99,
            backgroundColor: BRAND.white,
          }}
        />
        <View
          style={{
            width: Math.max(2, Math.round(size * 0.13)),
            height: Math.max(2, Math.round(size * 0.16)),
            borderRadius: 99,
            backgroundColor: BRAND.white,
          }}
        />
      </View>
      <View
        style={{
          position: 'absolute',
          top: size * 0.14,
          left: size * 0.14,
          width: 0,
          height: 0,
          borderLeftWidth: ear * 0.65,
          borderRightWidth: ear * 0.65,
          borderBottomWidth: ear,
          borderLeftColor: 'transparent',
          borderRightColor: 'transparent',
          borderBottomColor: color,
          transform: [{ rotate: '-14deg' }],
        }}
      />
      <View
        style={{
          position: 'absolute',
          top: size * 0.14,
          right: size * 0.14,
          width: 0,
          height: 0,
          borderLeftWidth: ear * 0.65,
          borderRightWidth: ear * 0.65,
          borderBottomWidth: ear,
          borderLeftColor: 'transparent',
          borderRightColor: 'transparent',
          borderBottomColor: color,
          transform: [{ rotate: '14deg' }],
        }}
      />
    </View>
  );
}

export function HomeTabIcon({ color = BRAND.white, size = 20 }: IconProps) {
  const box = Math.round(size * 0.34);
  const gap = Math.max(2, Math.round(size * 0.11));
  return (
    <View style={[styles.center, { width: size, height: size, gap }]}>
      <View style={{ flexDirection: 'row', gap }}>
        <View style={{ width: box, height: box, borderRadius: 2.5, backgroundColor: color }} />
        <View style={{ width: box, height: box, borderRadius: 2.5, backgroundColor: color }} />
      </View>
      <View style={{ flexDirection: 'row', gap }}>
        <View style={{ width: box, height: box, borderRadius: 2.5, backgroundColor: color }} />
        <View style={{ width: box, height: box, borderRadius: 2.5, backgroundColor: color }} />
      </View>
    </View>
  );
}

export function SlidersIcon({ color = BRAND.white, size = 18 }: IconProps) {
  const h = Math.max(1.8, size * 0.1);
  return (
    <View style={[styles.center, { width: size, height: size, gap: size * 0.22 }]}>
      <View style={{ width: size * 0.78, height: h, backgroundColor: color, borderRadius: 2 }}>
        <View
          style={{
            position: 'absolute',
            left: size * 0.16,
            top: -h * 0.85,
            width: h * 2.6,
            height: h * 2.6,
            borderRadius: 99,
            backgroundColor: color,
          }}
        />
      </View>
      <View style={{ width: size * 0.78, height: h, backgroundColor: color, borderRadius: 2 }}>
        <View
          style={{
            position: 'absolute',
            right: size * 0.16,
            top: -h * 0.85,
            width: h * 2.6,
            height: h * 2.6,
            borderRadius: 99,
            backgroundColor: color,
          }}
        />
      </View>
    </View>
  );
}

export function AirWaveIcon({ color = BRAND.white, size = 20 }: IconProps) {
  const s = size;
  return (
    <View style={[styles.center, { width: s, height: s }]}>
      <View
        style={{
          width: s * 0.82,
          height: s * 0.82,
          borderRadius: s,
          borderWidth: 1.7,
          borderColor: color,
          opacity: 0.45,
          position: 'absolute',
        }}
      />
      <View
        style={{
          width: s * 0.54,
          height: s * 0.54,
          borderRadius: s,
          borderWidth: 1.7,
          borderColor: color,
          position: 'absolute',
        }}
      />
      <View
        style={{
          width: s * 0.22,
          height: s * 0.22,
          borderRadius: s,
          backgroundColor: color,
        }}
      />
    </View>
  );
}

export function PlusIcon({ color = BRAND.white, size = 20 }: IconProps) {
  const t = Math.max(2, Math.round(size * 0.11));
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          position: 'absolute',
          width: size * 0.65,
          height: t,
          borderRadius: t,
          backgroundColor: color,
        }}
      />
      <View
        style={{
          position: 'absolute',
          width: t,
          height: size * 0.65,
          borderRadius: t,
          backgroundColor: color,
        }}
      />
    </View>
  );
}

export function ThemeModeIcon({
  isDark,
  color,
  size = 15,
}: {
  isDark: boolean;
  color: string;
  size?: number;
}) {
  if (isDark) {
    const core = Math.round(size * 0.48);
    return (
      <View style={[styles.center, { width: size, height: size }]}>
        <View
          style={{
            width: core,
            height: core,
            borderRadius: core / 2,
            backgroundColor: color,
          }}
        />
        <View
          style={{
            position: 'absolute',
            width: size * 0.9,
            height: size * 0.9,
            borderRadius: size,
            borderWidth: 1.4,
            borderStyle: 'dotted',
            borderColor: color,
          }}
        />
      </View>
    );
  }
  const moonSize = Math.round(size * 0.72);
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: moonSize,
          height: moonSize,
          borderRadius: moonSize / 2,
          borderWidth: 2,
          borderColor: color,
          borderRightColor: 'transparent',
          borderTopColor: 'transparent',
          transform: [{ rotate: '45deg' }],
        }}
      />
    </View>
  );
}

export function ArrowUpIcon({ color = BRAND.white, size = 20 }: IconProps) {
  const stroke = Math.max(2, Math.round(size * 0.11));
  const head = Math.round(size * 0.42);
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: stroke,
          height: size * 0.7,
          backgroundColor: color,
          borderRadius: stroke,
        }}
      />
      <View
        style={{
          position: 'absolute',
          top: size * 0.12,
          width: head,
          height: head,
          borderTopWidth: stroke,
          borderLeftWidth: stroke,
          borderColor: color,
          transform: [{ rotate: '45deg' }],
        }}
      />
    </View>
  );
}

export function ArrowDownIcon({ color = BRAND.red, size = 20 }: IconProps) {
  return (
    <View style={{ transform: [{ rotate: '180deg' }] }}>
      <ArrowUpIcon color={color} size={size} />
    </View>
  );
}

export function BackArrowIcon({ color = BRAND.ink, size = 20 }: IconProps) {
  return (
    <View style={{ transform: [{ rotate: '-90deg' }] }}>
      <ArrowUpIcon color={color} size={size} />
    </View>
  );
}

export function CheckMarkIcon({ color = BRAND.white, size = 26 }: IconProps) {
  const stroke = Math.max(2.5, Math.round(size * 0.12));
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: size * 0.56,
          height: size * 0.3,
          borderLeftWidth: stroke,
          borderBottomWidth: stroke,
          borderColor: color,
          transform: [{ rotate: '-45deg' }, { translateY: -size * 0.06 }],
        }}
      />
    </View>
  );
}

export function CrossIcon({ color = BRAND.red, size = 22 }: IconProps) {
  const stroke = Math.max(2, Math.round(size * 0.11));
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          position: 'absolute',
          width: size * 0.7,
          height: stroke,
          backgroundColor: color,
          borderRadius: stroke,
          transform: [{ rotate: '45deg' }],
        }}
      />
      <View
        style={{
          position: 'absolute',
          width: size * 0.7,
          height: stroke,
          backgroundColor: color,
          borderRadius: stroke,
          transform: [{ rotate: '-45deg' }],
        }}
      />
    </View>
  );
}

export function FileOutlineIcon({ color = BRAND.red, size = 22 }: IconProps) {
  const w = size * 0.74;
  const h = size * 0.92;
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: w,
          height: h,
          borderWidth: 1.7,
          borderColor: color,
          borderRadius: 4,
          justifyContent: 'center',
          paddingHorizontal: 3.5,
          gap: 3,
        }}>
        <View style={{ height: 1.6, width: '75%', backgroundColor: color }} />
        <View style={{ height: 1.6, width: '90%', backgroundColor: color }} />
        <View style={{ height: 1.6, width: '55%', backgroundColor: color }} />
      </View>
    </View>
  );
}

export function PhoneOutlineIcon({ color = BRAND.red, size = 22 }: IconProps) {
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: size * 0.56,
          height: size * 0.9,
          borderWidth: 1.7,
          borderColor: color,
          borderRadius: 5,
          alignItems: 'center',
          justifyContent: 'flex-end',
          paddingBottom: 2.5,
        }}>
        <View
          style={{
            width: size * 0.18,
            height: 1.6,
            backgroundColor: color,
            borderRadius: 1,
          }}
        />
      </View>
    </View>
  );
}

export function ClockIcon({ color = BRAND.white, size = 18 }: IconProps) {
  const stroke = Math.max(1.7, size * 0.1);
  return (
    <View style={[styles.center, { width: size, height: size }]}>
      <View
        style={{
          width: size * 0.84,
          height: size * 0.84,
          borderRadius: size,
          borderWidth: stroke,
          borderColor: color,
          alignItems: 'center',
          justifyContent: 'center',
        }}>
        <View
          style={{
            position: 'absolute',
            top: size * 0.17,
            width: stroke,
            height: size * 0.25,
            backgroundColor: color,
            borderRadius: 2,
          }}
        />
        <View
          style={{
            position: 'absolute',
            right: size * 0.18,
            top: size * 0.36,
            width: size * 0.22,
            height: stroke,
            backgroundColor: color,
            borderRadius: 2,
          }}
        />
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  center: {
    alignItems: 'center',
    justifyContent: 'center',
  },
});
