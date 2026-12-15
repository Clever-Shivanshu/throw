import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  AppState,
  BackHandler,
  Linking,
  StatusBar,
  StyleSheet,
} from 'react-native';
import Animated, {
  Easing,
  FadeIn,
  interpolateColor,
  useAnimatedStyle,
  useSharedValue,
  withTiming,
} from 'react-native-reanimated';
import { SafeAreaProvider, SafeAreaView } from 'react-native-safe-area-context';
import { ThrowAnywhere } from './src/native/ThrowAnywhere';
import {
  ActiveNearbySessionState,
  EnvironmentStatus,
  ThrowNearby,
  TransferHistoryItem,
} from './src/native/ThrowNearby';
import { ThrowSystemGesture } from './src/native/ThrowSystemGesture';
import { AnywhereReceiveScreen } from './src/screens/AnywhereReceiveScreen';
import { AnywhereSendScreen } from './src/screens/AnywhereSendScreen';
import { HistoryScreen } from './src/screens/HistoryScreen';
import { HomeScreen } from './src/screens/HomeScreen';
import { ReceiveScreen } from './src/screens/ReceiveScreen';
import { SendScreen } from './src/screens/SendScreen';
import { SettingsScreen } from './src/screens/SettingsScreen';
import { SetupGuideScreen } from './src/screens/SetupGuideScreen';
import { SystemGestureScreen } from './src/screens/SystemGestureScreen';
import {
  AccentMode,
  ThemePreference,
  ThemeProvider,
  useTheme,
} from './src/theme/brand';
import { parseThrowDeepLink } from './src/utils/deepLink';

type Route =
  | 'home'
  | 'send'
  | 'receive'
  | 'anywhere_send'
  | 'anywhere_receive'
  | 'system_gesture'
  | 'history'
  | 'settings'
  | 'setup';

export default function App() {
  const [themePref, setThemePref] = useState<ThemePreference>('dark');
  const [homeMode, setHomeMode] = useState<AccentMode>('nearby');
  const [route, setRoute] = useState<Route>('home');

  useEffect(() => {
    ThrowSystemGesture.getThemeMode()
      .then(mode => {
        if (mode === 'light' || mode === 'dark' || mode === 'system') {
          setThemePref(mode);
        }
      })
      .catch(() => {});
  }, []);

  const handleThemeChange = useCallback((next: ThemePreference) => {
    setThemePref(next);
    ThrowSystemGesture.setThemeMode(next).catch(() => {});
  }, []);

  const activeAccentMode: AccentMode =
    route === 'anywhere_send' ||
    route === 'anywhere_receive' ||
    (homeMode === 'anywhere' &&
      (route === 'home' || route === 'history' || route === 'settings'))
      ? 'anywhere'
      : 'nearby';

  return (
    <SafeAreaProvider>
      <ThemeProvider
        preference={themePref}
        accentMode={activeAccentMode}
        onChangePreference={handleThemeChange}>
        <AppShell
          route={route}
          setRoute={setRoute}
          homeMode={homeMode}
          setHomeMode={setHomeMode}
        />
      </ThemeProvider>
    </SafeAreaProvider>
  );
}

function AppShell({
  route,
  setRoute,
  homeMode,
  setHomeMode,
}: {
  route: Route;
  setRoute: React.Dispatch<React.SetStateAction<Route>>;
  homeMode: AccentMode;
  setHomeMode: React.Dispatch<React.SetStateAction<AccentMode>>;
}) {
  const { palette } = useTheme();
  const [envStatus, setEnvStatus] = useState<EnvironmentStatus | null>(null);
  const [airShareActive, setAirShareActive] = useState(false);
  const [anywhereConfigured, setAnywhereConfigured] = useState(false);
  const [historyItems, setHistoryItems] = useState<TransferHistoryItem[]>([]);
  const [backgroundNearby, setBackgroundNearby] =
    useState<ActiveNearbySessionState | null>(null);
  const [radioPrompted, setRadioPrompted] = useState(false);
  const [deepLinkTarget, setDeepLinkTarget] = useState<{
    code: string;
    nonce: number;
  } | null>(null);
  const hasDeepLinkRef = useRef(false);

  const refreshBackgroundNearby = useCallback(async () => {
    try {
      const snap = await ThrowNearby.getActiveSessionState();
      if (
        snap &&
        snap.role !== 'idle' &&
        snap.state !== 'idle' &&
        snap.state !== 'completed' &&
        snap.state !== 'error'
      ) {
        setBackgroundNearby(snap);
      } else {
        setBackgroundNearby(null);
      }
    } catch {
      setBackgroundNearby(null);
    }
  }, []);

  const bgFromRef = useRef(palette.bg);
  const bgToRef = useRef(palette.bg);
  const bgAnim = useSharedValue(1);
  const [, setBgTick] = useState(0);

  useEffect(() => {
    if (bgToRef.current !== palette.bg) {
      bgFromRef.current = bgToRef.current;
      bgToRef.current = palette.bg;
      bgAnim.value = 0;
      bgAnim.value = withTiming(1, {
        duration: 360,
        easing: Easing.out(Easing.cubic),
      });
      setBgTick(t => t + 1);
    }
  }, [palette.bg, bgAnim]);

  const animatedSafeBg = useAnimatedStyle(() => ({
    backgroundColor: interpolateColor(
      bgAnim.value,
      [0, 1],
      [bgFromRef.current, bgToRef.current],
    ),
  }));

  const handleIncomingDeepLink = useCallback(
    (url: string | null | undefined) => {
      const code = parseThrowDeepLink(url);
      if (!code) return false;
      hasDeepLinkRef.current = true;
      setHomeMode('anywhere');
      setDeepLinkTarget({ code, nonce: Date.now() });
      setRoute(prev => {
        if (prev === 'send' || prev === 'receive') {
          ThrowNearby.stopAll().catch(() => {});
        }
        return 'anywhere_receive';
      });
      return true;
    },
    [setHomeMode, setRoute],
  );

  const refreshEnv = useCallback(async () => {
    try {
      const status = await ThrowNearby.getEnvironmentStatus();
      setEnvStatus(status);
    } catch {
      // Ignore bridge error while booting
    }
  }, []);

  const refreshAnywhereConfig = useCallback(async () => {
    try {
      const cfg = await ThrowAnywhere.getConfig();
      setAnywhereConfigured(Boolean(cfg.serverUrl && cfg.serverUrl.trim()));
    } catch {
      // Ignore
    }
  }, []);

  const refreshHistory = useCallback(async () => {
    try {
      const items = await ThrowNearby.getTransferHistory();
      setHistoryItems(items || []);
    } catch {
      // Ignore transient bridge errors
    }
  }, []);

  const navigateTo = useCallback(
    (next: Route) => {
      if ((route === 'send' || route === 'receive') && next !== route) {
        ThrowNearby.stopAll().catch(() => {});
        setBackgroundNearby(null);
      }
      if (
        (route === 'anywhere_send' || route === 'anywhere_receive') &&
        next !== route
      ) {
        ThrowAnywhere.cancelSession().catch(() => {});
      }
      setRoute(next);
      refreshEnv();
      refreshHistory();
      refreshAnywhereConfig();
      refreshBackgroundNearby();
    },
    [
      route,
      setRoute,
      refreshEnv,
      refreshHistory,
      refreshAnywhereConfig,
      refreshBackgroundNearby,
    ],
  );

  const minimizeToHome = useCallback(() => {
    setRoute('home');
    refreshBackgroundNearby();
    refreshHistory();
  }, [setRoute, refreshBackgroundNearby, refreshHistory]);

  const resumeTransferRoute = useCallback(
    (role: 'send' | 'receive') => {
      setHomeMode('nearby');
      setRoute(role);
    },
    [setHomeMode, setRoute],
  );

  useEffect(() => {
    ThrowSystemGesture.applySystemBarAppearance(palette.isDark).catch(() => {});
  }, [palette.isDark]);

  const checkPendingNotificationRoute = useCallback(() => {
    ThrowNearby.consumePendingTransferRoute()
      .then(notifRoute => {
        if (!notifRoute) return;
        if (notifRoute === 'send' || notifRoute === 'receive') {
          setHomeMode('nearby');
          setRoute(notifRoute);
        } else if (
          notifRoute === 'anywhere_send' ||
          notifRoute === 'anywhere_receive'
        ) {
          setHomeMode('anywhere');
          setRoute(notifRoute);
        }
      })
      .catch(() => {});
  }, [setHomeMode, setRoute]);

  useEffect(() => {
    Linking.getInitialURL()
      .then(url => {
        handleIncomingDeepLink(url);
      })
      .catch(() => {});

    const urlSub = Linking.addEventListener('url', evt => {
      handleIncomingDeepLink(evt.url);
    });

    ThrowSystemGesture.hasCompletedSetup()
      .then(done => {
        if (!done && !hasDeepLinkRef.current) {
          setRoute('setup');
        }
      })
      .catch(() => {});

    ThrowSystemGesture.consumePendingShareNavigation()
      .then(shouldOpen => {
        if (shouldOpen && !hasDeepLinkRef.current) {
          setRoute('system_gesture');
        }
      })
      .catch(() => {});

    checkPendingNotificationRoute();

    ThrowSystemGesture.getState()
      .then(st => {
        setAirShareActive(Boolean(st.serviceRunning));
      })
      .catch(() => {});

    refreshHistory();
    refreshAnywhereConfig();
    refreshBackgroundNearby();

    const sub = ThrowSystemGesture.onStateChange(st => {
      setAirShareActive(Boolean(st.serviceRunning));
      if (st.sessionPhase === 'completed') {
        refreshHistory();
      }
    });
    const nbStateSub = ThrowNearby.onStateChange(() => {
      refreshBackgroundNearby();
    });
    const nbProgSub = ThrowNearby.onTransferProgress(prog => {
      setBackgroundNearby(prev =>
        prev
          ? {
              ...prev,
              state: 'transferring',
              progress: prog,
            }
          : prev,
      );
    });
    return () => {
      urlSub.remove();
      sub.remove();
      nbStateSub.remove();
      nbProgSub.remove();
    };
  }, [
    handleIncomingDeepLink,
    checkPendingNotificationRoute,
    refreshHistory,
    refreshAnywhereConfig,
    refreshBackgroundNearby,
    setRoute,
  ]);

  useEffect(() => {
    refreshEnv();
    const sub = AppState.addEventListener('change', state => {
      if (state === 'active') {
        refreshEnv();
        refreshHistory();
        refreshAnywhereConfig();
        refreshBackgroundNearby();
        checkPendingNotificationRoute();
        ThrowSystemGesture.consumePendingShareNavigation()
          .then(shouldOpen => {
            if (shouldOpen) {
              setRoute('system_gesture');
            }
          })
          .catch(() => {});
      }
    });
    return () => sub.remove();
  }, [
    refreshEnv,
    refreshHistory,
    refreshAnywhereConfig,
    refreshBackgroundNearby,
    checkPendingNotificationRoute,
    setRoute,
  ]);

  useEffect(() => {
    if (
      route !== 'home' ||
      homeMode !== 'nearby' ||
      radioPrompted ||
      !envStatus
    ) {
      return;
    }
    if (!envStatus.bluetoothEnabled || (!envStatus.wifiEnabled && !envStatus.hotspotActive)) {
      setRadioPrompted(true);
      // Attempt silent OS radio enable on startup; avoid interrupting user with unsolicited popups
      ThrowNearby.trySilentRadiosOnStart()
        .then(() => refreshEnv())
        .catch(() => {});
    }
  }, [route, homeMode, radioPrompted, envStatus, refreshEnv]);

  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      if (route !== 'home' && route !== 'setup') {
        navigateTo('home');
        return true;
      }
      if (route === 'setup') {
        ThrowSystemGesture.setSetupCompleted(true).catch(() => {});
        navigateTo('home');
        return true;
      }
      return false;
    });
    return () => sub.remove();
  }, [route, navigateTo]);

  const handleFinishSetup = useCallback(() => {
    ThrowSystemGesture.setSetupCompleted(true).catch(() => {});
    navigateTo('home');
  }, [navigateTo]);

  const handleTriggerRadiosPopup = useCallback(async () => {
    try {
      await ThrowNearby.requestRequiredPermissions().catch(() => {});
      await ThrowNearby.ensureRadiosEnabledWithPopups();
      await refreshEnv();
    } catch {
      refreshEnv();
    }
  }, [refreshEnv]);

  const handleClearHistory = useCallback(async () => {
    await ThrowNearby.clearTransferHistory().catch(() => {});
    setHistoryItems([]);
  }, []);

  const handleOpenHistoryItem = useCallback((item: TransferHistoryItem) => {
    if (!item.uri) return;
    if (item.viaAir) {
      ThrowSystemGesture.openSavedTarget(item.uri, item.mimeType || '*/*').catch(
        () => {},
      );
    } else {
      ThrowNearby.openReceivedFile(item.uri, item.mimeType || '*/*').catch(
        () => {},
      );
    }
  }, []);

  return (
    <Animated.View style={[styles.safe, animatedSafeBg]}>
      <SafeAreaView style={styles.safe} edges={['top', 'bottom']}>
        <StatusBar
          barStyle="light-content"
          backgroundColor={palette.statusBarBg}
        />

        <Animated.View
          key={route}
          entering={FadeIn.duration(210)}
          style={styles.content}>
          {route === 'home' && (
            <HomeScreen
              mode={homeMode}
              onChangeMode={setHomeMode}
              envStatus={envStatus}
              airShareActive={airShareActive}
              anywhereConfigured={anywhereConfigured}
              backgroundTransfer={backgroundNearby}
              onResumeTransfer={resumeTransferRoute}
              historyItems={historyItems}
              onRefreshEnv={refreshEnv}
              onTriggerRadiosPopup={handleTriggerRadiosPopup}
              onSelectSend={() => setRoute('send')}
              onSelectReceive={() => setRoute('receive')}
              onSelectAnywhereSend={() => navigateTo('anywhere_send')}
              onSelectAnywhereReceive={() => navigateTo('anywhere_receive')}
              onSelectSystemGesture={() => navigateTo('system_gesture')}
              onOpenHistory={() => navigateTo('history')}
              onOpenSettings={() => navigateTo('settings')}
              onOpenHistoryItem={handleOpenHistoryItem}
            />
          )}
          {route === 'send' && (
            <SendScreen
              envStatus={envStatus}
              onRefreshEnv={refreshEnv}
              onBack={() => navigateTo('home')}
              onMinimize={minimizeToHome}
              onTransferCompleted={() => {
                refreshHistory();
                setBackgroundNearby(null);
              }}
            />
          )}
          {route === 'receive' && (
            <ReceiveScreen
              envStatus={envStatus}
              onRefreshEnv={refreshEnv}
              onBack={() => navigateTo('home')}
              onMinimize={minimizeToHome}
              onTransferCompleted={() => {
                refreshHistory();
                setBackgroundNearby(null);
              }}
            />
          )}
          {route === 'anywhere_send' && (
            <AnywhereSendScreen
              onBack={() => navigateTo('home')}
              onOpenSettings={() => navigateTo('settings')}
              onTransferCompleted={refreshHistory}
            />
          )}
          {route === 'anywhere_receive' && (
            <AnywhereReceiveScreen
              initialCode={deepLinkTarget?.code}
              deepLinkNonce={deepLinkTarget?.nonce}
              onBack={() => navigateTo('home')}
              onOpenSettings={() => navigateTo('settings')}
              onTransferCompleted={refreshHistory}
            />
          )}
          {route === 'system_gesture' && (
            <SystemGestureScreen
              onBack={() => navigateTo('home')}
              onOpenSettings={() => navigateTo('settings')}
              onAirStateChange={setAirShareActive}
            />
          )}
          {route === 'history' && (
            <HistoryScreen
              items={historyItems}
              onRefresh={refreshHistory}
              onClear={handleClearHistory}
              onOpenItem={handleOpenHistoryItem}
              onBack={() => navigateTo('home')}
            />
          )}
          {route === 'settings' && (
            <SettingsScreen
              envStatus={envStatus}
              onRefreshEnv={refreshEnv}
              onAnywhereConfigSaved={refreshAnywhereConfig}
              onOpenSetup={() => navigateTo('setup')}
              onBack={() => navigateTo('home')}
            />
          )}
          {route === 'setup' && (
            <SetupGuideScreen
              envStatus={envStatus}
              onRefreshEnv={refreshEnv}
              onDone={handleFinishSetup}
            />
          )}
        </Animated.View>
      </SafeAreaView>
    </Animated.View>
  );
}

const styles = StyleSheet.create({
  safe: {
    flex: 1,
  },
  content: {
    flex: 1,
  },
});
