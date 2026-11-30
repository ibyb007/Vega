import React, {useCallback, useEffect, useRef, useState} from 'react';
import {
  Animated,
  AppState,
  BackHandler,
  Easing,
  Modal,
  ScrollView,
  StyleSheet,
  Text,
  View,
  findNodeHandle,
} from 'react-native';
import LinearGradient from 'react-native-linear-gradient';
import MaterialCommunityIcons from '@expo/vector-icons/MaterialCommunityIcons';
import {TVFocusablePressable} from './TVFocusablePressable';
import useUpdatePanelStore from '../../lib/zustand/updatePanelStore';
import {
  cancelUpdateDownload,
  installDownloadedUpdate,
  useUpdateStore,
} from '../../lib/services/AppUpdater';

/**
 * Top update banner modeled on NuvioTV's `UpdateBanner` / `UpdateBannerHost`,
 * keeping Vega's 6-part parallel APK downloader (`AppUpdateModule`) and full-
 * banner left-to-right sweeping progress fill.
 *
 * Rendered inline at the top of the viewport layout column (never an
 * absolute/modal overlay over native RecyclerView surfaces), eliminating the
 * half-screen black clipping issue on Android TV while keeping live content
 * below accessible via D-pad Down.
 */

const ACCENT = '138,92,246';

const toPlainNotes = (notes?: string): string => {
  if (!notes) return '';
  return notes
    .replace(/\r/g, '')
    .replace(/```[\s\S]*?```/g, '')
    .replace(/!\[[^\]]*\]\([^)]*\)/g, '')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/^\s{0,3}#{1,6}\s*/gm, '')
    .replace(/^\s*[-*+]\s+/gm, '• ')
    .replace(/(\*\*|__|`)/g, '')
    .replace(/\s*\([0-9a-f]{7,40}\)\s*$/gm, '')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
};

const formatBytes = (n: number): string => {
  if (!Number.isFinite(n) || n <= 0) return '';
  const mb = n / (1024 * 1024);
  return mb >= 100 ? `${mb.toFixed(0)} MB` : `${mb.toFixed(1)} MB`;
};

const formatEta = (seconds: number): string => {
  if (!Number.isFinite(seconds) || seconds < 0) return '';
  const s = Math.ceil(seconds);
  if (s < 60) return `${s}s left`;
  return `${Math.floor(s / 60)}m ${String(s % 60).padStart(2, '0')}s left`;
};

const BannerCircleButton = ({
  icon,
  disabled,
  onPress,
  onFocusChange,
  buttonRef,
  nextFocusLeft,
  nextFocusRight,
  nextFocusUp,
}: {
  icon: string;
  disabled?: boolean;
  onPress: () => void;
  onFocusChange?: (focused: boolean) => void;
  buttonRef?: (node: View | null) => void;
  nextFocusLeft?: number;
  nextFocusRight?: number;
  nextFocusUp?: number;
}) => {
  if (disabled) {
    return (
      <View style={[styles.circleBtnInner, styles.circleBtnDisabled]}>
        <MaterialCommunityIcons name={icon as any} size={20} color="rgba(255,255,255,0.35)" />
      </View>
    );
  }
  return (
    <TVFocusablePressable
      ref={buttonRef}
      scaleFocused={1.08}
      focusedBorderColor="#FFFFFF"
      borderRadius={21}
      nextFocusLeft={nextFocusLeft}
      nextFocusRight={nextFocusRight}
      nextFocusUp={nextFocusUp}
      onFocusChange={onFocusChange}
      onPress={onPress}>
      {({focused}) => (
        <View style={[styles.circleBtnInner, focused && styles.circleBtnFocused]}>
          <MaterialCommunityIcons name={icon as any} size={20} color="#FFFFFF" />
        </View>
      )}
    </TVFocusablePressable>
  );
};

const BannerPillButton = ({
  label,
  icon,
  preferred,
  onPress,
  onFocusChange,
  buttonRef,
  nextFocusLeft,
  nextFocusRight,
  nextFocusUp,
}: {
  label: string;
  icon?: string;
  preferred?: boolean;
  onPress: () => void;
  onFocusChange?: (focused: boolean) => void;
  buttonRef?: (node: View | null) => void;
  nextFocusLeft?: number;
  nextFocusRight?: number;
  nextFocusUp?: number;
}) => (
  <TVFocusablePressable
    ref={buttonRef}
    hasTVPreferredFocus={preferred}
    scaleFocused={1.05}
    focusedBorderColor="#FFFFFF"
    borderRadius={999}
    nextFocusLeft={nextFocusLeft}
    nextFocusRight={nextFocusRight}
    nextFocusUp={nextFocusUp}
    onFocusChange={onFocusChange}
    onPress={onPress}
    style={styles.pillBtn}>
    {({focused}) => (
      <View style={[styles.pillBtnInner, focused && styles.pillBtnFocused]}>
        {icon ? <MaterialCommunityIcons name={icon as any} size={17} color="#FFFFFF" /> : null}
        <Text style={styles.pillBtnText}>{label}</Text>
      </View>
    )}
  </TVFocusablePressable>
);

const UpdateGlassPanel = () => {
  const panel = useUpdatePanelStore(s => s.panel);
  const dismiss = useUpdatePanelStore(s => s.dismiss);
  const status = useUpdateStore(s => s.status);
  const progress = useUpdateStore(s => s.progress);
  const received = useUpdateStore(s => s.received);
  const total = useUpdateStore(s => s.total);
  const speedBps = useUpdateStore(s => s.speedBps);
  const error = useUpdateStore(s => s.error);
  const releaseSize = useUpdateStore(s => s.release?.apkSize || 0);

  const downloading = status === 'downloading';
  const ready = status === 'ready';
  const failed = status === 'error';

  const [notesModalOpen, setNotesModalOpen] = useState(false);
  const [bannerFocused, setBannerFocused] = useState(false);
  const notesScrollRef = useRef<ScrollView | null>(null);
  const notesScrollYRef = useRef(0);

  const [handles, setHandles] = useState<{
    info?: number;
    cta?: number;
    close?: number;
  }>({});

  const setSlotHandle = useCallback(
    (slot: 'info' | 'cta' | 'close', node: View | null) => {
      if (!node) return;
      const h = findNodeHandle(node) ?? undefined;
      setHandles(prev => (prev[slot] === h ? prev : {...prev, [slot]: h}));
    },
    [],
  );
  const bindInfoRef = useCallback((node: View | null) => setSlotHandle('info', node), [setSlotHandle]);
  const bindCtaRef = useCallback((node: View | null) => setSlotHandle('cta', node), [setSlotHandle]);
  const bindCloseRef = useCallback((node: View | null) => setSlotHandle('close', node), [setSlotHandle]);

  useEffect(() => {
    if (!panel) {
      setHandles({});
      setNotesModalOpen(false);
      setBannerFocused(false);
    }
  }, [panel]);

  // Resume install check cleanly when returning from Android "Unknown apps" settings.
  useEffect(() => {
    if (!panel || !ready || !error) return;
    const sub = AppState.addEventListener('change', state => {
      if (state === 'active') {
        installDownloadedUpdate();
      }
    });
    return () => sub.remove();
  }, [panel, ready, error]);

  // Smooth horizontal fill across the entire banner matching NuvioTV's UpdateBanner.
  const fill = useRef(new Animated.Value(0)).current;
  const target = ready ? 1 : downloading ? Math.max(0, Math.min(1, progress)) : 0;
  useEffect(() => {
    Animated.timing(fill, {
      toValue: target,
      duration: target === 0 ? 0 : 220,
      easing: Easing.out(Easing.quad),
      useNativeDriver: false,
    }).start();
  }, [fill, target]);

  // Back dismisses / cancels when focus is inside the banner, leaving Back free
  // on underlying screens once the user arrows Down into Home.
  useEffect(() => {
    if (!panel || notesModalOpen || !bannerFocused) return;
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      if (downloading) cancelUpdateDownload();
      else dismiss();
      return true;
    });
    return () => sub.remove();
  }, [panel, notesModalOpen, bannerFocused, downloading, dismiss]);

  if (!panel) return null;

  const notes = toPlainNotes(panel.notes);
  const knownSize = total > 0 ? total : releaseSize;
  const sizeLabel = formatBytes(knownSize);
  const pct = Math.round(Math.min(1, Math.max(0, progress)) * 100);

  const headerParts = [`v${panel.newVersion}`];
  if (sizeLabel) headerParts.push(sizeLabel);

  let subtitle = `Update available (${panel.installedVersion} → ${panel.newVersion})`;
  if (downloading) {
    if (knownSize > 0 && received > 0) {
      const eta = speedBps > 0 ? formatEta((knownSize - received) / speedBps) : '';
      subtitle = [
        `Downloading ${pct}%`,
        `${formatBytes(received)} / ${formatBytes(knownSize)}`,
        speedBps > 0 ? `${formatBytes(speedBps)}/s` : '',
        eta,
      ]
        .filter(Boolean)
        .join(' · ');
    } else {
      subtitle = 'Preparing download…';
    }
  } else if (ready) {
    subtitle = error || 'Download complete — Tap Install to finish updating.';
  } else if (failed) {
    subtitle = error || 'Update download failed.';
  }

  const ctaLabel = downloading
    ? 'Cancel'
    : ready
    ? 'Install'
    : failed
    ? 'Retry'
    : 'Download';
  const ctaIcon = downloading
    ? 'close'
    : ready
    ? 'package-variant-closed'
    : failed
    ? 'refresh'
    : 'download';
  const onCtaPress = downloading
    ? cancelUpdateDownload
    : ready
    ? () => {
        installDownloadedUpdate();
      }
    : panel.onUpdate;

  const fillWidth = fill.interpolate({
    inputRange: [0, 1],
    outputRange: ['0%', '100%'],
  });

  return (
    <View style={styles.bannerHost}>
      <View style={styles.bannerContainer}>
        {/* Sweeping gradient fill across the full banner while downloading multi-part chunks. */}
        <Animated.View pointerEvents="none" style={[styles.fillClip, {width: fillWidth}]}>
          <LinearGradient
            colors={[`rgba(${ACCENT},0.55)`, 'rgba(167,139,250,0.34)']}
            start={{x: 0, y: 0}}
            end={{x: 1, y: 0}}
            style={StyleSheet.absoluteFill}
          />
          <View style={styles.fillEdge} />
        </Animated.View>

        <View style={styles.row}>
          {ready ? (
            <View style={styles.readyBadge}>
              <MaterialCommunityIcons name="check" size={18} color="#FFFFFF" />
            </View>
          ) : (
            <MaterialCommunityIcons
              name={failed ? 'alert-circle-outline' : 'cloud-download-outline'}
              size={26}
              color={failed ? '#FCA5A5' : '#FFFFFF'}
              style={styles.leadIcon}
            />
          )}

          <View style={styles.textCol}>
            <View style={styles.titleRow}>
              <Text numberOfLines={1} style={styles.headline}>
                {headerParts.join(' • ')}
              </Text>
              {panel.prerelease ? (
                <View style={styles.tag}>
                  <Text style={styles.tagText}>CANARY</Text>
                </View>
              ) : null}
            </View>
            <Text numberOfLines={2} style={[styles.subtitle, failed && styles.subtitleError]}>
              {subtitle}
            </Text>
          </View>

          <BannerCircleButton
            buttonRef={bindInfoRef}
            icon="information-outline"
            disabled={!notes}
            nextFocusLeft={handles.info}
            nextFocusRight={handles.cta}
            nextFocusUp={handles.info}
            onFocusChange={setBannerFocused}
            onPress={() => {
              notesScrollYRef.current = 0;
              setNotesModalOpen(true);
            }}
          />

          <BannerPillButton
            buttonRef={bindCtaRef}
            label={ctaLabel}
            icon={ctaIcon}
            preferred
            nextFocusLeft={notes ? handles.info : handles.cta}
            nextFocusRight={!downloading ? handles.close : handles.cta}
            nextFocusUp={handles.cta}
            onFocusChange={setBannerFocused}
            onPress={onCtaPress}
          />

          {!downloading ? (
            <BannerCircleButton
              buttonRef={bindCloseRef}
              icon="close"
              nextFocusLeft={handles.cta}
              nextFocusRight={handles.close}
              nextFocusUp={handles.close}
              onFocusChange={setBannerFocused}
              onPress={dismiss}
            />
          ) : null}
        </View>

        <View pointerEvents="none" style={styles.bottomDivider} />
      </View>

      {/* Scrollable Release Notes Modal matching NuvioTV UpdateReleaseNotesDialog. */}
      <Modal
        visible={notesModalOpen}
        transparent
        animationType="fade"
        onRequestClose={() => setNotesModalOpen(false)}>
        <View style={styles.modalBackdrop}>
          <View style={styles.modalCard}>
            <View style={styles.modalHeader}>
              <View style={styles.modalHeaderText}>
                <Text style={styles.modalTitle}>Release Notes</Text>
                <Text style={styles.modalSubtitle}>
                  Vega TV {panel.newVersion} ({panel.installedVersion} → {panel.newVersion})
                </Text>
              </View>
              <TVFocusablePressable
                hasTVPreferredFocus
                scaleFocused={1.06}
                focusedBorderColor="#FFFFFF"
                borderRadius={999}
                onPress={() => setNotesModalOpen(false)}
                style={styles.modalCloseBtn}>
                {({focused}) => (
                  <View style={[styles.modalCloseInner, focused && styles.modalCloseFocused]}>
                    <Text style={styles.modalCloseText}>Close</Text>
                  </View>
                )}
              </TVFocusablePressable>
            </View>

            <View style={styles.modalDivider} />

            <ScrollView
              ref={notesScrollRef}
              style={styles.notesScroll}
              contentContainerStyle={styles.notesContent}
              onScroll={e => {
                notesScrollYRef.current = e.nativeEvent.contentOffset.y;
              }}
              scrollEventThrottle={16}>
              <TVFocusablePressable
                scaleFocused={1}
                focusedBorderColor={`rgba(${ACCENT},0.75)`}
                borderRadius={12}
                onPress={() => {
                  notesScrollRef.current?.scrollTo({
                    y: notesScrollYRef.current + 120,
                    animated: true,
                  });
                }}>
                {() => (
                  <View style={styles.notesBox}>
                    <Text style={styles.notesBody}>
                      {notes || 'No release notes provided for this build.'}
                    </Text>
                  </View>
                )}
              </TVFocusablePressable>
            </ScrollView>
          </View>
        </View>
      </Modal>
    </View>
  );
};

const styles = StyleSheet.create({
  bannerHost: {
    width: '100%',
    backgroundColor: '#13131A',
  },
  bannerContainer: {
    width: '100%',
    minHeight: 74,
    backgroundColor: '#141520',
    justifyContent: 'center',
    overflow: 'hidden',
  },
  fillClip: {
    position: 'absolute',
    top: 0,
    bottom: 0,
    left: 0,
    overflow: 'hidden',
  },
  fillEdge: {
    position: 'absolute',
    top: 0,
    bottom: 0,
    right: 0,
    width: 2,
    backgroundColor: 'rgba(255,255,255,0.65)',
  },
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingHorizontal: 28,
    paddingVertical: 10,
    gap: 12,
  },
  leadIcon: {
    flexShrink: 0,
  },
  readyBadge: {
    width: 28,
    height: 28,
    borderRadius: 14,
    backgroundColor: '#22C55E',
    alignItems: 'center',
    justifyContent: 'center',
    flexShrink: 0,
  },
  textCol: {
    flex: 1,
    justifyContent: 'center',
  },
  titleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  headline: {
    color: '#FFFFFF',
    fontSize: 16,
    fontWeight: '700',
    flexShrink: 1,
  },
  tag: {
    backgroundColor: 'rgba(250, 204, 21, 0.22)',
    borderColor: 'rgba(250, 204, 21, 0.55)',
    borderWidth: 1,
    borderRadius: 5,
    paddingHorizontal: 6,
    paddingVertical: 1,
  },
  tagText: {
    color: '#FDE68A',
    fontSize: 10,
    fontWeight: '800',
    letterSpacing: 0.6,
  },
  subtitle: {
    color: '#D1D5DB',
    fontSize: 13,
    marginTop: 2,
  },
  subtitleError: {
    color: '#FCA5A5',
  },
  circleBtnInner: {
    width: 42,
    height: 42,
    borderRadius: 21,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255,255,255,0.10)',
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.16)',
  },
  circleBtnFocused: {
    backgroundColor: `rgba(${ACCENT},0.75)`,
    borderColor: '#FFFFFF',
  },
  circleBtnDisabled: {
    opacity: 0.45,
  },
  pillBtn: {
    overflow: 'hidden',
  },
  pillBtnInner: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 7,
    paddingHorizontal: 18,
    paddingVertical: 9,
    borderRadius: 999,
    backgroundColor: `rgba(${ACCENT},0.72)`,
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.28)',
  },
  pillBtnFocused: {
    backgroundColor: `rgba(${ACCENT},0.98)`,
    borderColor: '#FFFFFF',
  },
  pillBtnText: {
    color: '#FFFFFF',
    fontSize: 14,
    fontWeight: '700',
  },
  bottomDivider: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
    height: 1,
    backgroundColor: 'rgba(255,255,255,0.14)',
  },
  modalBackdrop: {
    flex: 1,
    backgroundColor: 'rgba(0, 0, 0, 0.72)',
    justifyContent: 'center',
    alignItems: 'center',
    padding: 24,
  },
  modalCard: {
    width: 640,
    maxWidth: '88%',
    maxHeight: '80%',
    backgroundColor: '#161722',
    borderRadius: 18,
    padding: 22,
    borderWidth: 1,
    borderColor: 'rgba(255,255,255,0.16)',
  },
  modalHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  modalHeaderText: {
    flex: 1,
  },
  modalTitle: {
    color: '#FFFFFF',
    fontSize: 20,
    fontWeight: '800',
  },
  modalSubtitle: {
    color: '#9CA3AF',
    fontSize: 13,
    marginTop: 2,
  },
  modalCloseBtn: {
    overflow: 'hidden',
  },
  modalCloseInner: {
    paddingHorizontal: 18,
    paddingVertical: 8,
    borderRadius: 999,
    backgroundColor: 'rgba(255,255,255,0.12)',
  },
  modalCloseFocused: {
    backgroundColor: `rgba(${ACCENT},0.88)`,
  },
  modalCloseText: {
    color: '#FFFFFF',
    fontSize: 14,
    fontWeight: '700',
  },
  modalDivider: {
    height: 1,
    backgroundColor: 'rgba(255,255,255,0.12)',
    marginVertical: 14,
  },
  notesScroll: {
    flexGrow: 0,
    maxHeight: 360,
  },
  notesContent: {
    paddingBottom: 6,
  },
  notesBox: {
    backgroundColor: 'rgba(255,255,255,0.05)',
    borderRadius: 12,
    padding: 16,
  },
  notesBody: {
    color: '#E5E7EB',
    fontSize: 14,
    lineHeight: 22,
  },
});

export default UpdateGlassPanel;
