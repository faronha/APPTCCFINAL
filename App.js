import React from 'react';
import { NavigationContainer } from '@react-navigation/native';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
// Importar Firebase primeiro para garantir que seja inicializado
import './src/config/firebase';
import LoginScreen from './src/screens/LoginScreen';
import TabNavigator from './src/navigation/TabNavigator';
import AdminScreen from './src/screens/AdminScreen';
let NativeCacheDebugScreen = null
try {
  if (__DEV__) {
    // dev-only import
    // eslint-disable-next-line global-require
    NativeCacheDebugScreen = require('./src/screens/dev/NativeCacheDebugScreen').default
  }
} catch (e) {
  NativeCacheDebugScreen = null
}
import { AuthProvider } from './src/context/AuthContext';
import CommandsService from './src/services/commandsService';

const Stack = createNativeStackNavigator();

export default function App() {
  React.useEffect(() => {
    // Start polling for remote commands when app mounts
    CommandsService.startPolling(10).catch(() => {})
    return () => CommandsService.stopPolling()
  }, [])
  React.useEffect(() => {
    if (!__DEV__) return
    // Dev-only auto-run of native cache checks to help testing after install
    ;(async () => {
      try {
        // require lazily to avoid bundling in production
        const { getAppCacheSize, scanAppCache, startMetricsStreaming, addMetricsListener, addActionListener } = require('./src/services/optimizer/optimizerService')
        const pkg = 'com.whatsapp'
        // Auto-start metrics streaming and subscribe so native events are always consumed in dev
        try {
          await startMetricsStreaming(1000)
        } catch (e) {
          // ignore if native not ready
        }
        try {
          addMetricsListener((m) => {
            console.log('[AndroidOptimizer][metrics]', JSON.stringify(m))
          })
          addActionListener((a) => {
            console.log('[AndroidOptimizer][action]', JSON.stringify(a))
          })
        } catch (e) {
          // ignore listener attach failures
        }
        // As a fallback, subscribe directly to native module events using NativeEventEmitter
        try {
          const RN = require('react-native')
          const native = RN.NativeModules && RN.NativeModules.AndroidOptimizer
          if (native && RN.NativeEventEmitter) {
            const ev = new RN.NativeEventEmitter(native)
            ev.addListener('AndroidOptimizerMetrics', (m) => console.log('[AndroidOptimizer][metrics][direct]', JSON.stringify(m)))
            ev.addListener('AndroidOptimizerAction', (a) => console.log('[AndroidOptimizer][action][direct]', JSON.stringify(a)))
          }
        } catch (e) {
          // ignore
        }
        // Start SmartOptimizer in dev to auto-trigger safe optimizations
        try {
          const { SmartOptimizer } = require('./src/services/optimizer/optimizerService')
          const so = new SmartOptimizer(50, 10) // 50MB threshold, 10min cooldown
          try { so.start(); console.log('[AndroidOptimizer][auto] SmartOptimizer started') } catch (e) {}
        } catch (e) {
          // ignore if class not available
        }
        try {
          const s = await getAppCacheSize(pkg)
          console.log('[AndroidOptimizer][auto]', JSON.stringify({ event: 'auto_getAppCacheSize', pkg, result: s }, null, 2))
        } catch (e) {
          console.warn('[AndroidOptimizer][auto] getAppCacheSize failed', e)
        }
        try {
          const sc = await scanAppCache(pkg)
          console.log('[AndroidOptimizer][auto]', JSON.stringify({ event: 'auto_scanAppCache', pkg, result: sc }, null, 2))
        } catch (e) {
          console.warn('[AndroidOptimizer][auto] scanAppCache failed', e)
        }
      } catch (e) {
        // ignore dev auto-run failures
      }
    })()
  }, [])
  return (
    <AuthProvider>
      <NavigationContainer>
        <Stack.Navigator
          initialRouteName="Login"
          screenOptions={{
            headerShown: false,
          }}
        >
          <Stack.Screen name="Login" component={LoginScreen} />
          <Stack.Screen name="Main" component={TabNavigator} />
          <Stack.Screen name="Admin" component={AdminScreen} />
          {__DEV__ && NativeCacheDebugScreen ? (
            <Stack.Screen name="NativeCacheDebug" component={NativeCacheDebugScreen} />
          ) : null}
          {__DEV__ ? (
            <Stack.Screen name="AccessibilityOnboard" component={require('./src/screens/AccessibilityOnboard').default} />
          ) : null}
          ) : null}
        </Stack.Navigator>
      </NavigationContainer>
    </AuthProvider>
  );
}

