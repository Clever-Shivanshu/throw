import React, { useEffect, useMemo } from 'react';
import { StyleSheet, View } from 'react-native';
import Animated, {
  Easing,
  SharedValue,
  interpolateColor,
  useAnimatedStyle,
  useSharedValue,
  withTiming,
} from 'react-native-reanimated';
import {
  BLUE_DARK_PALETTE,
  BLUE_LIGHT_PALETTE,
  DARK_PALETTE,
  LIGHT_PALETTE,
  useTheme,
} from '../theme/brand';

interface AtmosphereBackdropProps {
  height?: number;
}

const BAND_ALPHAS = [
  0.96, 0.94, 0.91, 0.87, 0.82, 0.77, 0.71, 0.65, 0.58, 0.51, 0.44, 0.37,
  0.30, 0.24, 0.18, 0.13, 0.09, 0.06, 0.035, 0.015, 0.0,
];

function AtmosphereBand({
  alpha,
  colorProgress,
  redRgba,
  blueRgba,
}: {
  alpha: number;
  colorProgress: SharedValue<number>;
  redRgba: string;
  blueRgba: string;
}) {
  const animatedStyle = useAnimatedStyle(() => ({
    backgroundColor: interpolateColor(
      colorProgress.value,
      [0, 1],
      [redRgba, blueRgba],
    ),
    opacity: alpha,
  }));

  return <Animated.View style={[styles.band, animatedStyle]} />;
}

export function AtmosphereBackdrop({ height = 340 }: AtmosphereBackdropProps) {
  const { palette } = useTheme();
  const isBlue = palette.isBlue;
  const progress = useSharedValue(isBlue ? 1 : 0);

  useEffect(() => {
    progress.value = withTiming(isBlue ? 1 : 0, {
      duration: 420,
      easing: Easing.out(Easing.cubic),
    });
  }, [isBlue, progress]);

  const { redBase, blueBase } = useMemo(() => {
    const rRgb = palette.isDark ? DARK_PALETTE.accentRgb : LIGHT_PALETTE.accentRgb;
    const bRgb = palette.isDark
      ? BLUE_DARK_PALETTE.accentRgb
      : BLUE_LIGHT_PALETTE.accentRgb;
    return {
      redBase: `rgb(${rRgb})`,
      blueBase: `rgb(${bRgb})`,
    };
  }, [palette.isDark]);

  return (
    <View pointerEvents="none" style={[styles.wrap, { height }]}>
      {BAND_ALPHAS.map((alpha, idx) => (
        <AtmosphereBand
          key={idx}
          alpha={alpha}
          colorProgress={progress}
          redRgba={redBase}
          blueRgba={blueBase}
        />
      ))}
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    position: 'absolute',
    top: 0,
    left: -24,
    right: -24,
    flexDirection: 'column',
  },
  band: {
    flex: 1,
    width: '100%',
  },
});
