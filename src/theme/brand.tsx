import React, { createContext, useContext, useMemo } from 'react';
import { useColorScheme } from 'react-native';

export type ThemePreference = 'system' | 'light' | 'dark';
export type AccentMode = 'nearby' | 'anywhere';

export interface BrandPalette {
  isDark: boolean;
  isBlue: boolean;
  accentRgb: string;
  statusBarBg: string;
  red: string;
  redGlow: string;
  redDeep: string;
  redSoft: string;
  redTint: string;
  redBorder: string;
  white: string;
  bg: string;
  surface: string;
  surfaceAlt: string;
  cardReceive: string;
  ink: string;
  inkSecondary: string;
  inkSubtle: string;
  border: string;
  tabBg: string;
  tabBorder: string;
}

export const LIGHT_PALETTE: BrandPalette = {
  isDark: false,
  isBlue: false,
  accentRgb: '242, 38, 62',
  statusBarBg: '#EB233A',
  red: '#F2263E',
  redGlow: '#C9142B',
  redDeep: '#C8142B',
  redSoft: '#FFF0F2',
  redTint: '#FFE1E6',
  redBorder: '#FBC8D0',
  white: '#FFFFFF',
  bg: '#F7F3F4',
  surface: '#FFFFFF',
  surfaceAlt: '#F1EAEB',
  cardReceive: '#FFFFFF',
  ink: '#140B0D',
  inkSecondary: '#665458',
  inkSubtle: '#998489',
  border: '#E9DFE1',
  tabBg: '#FFFFFF',
  tabBorder: '#EAE0E2',
};

export const DARK_PALETTE: BrandPalette = {
  isDark: true,
  isBlue: false,
  accentRgb: '210, 18, 42',
  statusBarBg: '#C31127',
  red: '#F2263E',
  redGlow: '#C91229',
  redDeep: '#FF6376',
  redSoft: '#221115',
  redTint: '#36161C',
  redBorder: '#571D27',
  white: '#FFFFFF',
  bg: '#080506',
  surface: '#151012',
  surfaceAlt: '#241B1E',
  cardReceive: '#151012',
  ink: '#FFFFFF',
  inkSecondary: '#B5A1A6',
  inkSubtle: '#7A676B',
  border: '#281E21',
  tabBg: '#120D0F',
  tabBorder: '#241A1D',
};

export const BLUE_LIGHT_PALETTE: BrandPalette = {
  isDark: false,
  isBlue: true,
  accentRgb: '29, 107, 255',
  statusBarBg: '#1D6BFF',
  red: '#1D6BFF',
  redGlow: '#0F4FE8',
  redDeep: '#0D47D9',
  redSoft: '#ECF3FF',
  redTint: '#DCE8FF',
  redBorder: '#C0D7FF',
  white: '#FFFFFF',
  bg: '#F3F6FA',
  surface: '#FFFFFF',
  surfaceAlt: '#EAEFF7',
  cardReceive: '#FFFFFF',
  ink: '#09111E',
  inkSecondary: '#4E5D75',
  inkSubtle: '#8493AA',
  border: '#DFE6F2',
  tabBg: '#FFFFFF',
  tabBorder: '#DFE6F2',
};

export const BLUE_DARK_PALETTE: BrandPalette = {
  isDark: true,
  isBlue: true,
  accentRgb: '22, 82, 232',
  statusBarBg: '#1246CC',
  red: '#2E78FF',
  redGlow: '#1348D1',
  redDeep: '#6AA4FF',
  redSoft: '#0D182E',
  redTint: '#142547',
  redBorder: '#1E3C73',
  white: '#FFFFFF',
  bg: '#05080F',
  surface: '#101622',
  surfaceAlt: '#192233',
  cardReceive: '#101622',
  ink: '#FFFFFF',
  inkSecondary: '#9CA9BF',
  inkSubtle: '#687790',
  border: '#1E283B',
  tabBg: '#0B101A',
  tabBorder: '#1B2436',
};

export const BRAND = DARK_PALETTE;

export const CAT_LOGO_TRANSPARENT = require('../assets/translogo.png');
export const CAT_LOGO_SOLID = require('../assets/logo.png');

interface ThemeContextValue {
  preference: ThemePreference;
  accentMode: AccentMode;
  palette: BrandPalette;
  setPreference: (next: ThemePreference) => void;
  toggleTheme: () => void;
}

const ThemeContext = createContext<ThemeContextValue>({
  preference: 'dark',
  accentMode: 'nearby',
  palette: DARK_PALETTE,
  setPreference: () => {},
  toggleTheme: () => {},
});

export function ThemeProvider({
  preference,
  accentMode = 'nearby',
  onChangePreference,
  children,
}: {
  preference: ThemePreference;
  accentMode?: AccentMode;
  onChangePreference: (next: ThemePreference) => void;
  children: React.ReactNode;
}) {
  const systemScheme = useColorScheme();
  const isDark =
    preference === 'dark' ||
    (preference === 'system' && systemScheme === 'dark');

  const palette = useMemo(() => {
    if (accentMode === 'anywhere') {
      return isDark ? BLUE_DARK_PALETTE : BLUE_LIGHT_PALETTE;
    }
    return isDark ? DARK_PALETTE : LIGHT_PALETTE;
  }, [accentMode, isDark]);

  const value = useMemo<ThemeContextValue>(
    () => ({
      preference,
      accentMode,
      palette,
      setPreference: onChangePreference,
      toggleTheme: () => {
        onChangePreference(isDark ? 'light' : 'dark');
      },
    }),
    [preference, accentMode, palette, isDark, onChangePreference],
  );

  return (
    <ThemeContext.Provider value={value}>{children}</ThemeContext.Provider>
  );
}

export function useTheme() {
  return useContext(ThemeContext);
}
