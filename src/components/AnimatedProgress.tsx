import React, { useEffect } from 'react';
import { Pressable, StyleProp, StyleSheet, View, ViewStyle } from 'react-native';
import Animated, {
  Easing,
  useAnimatedStyle,
  useSharedValue,
  withDelay,
  withRepeat,
  withSpring,
  withTiming,
} from 'react-native-reanimated';
import { useTheme } from '../theme/brand';
import { CheckMarkIcon, CrossIcon } from './MinimalIcons';

interface PressScaleButtonProps {
  onPress: () => void;
  disabled?: boolean;
  style?: StyleProp<ViewStyle>;
  containerStyle?: StyleProp<ViewStyle>;
  children: React.ReactNode;
}

export function PressScaleButton({
  onPress,
  disabled,
  style,
  containerStyle,
  children,
}: PressScaleButtonProps) {
  const scale = useSharedValue(1);

  const animatedStyle = useAnimatedStyle(() => ({
    transform: [{ scale: scale.value }],
  }));

  return (
    <Pressable
      style={containerStyle}
      disabled={disabled}
      onPress={onPress}
      onPressIn={() => {
        if (!disabled) {
          scale.value = withTiming(0.972, { duration: 90 });
        }
      }}
      onPressOut={() => {
        scale.value = withSpring(1, { damping: 18, stiffness: 260 });
      }}>
      <Animated.View style={[style, animatedStyle, disabled && styles.disabled]}>
        {children}
      </Animated.View>
    </Pressable>
  );
}

interface LinearTransferBarProps {
  progress: number; // 0..1
  trackColor?: string;
  fillColor?: string;
}

export function LinearTransferBar({
  progress,
  trackColor,
  fillColor,
}: LinearTransferBarProps) {
  const { palette } = useTheme();
  const clamped = Math.max(0, Math.min(1, progress));
  const widthPct = useSharedValue(clamped * 100);

  useEffect(() => {
    widthPct.value = withTiming(clamped * 100, {
      duration: 120,
      easing: Easing.out(Easing.quad),
    });
  }, [clamped, widthPct]);

  const fillStyle = useAnimatedStyle(() => ({
    width: `${widthPct.value}%`,
  }));

  return (
    <View
      style={[
        styles.track,
        { backgroundColor: trackColor ?? palette.surfaceAlt },
      ]}>
      <Animated.View
        style={[
          styles.fill,
          { backgroundColor: fillColor ?? palette.red },
          fillStyle,
        ]}
      />
    </View>
  );
}

interface PulseRadarProps {
  size?: number;
}

export function PulseRadar({ size = 128 }: PulseRadarProps) {
  const { palette } = useTheme();
  const ring1 = useSharedValue(0);
  const ring2 = useSharedValue(0);

  useEffect(() => {
    ring1.value = withRepeat(
      withTiming(1, { duration: 2000, easing: Easing.out(Easing.cubic) }),
      -1,
      false,
    );
    ring2.value = withDelay(
      1000,
      withRepeat(
        withTiming(1, { duration: 2000, easing: Easing.out(Easing.cubic) }),
        -1,
        false,
      ),
    );
  }, [ring1, ring2]);

  const ring1Style = useAnimatedStyle(() => ({
    transform: [{ scale: 0.34 + ring1.value * 0.72 }],
    opacity: (1 - ring1.value) * 0.5,
  }));

  const ring2Style = useAnimatedStyle(() => ({
    transform: [{ scale: 0.34 + ring2.value * 0.72 }],
    opacity: (1 - ring2.value) * 0.5,
  }));

  return (
    <View style={[styles.radarBox, { width: size, height: size }]}>
      <Animated.View
        style={[
          styles.radarRing,
          {
            width: size,
            height: size,
            borderRadius: size / 2,
            borderColor: palette.red,
          },
          ring1Style,
        ]}
      />
      <Animated.View
        style={[
          styles.radarRing,
          {
            width: size,
            height: size,
            borderRadius: size / 2,
            borderColor: palette.red,
          },
          ring2Style,
        ]}
      />
      <View
        style={[
          styles.radarCoreHalo,
          {
            backgroundColor: palette.redSoft,
            borderColor: palette.redBorder,
          },
        ]}>
        <View style={[styles.radarCore, { backgroundColor: palette.red }]} />
      </View>
    </View>
  );
}

export function SuccessBadge() {
  const { palette } = useTheme();
  const scale = useSharedValue(0.6);

  useEffect(() => {
    scale.value = withSpring(1, { damping: 14, stiffness: 190 });
  }, [scale]);

  const animStyle = useAnimatedStyle(() => ({
    transform: [{ scale: scale.value }],
  }));

  return (
    <Animated.View
      style={[
        styles.successCircle,
        { backgroundColor: palette.red },
        animStyle,
      ]}>
      <CheckMarkIcon color={palette.white} size={30} />
    </Animated.View>
  );
}

export function ErrorBadge() {
  const { palette } = useTheme();
  const scale = useSharedValue(0.8);

  useEffect(() => {
    scale.value = withSpring(1, { damping: 16, stiffness: 200 });
  }, [scale]);

  const animStyle = useAnimatedStyle(() => ({
    transform: [{ scale: scale.value }],
  }));

  return (
    <Animated.View
      style={[
        styles.errorCircle,
        { borderColor: palette.red, backgroundColor: palette.redSoft },
        animStyle,
      ]}>
      <CrossIcon color={palette.red} size={26} />
    </Animated.View>
  );
}

export function AnimatedEntrance({
  delay = 0,
  children,
  style,
}: {
  delay?: number;
  children: React.ReactNode;
  style?: StyleProp<ViewStyle>;
}) {
  const opacity = useSharedValue(0);
  const translateY = useSharedValue(14);

  useEffect(() => {
    opacity.value = withDelay(
      delay,
      withTiming(1, { duration: 280, easing: Easing.out(Easing.cubic) }),
    );
    translateY.value = withDelay(
      delay,
      withSpring(0, { damping: 20, stiffness: 210 }),
    );
  }, [delay, opacity, translateY]);

  const animStyle = useAnimatedStyle(() => ({
    opacity: opacity.value,
    transform: [{ translateY: translateY.value }],
  }));

  return <Animated.View style={[style, animStyle]}>{children}</Animated.View>;
}

export function PulseLiveDot({
  color,
  size = 7,
  active = true,
}: {
  color: string;
  size?: number;
  active?: boolean;
}) {
  const pulse = useSharedValue(1);

  useEffect(() => {
    if (!active) {
      pulse.value = 1;
      return;
    }
    pulse.value = withRepeat(
      withTiming(1.45, { duration: 1100, easing: Easing.inOut(Easing.ease) }),
      -1,
      true,
    );
  }, [active, pulse]);

  const animStyle = useAnimatedStyle(() => ({
    transform: [{ scale: pulse.value }],
    opacity: active ? 2 - pulse.value * 0.65 : 0.85,
  }));

  return (
    <Animated.View
      style={[
        {
          width: size,
          height: size,
          borderRadius: size / 2,
          backgroundColor: color,
        },
        animStyle,
      ]}
    />
  );
}

const styles = StyleSheet.create({
  disabled: {
    opacity: 0.45,
  },
  track: {
    width: '100%',
    height: 7,
    borderRadius: 99,
    overflow: 'hidden',
  },
  fill: {
    height: '100%',
    borderRadius: 99,
  },
  radarBox: {
    alignItems: 'center',
    justifyContent: 'center',
  },
  radarRing: {
    position: 'absolute',
    borderWidth: 1.8,
  },
  radarCoreHalo: {
    width: 34,
    height: 34,
    borderRadius: 17,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
  },
  radarCore: {
    width: 14,
    height: 14,
    borderRadius: 7,
  },
  successCircle: {
    width: 72,
    height: 72,
    borderRadius: 36,
    alignItems: 'center',
    justifyContent: 'center',
  },
  errorCircle: {
    width: 72,
    height: 72,
    borderRadius: 36,
    borderWidth: 1.8,
    alignItems: 'center',
    justifyContent: 'center',
  },
});
