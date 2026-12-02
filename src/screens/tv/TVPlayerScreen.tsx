import usePlaybackPrefsStore, { getPlaybackPrefs, pickPreferredStream, findPreferredAudioIndex } from '../../lib/zustand/playbackPrefsStore';
import React, { useRef, useState, useEffect, useCallback, useMemo } from 'react';
import {
  View,
  Text,
  Image,
  StyleSheet,
  ActivityIndicator,
  ToastAndroid,
  Modal,
  BackHandler,
  ScrollView,
} from 'react-native';
import Video, {
  VegaPlayerRef as VideoRef,
  SelectedTrackType,
  SelectedVideoTrackType,
  ResizeMode,
} from '../../lib/native/VegaPlayer';
import LinearGradient from 'react-native-linear-gradient';
import MaterialCommunityIcons from '@expo/vector-icons/MaterialCommunityIcons';
import { PlaybackSession } from '../../lib/native/PlaybackSession';
import { TVFocusablePressable } from '../../components/tv/TVFocusablePressable';
import useContentStore from '../../lib/zustand/contentStore';
import useContinueWatchingStore from '../../lib/zustand/continueWatchingStore';
import useSettingsStore, { AudioBoostProfile } from '../../lib/zustand/settingsStore';
import { providerManager } from '../../lib/services/ProviderManager';
import { isStremioProvider, prefetchStremioStreams } from '../../lib/services/stremioAddon';
import { launchVideo } from '../../lib/services/PlayerLauncher';
import { settingsStorage } from '../../lib/storage';
import { formatEpisodeLabel as formatSeasonEpisodeLabel } from '../../lib/utils/episodeParsing';
import { fetchIntroDbSegments } from '../../lib/services/theIntroDbService';
import { extractImageAccent } from '../../lib/imageAccent';
import {
  SUBTITLE_ADDONS,
  fetchEnglishAddonSubtitles,
} from '../../lib/services/stremioSubtitles';
import type { SubtitleAddon, AddonSubtitle } from '../../lib/services/stremioSubtitles';
import { mixHex } from '../../theme/seeds';
import { resolveTmdbId } from '../../lib/services/tmdbIdResolver';
import { useTorrentPlayback } from '../../lib/hooks/useTorrentPlayback';
import type { IntroDbSegment } from '../../lib/services/theIntroDbService';
import type { EpisodeLink, TextTracks, SkipInterval, StreamDrm } from '../../lib/providers/types';
import { toVideoDrm, isLiveProvider } from '../../lib/player/drm';

// Credits that start before this fraction of the runtime are treated as bad
// community data for the "Up Next" trigger -- firing the popup mid-episode
// would be far worse than falling back to the default 120s-before-end.
const MIN_CREDITS_START_FRACTION = 0.5;

// Folds TheIntroDB's fetched segments into whatever the provider's own
// `skip` array already had, without duplicating a type the provider already
// supplied (provider data wins -- it came with the exact stream that's
// playing, TheIntroDB's is matched by title/episode number).
//   intro   -> "Intro"  (drives the Skip Intro popup)
//   recap   -> "Recap"  (drives the Skip Recap popup)
//   credits -> "Outro"  (series only; drives the "Up Next" trigger via the
//              existing `/outro/i` lookup -- the first credits block wins)
const mergeSkipIntervals = (
  provider: SkipInterval[] = [],
  fetched: IntroDbSegment[],
  opts: { isSeries: boolean; durationSec: number }
): SkipInterval[] => {
  const hasType = (re: RegExp) => provider.some((s) => re.test(s.title || ''));
  const additions: SkipInterval[] = [];
  for (const seg of fetched) {
    if (seg.type === 'intro' && !hasType(/intro/i)) {
      additions.push({ title: 'Intro', from: seg.from, to: seg.to });
    } else if (seg.type === 'recap' && !hasType(/recap/i)) {
      additions.push({ title: 'Recap', from: seg.from, to: seg.to });
    }
  }

  if (opts.isSeries && !hasType(/outro/i)) {
    // `fetched` is sorted by start time, so the first credits entry is the
    // main credits block (later ones are typically post-credits scenes).
    const credits = fetched.find((s) => s.type === 'credits');
    if (
      credits &&
      opts.durationSec > 0 &&
      credits.from >= opts.durationSec * MIN_CREDITS_START_FRACTION &&
      credits.from < opts.durationSec
    ) {
      additions.push({ title: 'Outro', from: credits.from, to: credits.to });
    }
  }

  if (additions.length === 0) return provider;
  return [...provider, ...additions].sort((a, b) => a.from - b.from);
};

// A title/episode is treated as "100% watched" for Continue Watching
// purposes once this many seconds or less remain -- matches the common
// "mark as watched near the credits" behaviour instead of only counting an
// exact onEnd fire (which streaks/seeking/IO recovery can skip past).
//
// It's also treated as complete the moment playback enters the "Outro"
// marker (see `skip`/`activeSkip`), whichever of the two comes first --
// some episodes' credits start well before this fallback window, and that
// same marker is what the "Up Next" popup itself uses to appear early.
// Keeping both mechanisms on the same completion condition means clicking
// "Play Now" on Up Next always mark this episode as finished, advances
// Continue Watching to the next episode immediately, and lines up with
// the resume/"finished" state TVDetailsScreen shows for it.
const NEARLY_COMPLETE_THRESHOLD_SECONDS = 120;

// Used when neither the provider nor TheIntroDB supplies an "Outro" marker:
// the "Up Next" popup appears once this many seconds remain. Kept equal to
// NEARLY_COMPLETE_THRESHOLD_SECONDS so the popup and the "episode finished"
// bookkeeping always agree.
const OUTRO_FALLBACK_SECONDS = NEARLY_COMPLETE_THRESHOLD_SECONDS;

// Post-decode gain (dB) applied via the native LoudnessEnhancer effect for each profile.
// 'off' must stay at 0 so applyAudioBoostGain() on the native side disables the effect
// entirely rather than attaching it with a zero target gain.
const AUDIO_BOOST_GAIN_DB: Record<AudioBoostProfile, number> = {
  off: 0,
  dialogue: 6,
  rich: 12,
  // Cinematic = a level-dependent boost. This value is the gain for quiet detail and
  // dialogue-level content (plus an extra per-band lift for wind, whispers, chatter, foley).
  // Loud content (explosions, crowd cheers, score peaks) is compressed under full scale on the
  // native side (see applyCinematicBoost in the native patch) so it can't hard-clip, which means
  // a higher value squeezes the dynamics more rather than getting louder at the peaks.
  // The native side clamps this to 14 dB; the default of 13 is the sweet spot.
  cinematic: 13,
};

// Playback keeps running while the activity is merely paused (e.g. Sony
// Bravia's Quick Settings panel or any other overlay opens on top of the app).
// When the app becomes fully hidden (Home pressed, another app launched, TV
// screen off) playback is paused unless this is set to false -- set it to
// false only if you want audio to keep playing in the background.
const PAUSE_WHEN_APP_STOPPED = true;

const isQualityExcluded = (
  target: string | undefined | null,
  excludedList: string[],
): boolean => {
  if (!target || !excludedList || excludedList.length === 0) return false;
  const text = target.toLowerCase().trim();

  return excludedList.some((ex) => {
    const exLower = ex.toLowerCase().trim();
    if (!exLower) return false;

    if (exLower === '4k' || exLower === '2160p' || exLower === '2160') {
      return text.includes('4k') || text.includes('2160');
    }
    const cleanNum = exLower.replace('p', '');
    return text.includes(exLower) || (cleanNum.length >= 3 && text.includes(cleanNum));
  });
};

// ---- Quality badge helpers -------------------------------------------------
// Same idea as the mobile app's getQualityIconName()/formatQuality(), but the
// TV control bar shows a text badge: 4K / QHD / FHD / HD / SD.
type QualityTier = '4K' | 'QHD' | 'FHD' | 'HD' | 'SD';

const tierFromDimensions = (
  height?: number | string,
  width?: number | string,
): QualityTier | null => {
  const h = Number(height) || 0;
  const w = Number(width) || 0;
  if (h <= 0 && w <= 0) return null;

  let tier: QualityTier =
    h >= 1500 ? '4K' : h >= 1200 ? 'QHD' : h >= 1000 ? 'FHD' : h >= 500 ? 'HD' : 'SD';
  if (h <= 0) {
    // Only a width is known.
    tier = w >= 3400 ? '4K' : w >= 2400 ? 'QHD' : w >= 1800 ? 'FHD' : w >= 1200 ? 'HD' : 'SD';
  } else if (w >= 3400 && tier !== '4K') {
    tier = '4K';
  } else if (w >= 1800 && (tier === 'HD' || tier === 'SD')) {
    // Letterboxed / scope encodes (e.g. 1920x800) are still Full HD.
    tier = 'FHD';
  }
  return tier;
};

const tierFromLabel = (label?: string | number | null): QualityTier | null => {
  const s = String(label ?? '').trim().toLowerCase();
  if (!s || s === 'auto') return null;
  if (/8k|4320|4k|uhd|2160/.test(s)) return '4K';
  if (/qhd|1440|\b2k\b/.test(s)) return 'QHD';
  if (/fhd|1080/.test(s)) return 'FHD';
  if (/\bhd\b|720/.test(s)) return 'HD';
  if (/\bsd\b|576|480|360|240|144/.test(s)) return 'SD';
  const n = Number(s.match(/\d+/)?.[0]);
  return n >= 100 ? tierFromDimensions(n) : null;
};

const formatQualityText = (quality: string): string => {
  const q = quality.trim();
  return /^\d{3,4}$/.test(q) ? `${q}p` : q.toUpperCase();
};

// Provider tags for a stream (mirrors the mobile server list).
const extractStreamTags = (stream: any): string[] => {
  const raw: any[] = Array.isArray(stream?.tags)
    ? stream.tags
    : typeof stream?.tag === 'string'
    ? [stream.tag]
    : [];
  const quality = String(stream?.quality ?? '').trim().toLowerCase();
  return raw
    .map((t) => (typeof t === 'string' ? t.trim() : ''))
    .filter((t) => Boolean(t) && t.toLowerCase() !== quality);
};

// After a refetch the provider hands the same servers back with new links.
// Match the server first, then its quality and tags, so playback stays on the
// one the viewer had instead of jumping to the first server in the list.
const matchSameServer = (
  fresh: any[],
  current?: { server?: string; quality?: string; tags?: string[] },
): any | undefined => {
  if (!current?.server) return undefined;
  const curTags = (current.tags || []).join('|');
  let best: any;
  let bestScore = -1;
  for (const f of fresh) {
    if (f?.server !== current.server) continue;
    const score =
      (String(f.quality ?? '') === String(current.quality ?? '') ? 2 : 0) +
      (extractStreamTags(f).join('|') === curTags ? 1 : 0);
    if (score > bestScore) {
      best = f;
      bestScore = score;
    }
  }
  return best;
};

// Gives every listed option its new link (same server/quality/tags) so the
// Server/Quality menus and "next server" fallbacks stop pointing at dead links.
const remapOptions = (options: StreamOption[], fresh: any[]): StreamOption[] =>
  options.map((o) => {
    const match = matchSameServer(fresh, o);
    return match?.link
      ? { ...o, url: match.link, headers: match.headers, sourceType: match.type, drm: match.drm }
      : o;
  });

interface EpisodeItem {
  id?: string | number;
  title?: string;
  link?: string;
  url?: string;
  type?: string;
  image?: string;
  poster?: string;
  // Per-episode metadata enrichment (Cinemeta, or whatever the caller
  // screen -- e.g. TVDiscoverScreen -- already had in memory) used by the
  // "Videos" episode picker and the "Up Next" popup: synopsis/mini-poster
  // (`image`) plus real season/episode numbers for the "S01E02" label.
  synopsis?: string;
  season?: number;
  episodeNumber?: number;
  releaseDate?: string;
  skip?: SkipInterval[];
}

interface StreamOption {
  name: string;
  url: string;
  headers?: Record<string, string>;
  sourceType?: string;
  drm?: StreamDrm;
  // Extra info shown in the picker (same fields the mobile server list shows).
  server?: string;
  quality?: string;
  tags?: string[];
}

interface ResolvedNextEpisode extends EpisodeItem {
  headers?: Record<string, string>;
  sourceType?: string;
  drm?: StreamDrm;
  subtitles?: TextTracks;
  qualities?: StreamOption[];
  // Absolute index into `episodes` this resolves to. Omitted for a plain
  // "advance to the next one" (defaults to `currentEpisodeIndex + 1`);
  // set explicitly when jumping to an arbitrary episode picked from the
  // "Videos" list.
  targetIndex?: number;
}

interface TVPlayerScreenProps {
  streamUrl: string;
  title: string;
  posterUrl?: string;
  itemLink?: string;
  episodeId?: string;
  providerValue?: string;
  // Exact label of the season/quality/dub dropdown entry this stream was
  // launched from -- threaded straight into whatever Continue Watching
  // entry this session upserts. See ContinueWatchingItem.linkTitle.
  linkTitle?: string;
  headers?: Record<string, string>;
  sourceType?: string;
  drm?: StreamDrm;
  subtitles?: TextTracks;
  episodes?: EpisodeItem[];
  currentEpisodeIndex?: number;
  servers?: StreamOption[];
  qualities?: StreamOption[];
  // Intro/outro/recap markers for the *currently playing* stream (from the
  // provider's `Stream.skip`). When an interval titled "Outro" is present,
  // it's used to time the "Up Next" popup instead of the 120s-remaining
  // fallback.
  skip?: SkipInterval[];
  // Used to look up intro/recap timestamps from TheIntroDB when the
  // provider's own `skip` didn't already supply them. Optional -- when
  // absent, the Skip Intro/Recap popup simply never appears.
  tmdbId?: number | string;
  imdbId?: string;
  // Clean show/movie title (NOT the episode title) and release year, used to
  // work out a tmdbId when the provider didn't supply one -- see
  // lib/services/tmdbIdResolver.ts. Optional; without them (and without ids)
  // the Skip Intro/Recap popup simply never appears.
  mediaTitle?: string;
  mediaYear?: string | number;
  logoUrl?: string;
  mediaSynopsis?: string;
  cast?: { name: string; character?: string; photo?: string }[];
  startPosition?: number;
  // Present only when this stream was launched from the Discover screen's
  // page-2 results inspector -- threaded straight through to whatever
  // Continue Watching entry this session upserts so Home can reopen the
  // same Discover results view later instead of the regular details
  // screen. Opaque here; see ContinueWatchingItem.discoverSource.
  discoverSource?: any;
  onSelectNextEpisode?: (nextEpisode: ResolvedNextEpisode) => void;
  onSelectServer?: (serverUrl: string) => void;
  onSelectQuality?: (qualityUrl: string) => void;
  onClose: () => void;
}

type AspectRatioMode = 'contain' | 'cover' | 'stretch';

export const TVPlayerScreen: React.FC<TVPlayerScreenProps> = ({
  streamUrl,
  title,
  posterUrl,
  itemLink,
  episodeId,
  providerValue,
  linkTitle,
  headers,
  sourceType,
  drm,
  subtitles,
  episodes = [],
  currentEpisodeIndex = 0,
  servers: serversProp = [],
  qualities: qualitiesProp = [],
  skip,
  tmdbId,
  imdbId,
  mediaTitle,
  mediaYear,
  logoUrl,
  mediaSynopsis,
  cast,
  startPosition,
  discoverSource,
  onSelectNextEpisode,
  onSelectServer,
  onSelectQuality,
  onClose,
}) => {
  const videoRef = useRef<VideoRef>(null);

  // Audio Profile state from zustand
  const audioBoostProfile = useSettingsStore((state) => state.audioBoostProfile);
  const cycleAudioBoostProfile = useSettingsStore((state) => state.cycleAudioBoostProfile);

  const bufferConfig = useMemo(
    () => ({
      minBufferMs: 8000,
      maxBufferMs: 20000,
      bufferForPlaybackMs: 1500,
      bufferForPlaybackAfterRebufferMs: 3000,
      backBufferDurationMs: 0,
      maxHeapAllocationPercent: 0.18,
      minBufferMemoryReservePercent: 0.2,
      minBackBufferMemoryReservePercent: 0.25,
      cacheSizeMB: 0,
    }),
    []
  );

  const initialSeekAppliedRef = useRef(false);
  const lastSyncTimeRef = useRef<number>(0);
  const currentProgRef = useRef<{ currentTime: number; duration: number }>({
    currentTime: 0,
    duration: 0,
  });

  const [paused, setPaused] = useState(false);
  const [buffering, setBuffering] = useState(true);
  const [duration, setDuration] = useState(0);
  const [nativeControlsVisible, setNativeControlsVisible] = useState(false);
  const [nativeDialogOpen, setNativeDialogOpen] = useState(false);

  const [resizeMode, setResizeMode] = useState<AspectRatioMode>('contain');
  const [audioTracks, setAudioTracks] = useState<any[]>([]);
  const [textTracks, setTextTracks] = useState<any[]>([]);
  const [selectedAudio, setSelectedAudio] = useState<any>({ type: SelectedTrackType.INDEX, value: 0 });
  const [selectedSub, setSelectedSub] = useState<any>({ type: SelectedTrackType.DISABLED });
  // Lists replaced after a link refresh (expired links); null = use the props.
  const [refreshedOptions, setRefreshedOptions] = useState<{
    qualities: StreamOption[];
    servers: StreamOption[];
  } | null>(null);
  const qualities = refreshedOptions?.qualities ?? qualitiesProp;
  const servers = refreshedOptions?.servers ?? serversProp;
  // Bumped to remount the player and reload the same link.
  const [reloadNonce, setReloadNonce] = useState(0);
  const [activeMediaUrl, setActiveMediaUrl] = useState<string>(streamUrl);
  const [activeHeaders, setActiveHeaders] = useState<Record<string, string> | undefined>(headers);
  const [activeSourceType, setActiveSourceType] = useState<string | undefined>(sourceType);
  const [activeDrm, setActiveDrm] = useState<StreamDrm | undefined>(drm);
  const [resolvingNextEpisode, setResolvingNextEpisode] = useState(false);
  const [activeSkip, setActiveSkip] = useState<SkipInterval[] | undefined>(skip);
  const [showEpisodesList, setShowEpisodesList] = useState(false);
  const [showNextUpPopup, setShowNextUpPopup] = useState(false);
  // One-shot per episode: flips true the moment the "Up Next" popup has
  // been triggered (whether by outro marker or the 120s fallback) so it
  // never re-appears after the person dismisses it, and resets on the
  // streamUrl-change effect below whenever a new episode actually loads.
  const nextUpTriggeredRef = useRef(false);

  // Skip Intro/Recap popup: holds the interval currently active (if any),
  // so the label ("Skip Intro" vs "Skip Recap") and the seek target are
  // both derived from it. Intro/recap sit well before the outro marker/
  // 120s-remaining window the "Up Next" popup uses, so the two never need
  // to coordinate over who's visible.
  const [activeSkipPopup, setActiveSkipPopup] = useState<SkipInterval | null>(null);
  const skipPopupHideTimer = useRef<NodeJS.Timeout | null>(null);
  // Every interval's `from` that has already been shown+dismissed (by Back,
  // by pressing Skip, or by auto-hide), so seeking back into the same
  // window doesn't re-trigger it -- but a *different* interval (e.g. recap
  // after intro) still can. Reset whenever a new stream/episode loads.
  const shownSkipIntervalsRef = useRef<Set<number>>(new Set());

  // Stremio subtitle addon (e.g. OpenSubtitles v3) state. `addonPanel` is the
  // addon whose subtitle list is open inside the Subtitles dialog; only the
  // one chosen subtitle is handed to the player as an external text track.
  const [addonPanel, setAddonPanel] = useState<SubtitleAddon | null>(null);
  const [addonSubs, setAddonSubs] = useState<AddonSubtitle[]>([]);
  const [addonSubsLoading, setAddonSubsLoading] = useState(false);
  const [addonSubsError, setAddonSubsError] = useState<string | null>(null);
  const [addonTracks, setAddonTracks] = useState<
    { title: string; language: string; type: string; uri: string }[]
  >([]);
  const pendingAddonTitleRef = useRef<string | null>(null);
  const [subtitleOffsetMs, setSubtitleOffsetMs] = useState<number>(0);

  // Kept in sync on every render so background progress callbacks know when any
  // overlay/control bar/dialog is open (e.g. suppressing auto Skip Intro popup).
  const overlayOpenRef = useRef(false);
  overlayOpenRef.current = nativeControlsVisible || nativeDialogOpen || showEpisodesList;

  const excludedQualities = useMemo(
    () => settingsStorage.getExcludedQualities() || [],
    [],
  );

  const usableQualities = useMemo(() => {
    if (!qualities || qualities.length === 0) return [];
    if (!excludedQualities || excludedQualities.length === 0) return qualities;

    const filtered = qualities.filter(
      (q) => !isQualityExcluded(q.name, excludedQualities),
    );
    return filtered.length > 0 ? filtered : qualities;
  }, [qualities, excludedQualities]);

  // Video (resolution) tracks reported by the player, like the mobile app's
  // Quality tab -- plus the decoded size, used to label the quality button.
  const [videoTracks, setVideoTracks] = useState<any[]>([]);
  const [videoSize, setVideoSize] = useState<{ width: number; height: number } | null>(null);
  const [selectedVideoTrack, setSelectedVideoTrack] = useState<any>({
    type: SelectedVideoTrackType.AUTO,
  });
  // null = Auto (adaptive); otherwise an index into `videoTracks`.
  const [selectedTrackListIdx, setSelectedTrackListIdx] = useState<number | null>(null);

  const processVideoTracks = useCallback((tracks: any[]) => {
    if (!tracks || tracks.length === 0) return;
    const seen = new Set<string>();
    const unique = tracks.filter((t) => {
      const key = `${t.bitrate}-${t.height || t.width}`;
      if (seen.has(key)) return false;
      seen.add(key);
      return true;
    });
    unique.sort(
      (a, b) => (b.height || 0) - (a.height || 0) || (b.bitrate || 0) - (a.bitrate || 0),
    );
    const active = unique.find((t) => t.selected);
    if (active?.height) {
      setVideoSize((prev) =>
        prev?.height === active.height && prev?.width === active.width
          ? prev
          : { width: active.width || 0, height: active.height },
      );
    }
    setVideoTracks((prev) => {
      const k = (list: any[]) =>
        list.map((t) => `${t.index}:${t.height}:${t.width}:${t.bitrate}`).join('|');
      return k(prev) === k(unique) ? prev : unique;
    });
  }, []);

  // A new source means new tracks: clear the old ones so the quality button
  // never shows the previous stream's resolution while the next one loads.
  useEffect(() => {
    setVideoTracks([]);
    setVideoSize(null);
    setSelectedVideoTrack({ type: SelectedVideoTrackType.AUTO });
    setSelectedTrackListIdx(null);
  }, [activeMediaUrl]);

  // Text for the quality button: 4K / QHD / FHD / HD / SD. Prefers what the
  // player is actually decoding, then the provider's own quality tag.
  const qualityBadge = useMemo(() => {
    const activeOption =
      qualities.find((q) => q.url === activeMediaUrl) ||
      servers.find((s) => s.url === activeMediaUrl);
    const chosen = selectedTrackListIdx != null ? videoTracks[selectedTrackListIdx] : undefined;
    const track =
      chosen ??
      (videoTracks.length === 1 ? videoTracks[0] : undefined) ??
      videoTracks.find((t) => t.selected);
    const fromPlayer = tierFromDimensions(
      Number(track?.height) || Number(videoSize?.height) || 0,
      Number(track?.width) || Number(videoSize?.width) || 0,
    );
    if (fromPlayer) return fromPlayer;
    const label = activeOption?.quality || (!activeOption?.server ? activeOption?.name : undefined);
    return tierFromLabel(label) || 'Auto';
  }, [qualities, servers, activeMediaUrl, selectedTrackListIdx, videoTracks, videoSize]);

  // Title + chips for a source row: server name with its quality/tags as
  // chips, like the mobile app's server list (falls back to the old label
  // for entries that carry no extra info).
  const buildSourceRow = (opt: StreamOption, i: number) => {
    const hasServer = !!opt.server?.trim();
    const title = hasServer ? opt.server!.trim() : opt.name || `Source ${i + 1}`;
    const tier = tierFromLabel(opt.quality);
    const chips: string[] = [];
    if (opt.quality) {
      const qText = formatQualityText(String(opt.quality));
      if (hasServer) {
        chips.push(tier && tier.toLowerCase() !== qText.toLowerCase() ? `${tier} · ${qText}` : qText);
      } else if (tier && tier.toLowerCase() !== title.toLowerCase()) {
        chips.push(tier);
      }
    }
    (opt.tags || []).forEach((t) => chips.push(t));
    return { title, chips };
  };

  const prevStreamUrlRef = useRef(streamUrl);
  const pendingRecoverySeekRef = useRef<number | null>(null);
  const recoveryAttemptsRef = useRef(0);
  // Expired-link recovery per source lineage: reload same link once, then ask
  // the provider for new links up to twice before trying the next server.
  const MAX_LINK_REFRESH_ATTEMPTS = 2;
  const linkRecoveryRef = useRef<{
    lastUrl: string;
    reloaded: boolean;
    refreshAttempts: number;
  } | null>(null);
  const pendingLinkRefreshRef = useRef<string | null>(null);
  const linkRefreshCountRef = useRef(0);
  const activeMediaUrlRef = useRef(streamUrl);
  // Auto "try next server" bookkeeping. `playbackStartedRef` flips true on the
  // first onLoad of the current source, so an error before that point is a
  // start-up failure (dead link, 403/404, blocked host...) rather than a
  // mid-playback hiccup. `triedSourceUrlsRef` holds every source that has
  // already failed to start, so the fallback never loops back to one.
  const playbackStartedRef = useRef(false);
  const triedSourceUrlsRef = useRef<Set<string>>(new Set());
  // URL we've already auto-switched away from; swallows duplicate error
  // events for it until the new source is actually active.
  const autoSwitchedFromRef = useRef<string | null>(null);

  useEffect(() => {
    if (streamUrl && streamUrl !== prevStreamUrlRef.current) {
      prevStreamUrlRef.current = streamUrl;
      recoveryAttemptsRef.current = 0;
      linkRecoveryRef.current = null;
      pendingLinkRefreshRef.current = null;
      linkRefreshCountRef.current = 0;
      setRefreshedOptions(null);
      triedSourceUrlsRef.current = new Set();
      setActiveMediaUrl(streamUrl);
      setActiveHeaders(headers);
      setActiveSourceType(sourceType);
      setActiveDrm(drm);
      setActiveSkip(skip);
      setBuffering(true);
      setDuration(0);
      setPaused(false);
      currentProgRef.current = { currentTime: 0, duration: 0 };
      nextUpTriggeredRef.current = false;
      setShowNextUpPopup(false);
      shownSkipIntervalsRef.current = new Set();
      if (skipPopupHideTimer.current) clearTimeout(skipPopupHideTimer.current);
      setActiveSkipPopup(null);
    }
  }, [streamUrl, headers, sourceType, drm, skip]);

  // Looks up TheIntroDB for whatever intro/recap/outro markers the provider's
  // own `skip` array didn't already supply. Runs whenever the stream or
  // the episode identity changes; a token guards against a slow response
  // landing after the person has already moved on to a different episode.
  //
  // Many addon providers never supply a tmdbId, and TheIntroDB is far more
  // accurate with one than with an imdb id (especially for TV). So when it's
  // missing, `resolveTmdbId` works one out first (Cinemeta -> TMDB /find ->
  // vetted TMDB title search, cached on-device, see tmdbIdResolver.ts). If
  // that finds nothing, the lookup still proceeds with the imdb id alone.
  //
  // Waits until the player has reported the video duration so the request
  // can carry `duration_ms` -- TheIntroDB uses it to pick the matching
  // release (theatrical vs extended cut, etc.), and it costs one request
  // instead of two. `durationReady` (not `duration`) is the dependency so
  // small duration updates during playback don't trigger refetches, and the
  // value itself is read from `currentProgRef`, which the stream-change
  // reset above zeroes in the same commit -- so a stale duration from the
  // previous stream/episode can never be sent.
  //
  // Dependencies are primitives derived from `episodes` (not the array
  // itself) so a re-created array with the same content can't re-trigger it.
  const introDbFetchTokenRef = useRef(0);
  const durationReady = duration > 0;
  const introIsSeries = episodes.length > 0;
  const introSeason = episodes[currentEpisodeIndex]?.season;
  const introEpisodeNumber = episodes[currentEpisodeIndex]?.episodeNumber;
  useEffect(() => {
    const token = ++introDbFetchTokenRef.current;
    if (!tmdbId && !imdbId && !mediaTitle) return;
    const durationSec = currentProgRef.current.duration;
    if (!durationReady || !(durationSec > 0)) return;

    // A series episode without a known season/episode must not be looked up
    // as a movie (TMDB movie/TV id spaces overlap -> wrong title's markers).
    if (introIsSeries && (introSeason == null || introEpisodeNumber == null)) return;

    (async () => {
      let lookupTmdbId: number | string | undefined = tmdbId;
      if (!lookupTmdbId) {
        const identity = await resolveTmdbId({
          tmdbId,
          imdbId,
          title: mediaTitle,
          year: mediaYear,
          kind: introIsSeries ? 'series' : 'movie',
        });
        // Stream/episode moved on while resolving -- discard.
        if (introDbFetchTokenRef.current !== token) return;
        lookupTmdbId = identity?.tmdbId;
      }
      if (!lookupTmdbId && !imdbId) return;

      const segments = await fetchIntroDbSegments({
        tmdbId: lookupTmdbId,
        imdbId,
        season: introIsSeries ? introSeason : undefined,
        episode: introIsSeries ? introEpisodeNumber : undefined,
        durationSec,
      });
      // Stream/episode moved on before this resolved -- discard.
      if (introDbFetchTokenRef.current !== token) return;
      if (segments.length === 0) return;
      setActiveSkip((prev) =>
        mergeSkipIntervals(prev, segments, { isSeries: introIsSeries, durationSec })
      );
    })();
    // Duration is read from a ref once it first becomes available (see above).
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [
    streamUrl,
    tmdbId,
    imdbId,
    mediaTitle,
    mediaYear,
    introIsSeries,
    introSeason,
    introEpisodeNumber,
    durationReady,
  ]);

  useEffect(() => {
    return () => {
      if (skipPopupHideTimer.current) clearTimeout(skipPopupHideTimer.current);
    };
  }, []);

  // Torrent sources (magnet links) can't be handed to ExoPlayer directly: the
  // native libtorrent engine downloads them and serves the chosen file over
  // http://127.0.0.1, and *that* URL is what the player opens (same approach as
  // the mobile player). `activeMediaUrl` stays the original link so the
  // source/quality dialogs keep highlighting the right row.
  const torrent = useTorrentPlayback(activeMediaUrl, activeSourceType, {
    season: episodes[currentEpisodeIndex]?.season,
    episode: episodes[currentEpisodeIndex]?.episodeNumber,
  });
  const playableUrl = torrent.isTorrent ? torrent.playableUrl : activeMediaUrl || streamUrl;
  const torrentFailed = torrent.isTorrent && torrent.phase === 'error';
  const torrentWaiting = torrent.isTorrent && !torrent.playableUrl && !torrentFailed;
  const torrentRetryRef = useRef(0);
  useEffect(() => {
    torrentRetryRef.current = 0;
  }, [activeMediaUrl]);

  // A torrent that can't start (no peers, no video file, dummy hash) moves on
  // to the next source in the list, like the mobile player's "Trying next
  // server"; only when nothing is left does the error stay on screen.
  useEffect(() => {
    if (!torrentFailed) return;
    const options = qualities.length > 0 ? qualities : servers;
    const idx = options.findIndex((o) => o.url === activeMediaUrl);
    const next = idx >= 0 ? options[idx + 1] : undefined;
    if (next) {
      ToastAndroid.show('Torrent unavailable, trying next source', ToastAndroid.SHORT);
      linkRecoveryRef.current = null;
      setActiveMediaUrl(next.url);
      setActiveHeaders(next.headers);
      setActiveSourceType(next.sourceType);
    } else {
      ToastAndroid.show(`Torrent error: ${torrent.error}`, ToastAndroid.LONG);
      setBuffering(false);
      setPaused(true);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [torrentFailed]);

  // Every new source (picked by hand, auto-advanced, or a new episode) starts
  // out "not started yet" until its first onLoad.
  activeMediaUrlRef.current = activeMediaUrl;

  useEffect(() => {
    playbackStartedRef.current = false;
    // Once the active source has moved on from the one we switched away from,
    // forget it so picking that server again by hand is handled normally.
    if (autoSwitchedFromRef.current !== activeMediaUrl) {
      autoSwitchedFromRef.current = null;
    }
  }, [activeMediaUrl]);

  // A stream whose link is dead errors out right at the start. Rather than
  // leaving the person on an error, move on to the next listed server/source
  // that hasn't failed yet (same idea as the mobile player's "Trying next
  // server"). Returns true when a switch was made (or is already underway).
  const tryNextSourceAfterStartError = useCallback((): boolean => {
    const tried = triedSourceUrlsRef.current;
    // Already handled this source's failure (duplicate error events).
    if (autoSwitchedFromRef.current === activeMediaUrl) return true;
    tried.add(activeMediaUrl);

    // Sources and servers can both be populated; merge without duplicates,
    // keeping the provider's own order (best first).
    const seen = new Set<string>();
    const options = [...qualities, ...servers].filter((o) => {
      if (!o?.url || seen.has(o.url)) return false;
      seen.add(o.url);
      return true;
    });

    const activeIdx = options.findIndex((o) => o.url === activeMediaUrl);
    let next: StreamOption | undefined;
    for (let step = 1; step <= options.length; step++) {
      const candidate = options[(activeIdx + step + options.length) % options.length];
      if (candidate && !tried.has(candidate.url)) {
        next = candidate;
        break;
      }
    }

    if (!next) return false;

    const label = next.server?.trim() || next.name || 'next source';
    ToastAndroid.show(`Server unavailable, trying next: ${label}`, ToastAndroid.SHORT);
    autoSwitchedFromRef.current = activeMediaUrl;
    linkRecoveryRef.current = null;
    setBuffering(true);
    setActiveMediaUrl(next.url);
    setActiveHeaders(next.headers);
    setActiveSourceType(next.sourceType);
    setActiveDrm(next.drm);
    return true;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeMediaUrl, qualities, servers]);

  // Provider DRM (ClearKey / Widevine) -> native Media3 `source.drm`.
  const videoDrm = useMemo(() => toVideoDrm(activeDrm), [activeDrm]);

  const videoSource = useMemo(
    () => ({
      uri: playableUrl || '',
      headers: torrent.isTorrent ? undefined : activeHeaders,
      ...(activeSourceType === 'm3u8' ? { type: 'm3u8' as const } : {}),
      ...(activeSourceType === 'mpd' ? { type: 'mpd' as const } : {}),
      ...(videoDrm ? { drm: videoDrm } : {}),
    }),
    [playableUrl, torrent.isTorrent, activeHeaders, activeSourceType, videoDrm]
  );

  const autoSelectEnglishSubtitle = useCallback((tracks: any[]) => {
    if (userChoseSubtitleRef.current || hasAutoSelectedSubtitleRef.current) return;
    hasAutoSelectedSubtitleRef.current = true;

    if (!tracks || tracks.length === 0) return;
    const enIndex = tracks.findIndex((t: any) => {
      const lang = (t.language || t.lang || '').toLowerCase();
      const titleStr = (t.title || t.label || '').toLowerCase();
      return lang.startsWith('en') || titleStr.includes('english') || titleStr.includes('[en');
    });

    if (enIndex !== -1) {
      setSelectedSub({
        type: SelectedTrackType.INDEX,
        value: enIndex,
      });
    }
  }, []);

  const hasAutoSelectedSubtitleRef = useRef(false);
  const userChoseSubtitleRef = useRef(false);

  const upsertContinueWatching = useContinueWatchingStore((state) => state.upsertItem);
  const removeContinueWatching = useContinueWatchingStore((state) => state.removeItem);
  // Row identity is always the content's own info-page link when we have
  // one -- stable no matter which quality/source/episode was actually
  // played -- so progress on the same title always updates one row instead
  // of fragmenting into a new row per quality pick or per screen it was
  // launched from. `episodeId` here is repurposed as the *per-episode*
  // disambiguator (see `episodeKey` below), not the row id.
  const continueWatchingId = itemLink || episodeId || streamUrl;

  // Re-apply the audio track chosen earlier for this title (also on the next
  // episode, where the track list is new).
  useEffect(() => {
    if (!audioTracks.length) return;
    const idx = findPreferredAudioIndex(audioTracks, getPlaybackPrefs(continueWatchingId));
    if (idx >= 0 && idx !== selectedAudio.value) {
      setSelectedAudio({ type: SelectedTrackType.INDEX, value: idx });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [audioTracks]);

  const syncProgressToStore = useCallback(
    (timeSec: number, totalDur: number) => {
      // Live TV channels have no meaningful position/duration to resume.
      if (isLiveProvider(providerValue)) return;
      if (totalDur <= 0 || timeSec <= 0 || !continueWatchingId) return;

      const isSeries = episodes.length > 0;
      const remaining = totalDur - timeSec;

      // Same "Outro" marker the Up Next popup uses to appear (see the
      // outro-fallback effect above) -- once playback has reached it, the
      // episode counts as finished even if that's well outside the
      // 120-seconds-remaining window below (a long epilogue/credits
      // sequence can start much earlier than that).
      const outroMarker = (activeSkip || []).find((s) => /outro/i.test(s.title || ''));
      const isInOutro = !!outroMarker && timeSec >= outroMarker.from;

      // 120 seconds or less left (or already into the outro) counts as
      // "100% watched": a movie drops off the row entirely, a series
      // episode hands the row over to whatever's next (so Continue
      // Watching always points at something there's actually more of to
      // watch) -- rather than lingering on an entry the person has
      // effectively already finished.
      if (remaining <= NEARLY_COMPLETE_THRESHOLD_SECONDS || isInOutro) {
        if (!isSeries) {
          removeContinueWatching(continueWatchingId);
          return;
        }

        const nextEpisode = episodes[currentEpisodeIndex + 1] as
          | (EpisodeLink & { season?: number; episodeNumber?: number })
          | undefined;
        if (!nextEpisode?.link) {
          // Last episode of the series just finished -- nothing left to
          // resume, so drop the row same as a finished movie.
          removeContinueWatching(continueWatchingId);
          return;
        }

        const nextTitle = nextEpisode.title || title;
        upsertContinueWatching({
          id: continueWatchingId,
          title,
          episodeTitle: nextTitle !== title ? nextTitle : undefined,
          episode: { ...nextEpisode, title: nextTitle },
          episodeKey:
            nextEpisode.season != null && nextEpisode.episodeNumber != null
              ? `S${nextEpisode.season}E${nextEpisode.episodeNumber}`
              : undefined,
          type: 'series',
          poster: posterUrl,
          // Deliberately NOT set to posterUrl: posterUrl is a portrait
          // poster image (especially for entries sourced from Discover,
          // where it falls back to the catalog's own `poster` field), and
          // stretching a portrait image across the Home hero's landscape
          // backdrop area is what produces the "zoomed in poster" look.
          // Leaving this unset lets TVHomeScreen's own Cinemeta enrichment
          // (see updateHeroWithBestMetadata) fetch and fill in the real
          // landscape backdrop for this entry, same as any other row item.
          background: undefined,
          providerValue: providerValue || useContentStore.getState().provider?.value || '',
          infoUrl: itemLink || continueWatchingId,
          linkTitle,
          discoverSource,
          position: 0,
          duration: 0,
          updatedAt: Date.now(),
        });
        return;
      }

      const currentEpisode = episodes[currentEpisodeIndex];
      const episode: EpisodeLink = currentEpisode?.link
        ? {
            ...currentEpisode,
            title: currentEpisode.title || title,
            link: currentEpisode.link,
          }
        : { title, link: continueWatchingId };

      // Stable "S{season}E{episode}" for *this* episode, same format
      // TVDetailsScreen derives per-row -- computed straight from
      // `episodes[currentEpisodeIndex]` (which always tracks whichever
      // episode is actually playing, including after advancing via Up
      // Next/onEnd/the "Videos" list) rather than the `episodeId` prop,
      // which is only ever set once, when the player was first launched,
      // and would otherwise keep tagging every later episode in this
      // session with the episode it was originally opened on -- silently
      // breaking the "Resume" badge/row match on TVDetailsScreen for
      // every episode after the first.
      const currentEpisodeStableKey =
        currentEpisode?.season != null && currentEpisode?.episodeNumber != null
          ? `S${currentEpisode.season}E${currentEpisode.episodeNumber}`
          : undefined;

      upsertContinueWatching({
        id: continueWatchingId,
        title,
        episodeTitle:
          episode.title && episode.title !== title ? episode.title : undefined,
        episode,
        // Only meaningful for series -- a movie has nothing to
        // disambiguate, so leave it unset rather than storing a stray key.
        // `episodeId` is kept only as a fallback for callers that don't
        // enrich episodes with season/episodeNumber.
        episodeKey: isSeries ? currentEpisodeStableKey || episodeId || undefined : undefined,
        type: isSeries ? 'series' : 'movie',
        poster: posterUrl,
        // See the comment on the other upsertContinueWatching call above --
        // left unset on purpose so Home's Cinemeta enrichment supplies the
        // real backdrop instead of a stretched poster.
        background: undefined,
        providerValue: providerValue || useContentStore.getState().provider?.value || '',
        infoUrl: itemLink || continueWatchingId,
        linkTitle,
        discoverSource,
        position: Math.floor(timeSec),
        duration: Math.floor(totalDur),
        updatedAt: Date.now(),
      });
    },
    [
      continueWatchingId,
      itemLink,
      episodeId,
      episodes,
      currentEpisodeIndex,
      activeSkip,
      title,
      posterUrl,
      providerValue,
      linkTitle,
      discoverSource,
      upsertContinueWatching,
      removeContinueWatching,
    ]
  );

  useEffect(() => {
    return () => {
      if (currentProgRef.current.duration > 0) {
        syncProgressToStore(
          currentProgRef.current.currentTime,
          currentProgRef.current.duration
        );
      }
    };
  }, [syncProgressToStore]);

  const handleSeek = useCallback((delta: number) => {
    const dur = currentProgRef.current.duration || duration;
    const next = Math.max(0, dur > 0 ? Math.min(dur, currentProgRef.current.currentTime + delta) : currentProgRef.current.currentTime + delta);
    videoRef.current?.seek(next);
    currentProgRef.current.currentTime = next;
    syncProgressToStore(next, dur);
  }, [duration, syncProgressToStore]);

  const audioBoostGain = useMemo(() => AUDIO_BOOST_GAIN_DB[audioBoostProfile], [audioBoostProfile]);

  const showNextUpPopupRef = useRef(showNextUpPopup);
  showNextUpPopupRef.current = showNextUpPopup;
  const activeSkipPopupRef = useRef(activeSkipPopup);
  activeSkipPopupRef.current = activeSkipPopup;
  const showEpisodesListRef = useRef(showEpisodesList);
  showEpisodesListRef.current = showEpisodesList;

  // ---- "Videos" picker: open on the playing episode ------------------------
  // The list is a plain ScrollView, so the playing episode can start well
  // below the fold. On open we scroll it into view ourselves (focus alone
  // fires before layout and the row stays off-screen), then keep the focused
  // episode at a steady spot while moving through the list.
  const episodesScrollRef = useRef<ScrollView | null>(null);
  const episodeLayoutsRef = useRef<Record<number, { y: number; h: number }>>({});
  const episodesViewportHRef = useRef(0);
  const episodesContentHRef = useRef(0);
  const episodesInitialScrollDoneRef = useRef(false);
  const lastEpisodeFocusAtRef = useRef(0);
  const currentEpisodeIndexRef = useRef(currentEpisodeIndex);
  currentEpisodeIndexRef.current = currentEpisodeIndex;

  const scrollEpisodesTo = useCallback((idx: number, animated: boolean) => {
    const layout = episodeLayoutsRef.current[idx];
    const viewportH = episodesViewportHRef.current;
    if (!layout || !viewportH) return false;
    const maxY = Math.max(0, episodesContentHRef.current - viewportH);
    const target = Math.min(
      maxY,
      Math.max(0, layout.y + layout.h / 2 - viewportH * 0.35)
    );
    episodesScrollRef.current?.scrollTo({ y: target, animated });
    return true;
  }, []);

  const tryInitialEpisodeScroll = useCallback(() => {
    if (episodesInitialScrollDoneRef.current) return;
    if (scrollEpisodesTo(currentEpisodeIndexRef.current, false)) {
      episodesInitialScrollDoneRef.current = true;
    }
  }, [scrollEpisodesTo]);

  useEffect(() => {
    if (!showEpisodesList) {
      episodeLayoutsRef.current = {};
      episodesInitialScrollDoneRef.current = false;
    }
  }, [showEpisodesList]);
  useEffect(() => {
    const handleBackPress = () => {
      if (activeSkipPopup) {
        if (skipPopupHideTimer.current) clearTimeout(skipPopupHideTimer.current);
        shownSkipIntervalsRef.current.add(activeSkipPopup.from);
        setActiveSkipPopup(null);
        return true;
      }
      if (showNextUpPopup) {
        setShowNextUpPopup(false);
        return true;
      }
      if (showEpisodesList) {
        setShowEpisodesList(false);
        return true;
      }
      syncProgressToStore(
        currentProgRef.current.currentTime,
        currentProgRef.current.duration
      );
      onClose();
      return true;
    };

    const sub = BackHandler.addEventListener('hardwareBackPress', handleBackPress);
    return () => sub.remove();
  }, [
    showNextUpPopup,
    activeSkipPopup,
    showEpisodesList,
    onClose,
    syncProgressToStore,
  ]);

  const openInVLC = async () => {
    if (torrent.isTorrent && !torrent.playableUrl) {
      ToastAndroid.show('Torrent is not ready yet', ToastAndroid.SHORT);
      return;
    }
    await launchVideo(playableUrl || activeMediaUrl || streamUrl, title, 'vlc', activeHeaders);
  };

  // Resolves and plays an arbitrary episode by its absolute index into
  // `episodes` -- shared by the auto "next episode" flow (onEnd / Up Next
  // popup / the physical "skip next" button) and by picking an arbitrary
  // row out of the "Videos" episode list.
  const playEpisodeAtIndex = async (targetIndex: number) => {
    if (resolvingNextEpisode) return;

    syncProgressToStore(
      currentProgRef.current.currentTime,
      currentProgRef.current.duration
    );

    if (targetIndex < 0 || targetIndex >= episodes.length) {
      if (targetIndex >= episodes.length) {
        ToastAndroid.show(
          episodes.length > 0 ? 'That was the last episode.' : 'Playback finished.',
          ToastAndroid.SHORT
        );
        onClose();
      }
      return;
    }

    const targetEp = episodes[targetIndex];
    const targetTitle = targetEp.title || `Episode ${targetIndex + 1}`;

    if (!targetEp.link || !providerValue) {
      ToastAndroid.show('Unable to resolve this episode.', ToastAndroid.SHORT);
      return;
    }

    setResolvingNextEpisode(true);
    ToastAndroid.show(
      `Loading: ${formatSeasonEpisodeLabel(targetEp.season, targetEp.episodeNumber, targetEp.title, targetTitle)}`,
      ToastAndroid.SHORT,
    );
    try {
      const streams = await providerManager.getStream({
        link: targetEp.link,
        type: 'series',
        providerValue,
      });

      if (!streams || streams.length === 0) {
        ToastAndroid.show('No valid stream links found for this episode.', ToastAndroid.LONG);
        return;
      }

      const best = pickPreferredStream(streams, getPlaybackPrefs(continueWatchingId)) || streams[0];
      const qualList = streams.map((s: any, idx: number) => ({
        name: s.quality ? `${s.quality}p` : s.server || `Source ${idx + 1}`,
        url: s.link,
        headers: s.headers,
        sourceType: s.type,
        drm: s.drm,
        server: s.server,
        quality: s.quality,
        tags: extractStreamTags(s),
      }));

      onSelectNextEpisode?.({
        ...targetEp,
        title: targetTitle,
        url: best.link,
        headers: best.headers,
        sourceType: best.type,
        drm: best.drm,
        subtitles: best.subtitles,
        qualities: qualList,
        skip: best.skip,
        targetIndex,
      });
    } catch (e: any) {
      console.warn('[TVPlayerScreen] Episode extraction failed:', e);
      ToastAndroid.show(e?.message || 'Failed to load episode.', ToastAndroid.LONG);
    } finally {
      setResolvingNextEpisode(false);
    }
  };

  const handleNextEpisode = () => playEpisodeAtIndex(currentEpisodeIndex + 1);

  const hasNextEpisode = episodes.length > currentEpisodeIndex + 1;
  const nextEpisodePreview = hasNextEpisode ? episodes[currentEpisodeIndex + 1] : undefined;

  // Stremio / Nuvio addons: once this episode has been playing for a bit, warm
  // the next episode's server/quality list so "Next episode" / auto-advance
  // starts without a cold addon request.
  const nextEpisodeLink = nextEpisodePreview?.link;
  useEffect(() => {
    if (!nextEpisodeLink || !providerValue || !isStremioProvider(providerValue)) return;
    const timer = setTimeout(() => {
      prefetchStremioStreams(providerValue, [nextEpisodeLink]);
    }, 20000);
    return () => clearTimeout(timer);
  }, [nextEpisodeLink, providerValue]);

  // "Up Next" card tint: derived from the mini-poster's dominant colour and
  // muted toward a dark neutral (Stremio-style), so the card reads as a
  // soft wash of the poster's hue rather than a flat dark slab.
  const [nextUpTint, setNextUpTint] = useState<string>('#2A2A30');
  const nextUpImage = nextEpisodePreview?.image;
  useEffect(() => {
    let cancelled = false;
    setNextUpTint('#2A2A30');
    if (!nextUpImage) return;
    extractImageAccent(nextUpImage, `nextup-accent:${nextUpImage}`).then((accent) => {
      if (cancelled || !accent) return;
      try {
        setNextUpTint(mixHex(accent, '#1C1C22', 0.6));
      } catch {}
    });
    return () => {
      cancelled = true;
    };
  }, [nextUpImage]);

  // ---- Stremio subtitle addons (OpenSubtitles v3) -------------------------
  const addonIsSeries = episodes.length > 0;
  const addonSeason = episodes[currentEpisodeIndex]?.season;
  const addonEpisode = episodes[currentEpisodeIndex]?.episodeNumber;

  const [selectedAddonSubTitle, setSelectedAddonSubTitle] = useState<string | null>(null);

  // New title/episode: forget the previous one's addon subtitle.
  useEffect(() => {
    setAddonTracks([]);
    setAddonSubs([]);
    setAddonPanel(null);
    setSelectedAddonSubTitle(null);
    pendingAddonTitleRef.current = null;
    setSubtitleOffsetMs(0);
  }, [imdbId, addonSeason, addonEpisode]);

  useEffect(() => {
    setSubtitleOffsetMs(0);
  }, [streamUrl, episodeId, currentEpisodeIndex]);

  const openAddonPanel = useCallback(
    (addon: SubtitleAddon) => {
      setAddonPanel(addon);
      setAddonSubs([]);
      setAddonSubsError(null);
      if (!imdbId) {
        setAddonSubsError('Not available for this title (no IMDb id).');
        return;
      }
      if (addonIsSeries && (addonSeason == null || addonEpisode == null)) {
        setAddonSubsError('Not available for this episode.');
        return;
      }
      setAddonSubsLoading(true);
      fetchEnglishAddonSubtitles({
        manifestUrl: addon.manifestUrl,
        imdbId,
        isSeries: addonIsSeries,
        season: addonSeason,
        episode: addonEpisode,
        limit: 5,
      })
        .then((list) => {
          setAddonSubs(list);
          if (list.length === 0) setAddonSubsError('No English subtitles found.');
        })
        .catch(() => setAddonSubsError('Could not load subtitles from this addon.'))
        .finally(() => setAddonSubsLoading(false));
    },
    [imdbId, addonIsSeries, addonSeason, addonEpisode]
  );

  const selectAddonSubtitle = useCallback(
    (addon: SubtitleAddon, sub: AddonSubtitle, n: number) => {
      const trackTitle = `${addon.name} - English ${n}`;
      userChoseSubtitleRef.current = true;
      // The external track is attached by (re)loading the source, so keep the
      // playback position the same way the quality/server switch does.
      pendingRecoverySeekRef.current = currentProgRef.current.currentTime || 0;
      pendingAddonTitleRef.current = trackTitle;
      setSelectedAddonSubTitle(trackTitle);
      setSubtitleOffsetMs(0);
      setAddonTracks([
        {
          title: trackTitle,
          language: 'en',
          type: /\.vtt(\?|$)/i.test(sub.url) ? 'text/vtt' : 'application/x-subrip',
          uri: sub.url,
        },
      ]);
    },
    []
  );

  // Once the reloaded source reports its tracks, select the addon subtitle.
  const applyPendingAddonSelection = useCallback((tracks: any[]) => {
    const wanted = pendingAddonTitleRef.current;
    if (!wanted || !tracks?.length) return;
    const idx = tracks.findIndex((t: any) => (t.title || t.label || '') === wanted);
    if (idx < 0) return;
    pendingAddonTitleRef.current = null;
    setSelectedSub({ type: SelectedTrackType.INDEX, value: idx });
  }, []);

  // ---- system media session (atvTools / TV remote apps) ------------------
  // Latest closures for the native session callbacks, refreshed every render
  // so the listener below can be registered once.
  const sessionHandlersRef = useRef<{
    play: () => void;
    pause: () => void;
    seekTo: (sec: number) => void;
    seekBy: (delta: number) => void;
    next: () => void;
    previous: () => void;
    appStopped: () => void;
  } | null>(null);
  sessionHandlersRef.current = {
    play: () => setPaused(false),
    pause: () => {
      setPaused(true);
      syncProgressToStore(currentProgRef.current.currentTime, currentProgRef.current.duration);
    },
    seekTo: (sec: number) => {
      const max = currentProgRef.current.duration || duration;
      const next = Math.max(0, max > 0 ? Math.min(max, sec) : sec);
      videoRef.current?.seek(next);
      currentProgRef.current.currentTime = next;
      syncProgressToStore(next, max);
    },
    seekBy: (delta: number) => handleSeek(delta),
    next: () => {
      if (hasNextEpisode) handleNextEpisode();
    },
    previous: () => {
      if (currentEpisodeIndex > 0 && episodes.length > 0) {
        playEpisodeAtIndex(currentEpisodeIndex - 1);
      } else {
        sessionHandlersRef.current?.seekTo(0);
      }
    },
    appStopped: () => {
      if (!PAUSE_WHEN_APP_STOPPED) return;
      setPaused(true);
      syncProgressToStore(currentProgRef.current.currentTime, currentProgRef.current.duration);
    },
  };

  useEffect(() => {
    if (!PlaybackSession.available) return;
    const cmdSub = PlaybackSession.onCommand((cmd) => {
      const h = sessionHandlersRef.current;
      if (!h) return;
      switch (cmd.action) {
        case 'play':
          h.play();
          break;
        case 'pause':
          h.pause();
          break;
        case 'seekTo':
          h.seekTo(cmd.positionMs / 1000);
          break;
        case 'fastForward':
          h.seekBy(10);
          break;
        case 'rewind':
          h.seekBy(-10);
          break;
        case 'next':
          h.next();
          break;
        case 'previous':
          h.previous();
          break;
      }
    });
    const stopSub = PlaybackSession.onActivityStopped(() => sessionHandlersRef.current?.appStopped());
    return () => {
      cmdSub?.remove();
      stopSub?.remove();
      PlaybackSession.stop();
    };
  }, []);

  // Title / artwork: re-published whenever the playing item or episode changes.
  const sessionEpisode = episodes[currentEpisodeIndex];
  const sessionSubtitle =
    sessionEpisode && sessionEpisode.title !== title
      ? formatSeasonEpisodeLabel(
          sessionEpisode.season,
          sessionEpisode.episodeNumber,
          sessionEpisode.title,
          ''
        )
      : '';
  useEffect(() => {
    if (!PlaybackSession.available || !playableUrl) return;
    PlaybackSession.start({
      title,
      subtitle: sessionSubtitle,
      artworkUrl: sessionEpisode?.image || posterUrl,
      durationSec: currentProgRef.current.duration,
      hasNext: hasNextEpisode,
      hasPrevious: true,
    });
  }, [title, sessionSubtitle, posterUrl, sessionEpisode?.image, hasNextEpisode, playableUrl, reloadNonce]);

  // State / position: on every play-pause-buffer change, plus a light periodic
  // resync (the controller extrapolates the position in between).
  useEffect(() => {
    if (!PlaybackSession.available || !playableUrl) return;
    const push = () =>
      PlaybackSession.update({
        state: paused ? 'paused' : buffering ? 'buffering' : 'playing',
        positionSec: currentProgRef.current.currentTime,
        durationSec: currentProgRef.current.duration,
        hasNext: hasNextEpisode,
        hasPrevious: true,
      });
    push();
    const id = setInterval(push, 2000);
    return () => clearInterval(id);
  }, [paused, buffering, duration, hasNextEpisode, playableUrl]);

  const mergedSubtitles = useMemo(
    () =>
      addonTracks.length > 0
        ? ([...(subtitles ?? []), ...addonTracks] as any as TextTracks)
        : subtitles,
    [subtitles, addonTracks]
  );

  const formatEpisodeLabel = (ep?: EpisodeItem) =>
    ep ? formatSeasonEpisodeLabel(ep.season, ep.episodeNumber, ep.title, 'Next Episode') : '';

  const mediaTitleDisplay = useMemo(() => {
    const ep = episodes[currentEpisodeIndex];
    if (!ep || (!ep.title && ep.season == null)) return title;
    if (ep.title === title) return title;
    return `${title}.${formatSeasonEpisodeLabel(ep.season, ep.episodeNumber, ep.title, 'Episode')}`;
  }, [episodes, currentEpisodeIndex, title]);

  const nativeServerOptions = useMemo(
    () =>
      servers.map((srv, i) => {
        const row = buildSourceRow(srv, i);
        return {
          title: row.title,
          chips: row.chips,
          url: srv.url,
          selected: activeMediaUrl === srv.url,
        };
      }),
    [servers, activeMediaUrl]
  );

  const nativeQualityOptions = useMemo(
    () =>
      usableQualities.map((q, i) => {
        const row = buildSourceRow(q, i);
        return {
          title: row.title,
          chips: row.chips,
          url: q.url,
          selected: activeMediaUrl === q.url,
        };
      }),
    [usableQualities, activeMediaUrl]
  );

  const nativeSubtitleAddons = useMemo(
    () => SUBTITLE_ADDONS.map((a) => ({ id: a.manifestUrl, name: a.name })),
    []
  );

  const nativeAddonSubtitlesState = useMemo(
    () => ({
      addonId: addonPanel?.manifestUrl,
      addonName: addonPanel?.name,
      loading: addonSubsLoading,
      error: addonSubsError ?? undefined,
      items: addonSubs.map((sub, idx) => ({
        id: String(sub.id ?? idx),
        title: `${addonPanel?.name || 'Addon'} - English ${idx + 1}`,
        url: sub.url,
      })),
      selectedTitle: selectedAddonSubTitle ?? pendingAddonTitleRef.current ?? undefined,
    }),
    [addonPanel, addonSubsLoading, addonSubsError, addonSubs, selectedAddonSubTitle]
  );

  const pauseMetadata = useMemo(() => {
    const ep = episodes[currentEpisodeIndex];
    const cleanYear = mediaYear
      ? String(mediaYear).match(/(19|20)\d{2}/)?.[0] || String(mediaYear)
      : undefined;
    const epTitle = ep?.title && ep.title !== title ? ep.title : undefined;
    return {
      title: mediaTitle || title,
      logoUrl,
      year: cleanYear,
      season: ep?.season,
      episode: ep?.episodeNumber,
      episodeTitle: epTitle,
      description: ep?.synopsis || mediaSynopsis,
      cast: cast?.slice(0, 8),
    };
  }, [episodes, currentEpisodeIndex, mediaTitle, title, logoUrl, mediaYear, mediaSynopsis, cast]);

  const overlaySuppressed = showEpisodesList || showNextUpPopup || Boolean(activeSkipPopup);

  return (
    <View style={styles.container}>
      {!!playableUrl && (
      <Video
        key={`player-${reloadNonce}`}
        ref={videoRef}
        source={videoSource}
        style={StyleSheet.absoluteFill}
        resizeMode={resizeMode as ResizeMode}
        paused={paused}
        playInBackground
        bufferConfig={bufferConfig}
        selectedAudioTrack={selectedAudio}
        selectedTextTrack={selectedSub}
        selectedVideoTrack={selectedVideoTrack}
        textTracks={mergedSubtitles}
        audioBoostGain={audioBoostGain}
        audioBoostMode={audioBoostProfile === 'cinematic' ? 'cinematic' : ''}
        subtitleStyle={{
          backgroundColor: 'transparent',
          opacity: 0,
          fontSize: 28,
          // Anchored to the screen (not the video frame) so the position
          // stays put when the aspect-ratio/resize mode changes, and sits
          // low like Stremio (~32dp above the bottom edge).
          subtitlesFollowVideo: false,
          paddingBottom: 24,
        }}
        nativeControls={true}
        overlaySuppressed={overlaySuppressed}
        mediaTitle={mediaTitleDisplay}
        hasNextEpisode={hasNextEpisode}
        hasEpisodes={episodes.length > 0}
        audioBoostProfile={audioBoostProfile}
        selectedSourceQualityLabel={qualityBadge}
        activeMediaUrl={activeMediaUrl}
        serverOptions={nativeServerOptions}
        qualityOptions={nativeQualityOptions}
        subtitleAddons={nativeSubtitleAddons}
        addonSubtitlesState={nativeAddonSubtitlesState}
        subtitleOffsetMs={subtitleOffsetMs}
        pauseMetadata={pauseMetadata}
        onTogglePause={({ paused: nextPaused }) => {
          setPaused(nextPaused);
          if (nextPaused) {
            syncProgressToStore(currentProgRef.current.currentTime, currentProgRef.current.duration);
          }
        }}
        onUserSeek={({ currentTime: seekTarget }) => {
          currentProgRef.current.currentTime = seekTarget;
          syncProgressToStore(seekTarget, currentProgRef.current.duration || duration);
        }}
        onResizeModeChange={({ resizeMode: nextMode }) => {
          setResizeMode(nextMode);
        }}
        onSelectAudio={({ index, language, title: trackTitle }) => {
          setSelectedAudio({ type: SelectedTrackType.INDEX, value: index });
          usePlaybackPrefsStore.getState().setAudio(continueWatchingId, {
            language: String(language || '').toLowerCase(),
            title: String(trackTitle || '').trim(),
          });
        }}
        onSelectText={({ index, disabled }) => {
          userChoseSubtitleRef.current = true;
          const prevIdx =
            selectedSub.type === SelectedTrackType.INDEX ? Number(selectedSub.value) : -1;
          if (disabled || index < 0) {
            setSelectedAddonSubTitle(null);
            setSelectedSub({ type: SelectedTrackType.DISABLED });
            setSubtitleOffsetMs(0);
          } else {
            if (prevIdx !== index) {
              setSubtitleOffsetMs(0);
            }
            setSelectedSub({ type: SelectedTrackType.INDEX, value: index });
          }
        }}
        onSelectVideo={({ mode, index }) => {
          if (mode === 'auto' || index < 0) {
            setSelectedVideoTrack({ type: SelectedVideoTrackType.AUTO });
            setSelectedTrackListIdx(null);
          } else {
            setSelectedVideoTrack({ type: SelectedVideoTrackType.INDEX, value: String(index) });
            const listIdx = videoTracks.findIndex((t) => t.index === index);
            setSelectedTrackListIdx(listIdx >= 0 ? listIdx : null);
          }
        }}
        onLoadSubtitleAddon={({ addonId }) => {
          const addon = SUBTITLE_ADDONS.find((a) => a.manifestUrl === addonId);
          if (addon) openAddonPanel(addon);
        }}
        onSelectAddonSubtitle={({ addonId, index }) => {
          const addon = SUBTITLE_ADDONS.find((a) => a.manifestUrl === addonId) || addonPanel;
          const sub = addonSubs[index];
          if (addon && sub) {
            selectAddonSubtitle(addon, sub, index + 1);
          }
        }}
        onSubtitleOffsetChange={({ offsetMs }) => {
          setSubtitleOffsetMs(offsetMs);
        }}
        onSelectServer={({ index }) => {
          const srv = servers[index];
          if (!srv) return;
          pendingRecoverySeekRef.current = currentProgRef.current.currentTime || 0;
          setActiveMediaUrl(srv.url);
          setActiveHeaders(srv.headers);
          setActiveSourceType(srv.sourceType);
          setActiveDrm(srv.drm);
          onSelectServer?.(srv.url);
          usePlaybackPrefsStore.getState().setSource(continueWatchingId, srv);
        }}
        onSelectQualitySource={({ index }) => {
          const q = usableQualities[index];
          if (!q) return;
          pendingRecoverySeekRef.current = currentProgRef.current.currentTime || 0;
          setActiveMediaUrl(q.url);
          setActiveHeaders(q.headers);
          setActiveSourceType(q.sourceType);
          setActiveDrm(q.drm);
          onSelectQuality?.(q.url);
          usePlaybackPrefsStore.getState().setSource(continueWatchingId, q);
        }}
        onPlayerAction={({ action }) => {
          if (action === 'nextEpisode') {
            handleNextEpisode();
          } else if (action === 'vlc') {
            openInVLC();
          } else if (action === 'episodes') {
            setShowEpisodesList(true);
          } else if (action === 'cycleAudioBoost') {
            cycleAudioBoostProfile();
          } else if (action === 'close') {
            syncProgressToStore(
              currentProgRef.current.currentTime,
              currentProgRef.current.duration
            );
            onClose();
          }
        }}
        onControlsVisibility={({ controlsVisible, dialogOpen }) => {
          setNativeControlsVisible(controlsVisible);
          setNativeDialogOpen(dialogOpen);
          if (!controlsVisible && !dialogOpen) {
            setAddonPanel(null);
          }
        }}
        onLoad={(meta: any) => {
          // Source opened fine: later errors are mid-playback, not a dead link,
          // and the failed-server history no longer applies.
          playbackStartedRef.current = true;
          triedSourceUrlsRef.current = new Set();
          // Loaded fine: a later failure of this link starts its recovery over.
          linkRecoveryRef.current = null;
          const totalDur = meta.duration || 0;
          setDuration(totalDur);
          currentProgRef.current.duration = totalDur;
          if (meta.audioTracks?.length) setAudioTracks(meta.audioTracks);
          if (meta.naturalSize?.height) {
            setVideoSize({ width: meta.naturalSize.width || 0, height: meta.naturalSize.height });
          }
          if (meta.videoTracks?.length) processVideoTracks(meta.videoTracks);
          if (meta.textTracks?.length) {
            setTextTracks(meta.textTracks);
            autoSelectEnglishSubtitle(meta.textTracks);
            applyPendingAddonSelection(meta.textTracks);
          }
          setBuffering(false);

          if (pendingRecoverySeekRef.current != null) {
            const resumeAt = pendingRecoverySeekRef.current;
            pendingRecoverySeekRef.current = null;
            videoRef.current?.seek(resumeAt);
            currentProgRef.current.currentTime = resumeAt;
          } else if (!initialSeekAppliedRef.current) {
            initialSeekAppliedRef.current = true;
            if (startPosition && startPosition > 1) {
              videoRef.current?.seek(startPosition);
              currentProgRef.current.currentTime = startPosition;
            }
          }
        }}
        onVideoTracks={(e: any) => {
          if (e?.videoTracks?.length) processVideoTracks(e.videoTracks);
        }}
        onAudioTracks={(e: any) => {
          if (e?.audioTracks?.length) setAudioTracks(e.audioTracks);
        }}
        onTextTracks={(e: any) => {
          if (e?.textTracks?.length) {
            setTextTracks(e.textTracks);
            autoSelectEnglishSubtitle(e.textTracks);
            applyPendingAddonSelection(e.textTracks);
          }
        }}
        onProgress={(prog) => {
          currentProgRef.current.currentTime = prog.currentTime;

          const now = Date.now();
          if (now - lastSyncTimeRef.current > 3000) {
            lastSyncTimeRef.current = now;
            syncProgressToStore(prog.currentTime, duration);
          }

          // "Up Next" popup: fires once per episode, either right when an
          // outro marker (a `skip` interval titled "Outro") starts, or --
          // when no such marker was supplied by the provider or TheIntroDB --
          // OUTRO_FALLBACK_SECONDS (120s) before the end.
          if (!nextUpTriggeredRef.current && hasNextEpisode && duration > 0) {
            const outroInterval = (activeSkip || []).find(
              (s) => /outro/i.test(s.title || '') && s.from > 0 && s.from < duration
            );
            const triggerAt = outroInterval ? outroInterval.from : duration - OUTRO_FALLBACK_SECONDS;
            if (triggerAt >= 0 && prog.currentTime >= triggerAt && duration - prog.currentTime > 1) {
              nextUpTriggeredRef.current = true;
              setShowNextUpPopup(true);
            }
          }

          // Skip Intro/Recap popup: fires the moment playback enters an
          // interval titled "Intro" or "Recap" that hasn't already been
          // shown+dismissed this episode. Only one shows at a time --
          // intro and recap windows don't overlap in practice.
          if (!activeSkipPopupRef.current && !overlayOpenRef.current && !showNextUpPopupRef.current) {
            const hit = (activeSkip || []).find(
              (s) =>
                /intro|recap/i.test(s.title || '') &&
                !shownSkipIntervalsRef.current.has(s.from) &&
                prog.currentTime >= s.from &&
                prog.currentTime < s.to
            );
            if (hit) {
              setActiveSkipPopup(hit);
              if (skipPopupHideTimer.current) clearTimeout(skipPopupHideTimer.current);
              skipPopupHideTimer.current = setTimeout(() => {
                shownSkipIntervalsRef.current.add(hit.from);
                setActiveSkipPopup(null);
              }, 15000);
            }
          }
        }}
        onBuffer={(buf) => setBuffering(buf.isBuffering)}
        onEnd={() => {
          handleNextEpisode();
        }}
        onError={async (err) => {
          const nearEnd = duration > 0 && duration - currentProgRef.current.currentTime <= 75;
          const isIoError =
            err.error?.errorCode?.toString().includes('IO_UNEXPECTED') ||
            err.error?.errorString?.includes('IO_UNEXPECTED') ||
            err.error?.errorString?.includes('BehindLiveWindowException') ||
            err.error?.errorString?.includes('ParsingException');

          if (nearEnd && isIoError) {
            handleNextEpisode();
            return;
          }

          // Torrent source: the local stream server is just waiting on peers.
          // Re-open the same file (resuming where we were) instead of falling
          // through to the generic recovery below, which would swap the chosen
          // torrent for whatever the provider lists first.
          if (torrent.isTorrent) {
            if (torrentRetryRef.current < 3) {
              torrentRetryRef.current += 1;
              pendingRecoverySeekRef.current = currentProgRef.current.currentTime;
              setBuffering(true);
              ToastAndroid.show('Waiting for peers, retrying...', ToastAndroid.SHORT);
              torrent.reloadPlayer();
              return;
            }
            ToastAndroid.show('Torrent stalled - try another source', ToastAndroid.LONG);
            setBuffering(false);
            return;
          }

          // Link failed (often an expired link). Reload the same link once,
          // then ask the provider for new links up to twice and carry on with
          // the same server from the same position. Only after those fail do we
          // move to the next server (or pause if no server is left).
          const failedUrl = activeMediaUrl;
          if (pendingLinkRefreshRef.current === failedUrl) return;
          if (!linkRecoveryRef.current || linkRecoveryRef.current.lastUrl !== failedUrl) {
            linkRecoveryRef.current = {
              lastUrl: failedUrl,
              reloaded: false,
              refreshAttempts: 0,
            };
          }
          const recovery = linkRecoveryRef.current;
          const startedBefore = playbackStartedRef.current;
          const resumeAt = currentProgRef.current.currentTime;

          if (!recovery.reloaded) {
            recovery.reloaded = true;
            if (startedBefore) pendingRecoverySeekRef.current = resumeAt;
            setBuffering(true);
            ToastAndroid.show('Connection lost, retrying', ToastAndroid.SHORT);
            setReloadNonce((n) => n + 1);
            return;
          }

          const recoveryLink = episodes[currentEpisodeIndex]?.link || itemLink;
          if (recoveryLink && providerValue) {
            while (recovery.refreshAttempts < MAX_LINK_REFRESH_ATTEMPTS) {
              const attemptNum = recovery.refreshAttempts + 1;
              recovery.refreshAttempts = attemptNum;
              linkRefreshCountRef.current += 1;
              pendingLinkRefreshRef.current = failedUrl;
              setBuffering(true);
              ToastAndroid.show(
                `Getting a new link (${attemptNum}/${MAX_LINK_REFRESH_ATTEMPTS})`,
                ToastAndroid.SHORT
              );
              let fresh: any;
              let freshList: any[] = [];
              try {
                freshList =
                  (await providerManager.getStream({
                    link: recoveryLink,
                    type: episodes.length > 0 ? 'series' : 'movie',
                    providerValue,
                  })) || [];
                const current =
                  qualities.find((q) => q.url === failedUrl) ||
                  servers.find((q) => q.url === failedUrl);
                fresh = matchSameServer(freshList, current);
                // Without server names to match on, a single result is still the
                // same video; never guess among several.
                if (!fresh && !current?.server && freshList.length === 1) fresh = freshList[0];
              } catch (e) {
                console.warn('[TVPlayerScreen] Link refresh failed:', e);
              } finally {
                if (pendingLinkRefreshRef.current === failedUrl) pendingLinkRefreshRef.current = null;
              }
              // Viewer switched source/episode while we waited.
              if (activeMediaUrlRef.current !== failedUrl) return;
              if (fresh?.link && fresh.link !== failedUrl) {
                if (startedBefore) pendingRecoverySeekRef.current = resumeAt;
                // Keep refreshAttempts count across this generated link so at most
                // 2 new-link attempts run before moving to the next server.
                recovery.lastUrl = fresh.link;
                recovery.reloaded = true;
                setRefreshedOptions({
                  qualities: remapOptions(qualities, freshList),
                  servers: remapOptions(servers, freshList),
                });
                setActiveMediaUrl(fresh.link);
                setActiveHeaders(fresh.headers);
                setActiveSourceType(fresh.type);
                setActiveDrm(fresh.drm);
                return;
              }
              if (recovery.refreshAttempts < MAX_LINK_REFRESH_ATTEMPTS) {
                await new Promise((resolve) => setTimeout(resolve, 500));
                if (activeMediaUrlRef.current !== failedUrl) return;
              }
            }
          }

          if (startedBefore) pendingRecoverySeekRef.current = resumeAt;
          if (tryNextSourceAfterStartError()) return;
          pendingRecoverySeekRef.current = null;
          setPaused(true);
          setBuffering(false);
          ToastAndroid.show(
            startedBefore
              ? `Playback error: ${err.error?.errorString || 'Stream failed'}. Playback paused.`
              : 'No working server available. Playback paused.',
            ToastAndroid.LONG
          );
        }}
      />
      )}

      {(buffering || torrentWaiting || torrentFailed) && (
        <View style={styles.centerLoading}>
          {!torrentFailed && <ActivityIndicator size="large" color="#8A5CF6" />}
          {torrent.isTorrent && (torrentFailed || !!torrent.statusText) && (
            <Text style={styles.torrentStatusText}>
              {torrentFailed
                ? `Couldn't start torrent: ${torrent.error}\nOpen the source menu to pick another one.`
                : torrent.statusText}
            </Text>
          )}
        </View>
      )}

      {/* "Up Next" Popup -- appears at the outro marker (if the provider
          supplied one) or 120s before the end otherwise. Deliberately has
          no onFocus-driven resetInactivityTimer() calls: it's a self-
          contained modal, so it shouldn't also wake the bottom control
          bar behind it when it appears. */}
      <Modal
        visible={showNextUpPopup}
        transparent
        animationType="fade"
        onRequestClose={() => {
          setShowNextUpPopup(false);
        }}
      >
        <View style={styles.nextUpOverlay} pointerEvents="box-none">
          <View style={[styles.nextUpCard, { backgroundColor: nextUpTint }]}>
            <LinearGradient
              pointerEvents="none"
              colors={['rgba(255,255,255,0.07)', 'rgba(0,0,0,0.28)']}
              start={{ x: 0, y: 0 }}
              end={{ x: 1, y: 1 }}
              style={StyleSheet.absoluteFill}
            />
            {nextEpisodePreview?.image ? (
              <View style={styles.nextUpPosterWrap} pointerEvents="none">
                <Image
                  source={{ uri: nextEpisodePreview.image }}
                  style={StyleSheet.absoluteFill}
                  resizeMode="cover"
                />
                <LinearGradient
                  colors={[nextUpTint, `${nextUpTint}00`]}
                  locations={[0, 0.6]}
                  start={{ x: 0, y: 0 }}
                  end={{ x: 1, y: 0 }}
                  style={StyleSheet.absoluteFill}
                />
              </View>
            ) : null}

            <View style={styles.nextUpTextCol}>
              <Text numberOfLines={1} style={styles.nextUpShowTitle}>
                {title}
              </Text>
              <Text numberOfLines={1} style={styles.nextUpEpisodeLine}>
                {formatEpisodeLabel(nextEpisodePreview)}
              </Text>

              <View style={styles.nextUpActionsRow}>
                <TVFocusablePressable
                  hasTVPreferredFocus
                  scaleFocused={1.04}
                  focusedBorderColor="#FFFFFF"
                  borderRadius={10}
                  onPress={() => {
                    setShowNextUpPopup(false);
                    handleNextEpisode();
                  }}
                  style={styles.nextUpPlayBtn}
                >
                  {() => (
                    <View style={styles.nextUpBtnInner}>
                      <MaterialCommunityIcons name="play" size={18} color="#0A0A0E" />
                      <Text style={styles.nextUpPlayBtnText}>Play Now</Text>
                    </View>
                  )}
                </TVFocusablePressable>

                <TVFocusablePressable
                  scaleFocused={1.04}
                  focusedBorderColor="#FFFFFF"
                  borderRadius={10}
                  onPress={() => {
                    setShowNextUpPopup(false);
                  }}
                  style={styles.nextUpDismissBtn}
                >
                  {() => (
                    <View style={styles.nextUpBtnInner}>
                      <MaterialCommunityIcons name="close" size={18} color="#F3F4F6" />
                      <Text style={styles.nextUpDismissText}>Dismiss</Text>
                    </View>
                  )}
                </TVFocusablePressable>
              </View>
            </View>
          </View>
        </View>
      </Modal>

      {/* Skip Intro/Recap popup -- appears the moment playback enters an
          "Intro" or "Recap" interval (provider-supplied `skip`, or
          TheIntroDB as a fallback). Like the "Up Next" popup above, it's a
          self-contained modal with no onFocus-driven resetInactivityTimer()
          calls, so it never wakes the bottom control bar behind it. The
          button opens already focused (hasTVPreferredFocus) so a bare OK
          press skips immediately; Back hides it (handled in the hardware
          back-press effect above) without closing the player. */}
      <Modal
        visible={!!activeSkipPopup}
        transparent
        animationType="fade"
        onRequestClose={() => {
          if (skipPopupHideTimer.current) clearTimeout(skipPopupHideTimer.current);
          if (activeSkipPopup) shownSkipIntervalsRef.current.add(activeSkipPopup.from);
          setActiveSkipPopup(null);
        }}
      >
        <View style={styles.skipPopupOverlay} pointerEvents="box-none">
          {activeSkipPopup ? (
            <TVFocusablePressable
              hasTVPreferredFocus
              scaleFocused={1.04}
              focusedBorderColor="#FFFFFF"
              borderRadius={8}
              onPress={() => {
                if (skipPopupHideTimer.current) clearTimeout(skipPopupHideTimer.current);
                shownSkipIntervalsRef.current.add(activeSkipPopup.from);
                const seekTo = activeSkipPopup.to;
                setActiveSkipPopup(null);
                videoRef.current?.seek(seekTo);
                currentProgRef.current.currentTime = seekTo;
              }}
              style={styles.skipPopupBtn}
            >
              {() => (
                <View style={styles.nextUpBtnInner}>
                  <MaterialCommunityIcons name="skip-next" size={18} color="#0A0A0E" />
                  <Text style={styles.skipPopupBtnText}>
                    Skip {/recap/i.test(activeSkipPopup.title || '') ? 'Recap' : 'Intro'}
                  </Text>
                </View>
              )}
            </TVFocusablePressable>
          ) : null}
        </View>
      </Modal>

      {/* "Videos" Episode Picker -- scrollable list of every episode in the
          currently active season, each with its Cinemeta/Discover-sourced
          mini-poster and synopsis when available. */}
      <Modal
        visible={showEpisodesList}
        transparent
        animationType="fade"
        onRequestClose={() => {
          setShowEpisodesList(false);
        }}
      >
        <View style={styles.episodesOverlay}>
          <View style={styles.episodesCard}>
            <Text style={styles.episodesTitle}>Videos</Text>
            <ScrollView
              ref={episodesScrollRef}
              showsVerticalScrollIndicator={false}
              contentContainerStyle={styles.episodesListContent}
              onLayout={(e) => {
                episodesViewportHRef.current = e.nativeEvent.layout.height;
                tryInitialEpisodeScroll();
              }}
              onContentSizeChange={(_w, h) => {
                episodesContentHRef.current = h;
                tryInitialEpisodeScroll();
              }}
            >
              {/* Built only while open: this component re-renders on every
                  progress tick, and a hidden list of hundreds of episodes was
                  being rebuilt each time, starving key events (Back). */}
              {(showEpisodesList ? episodes : []).map((ep, idx) => {
                const isCurrent = idx === currentEpisodeIndex;
                const label = formatSeasonEpisodeLabel(
                  ep.season,
                  ep.episodeNumber,
                  ep.title,
                  `Episode ${idx + 1}`
                );
                return (
                  <TVFocusablePressable
                    key={`ep-list-${ep.id || ep.link || idx}`}
                    hasTVPreferredFocus={isCurrent}
                    scaleFocused={1.01}
                    focusedBorderColor="#8A5CF6"
                    borderRadius={12}
                    onLayout={(e) => {
                      episodeLayoutsRef.current[idx] = {
                        y: e.nativeEvent.layout.y,
                        h: e.nativeEvent.layout.height,
                      };
                      if (isCurrent) tryInitialEpisodeScroll();
                    }}
                    onFocus={() => {
                      // Held key: jump straight to the target; single press: glide.
                      const now = Date.now();
                      const rapid = now - lastEpisodeFocusAtRef.current < 250;
                      lastEpisodeFocusAtRef.current = now;
                      scrollEpisodesTo(idx, !rapid);
                    }}
                    onPress={() => {
                      setShowEpisodesList(false);
                      if (idx !== currentEpisodeIndex) playEpisodeAtIndex(idx);
                    }}
                    style={[styles.episodeListRow, isCurrent && styles.episodeListRowActive]}
                  >
                    {() => (
                      <View style={styles.episodeListRowInner}>
                        {ep.image ? (
                          <Image
                            source={{ uri: ep.image }}
                            style={styles.episodeListThumb}
                            resizeMode="cover"
                          />
                        ) : (
                          <View style={[styles.episodeListThumb, styles.episodeListThumbFallback]}>
                            <MaterialCommunityIcons name="play" size={20} color="#9CA3AF" />
                          </View>
                        )}
                        <View style={styles.episodeListTextCol}>
                          <View style={styles.episodeListHeaderRow}>
                            <Text
                              numberOfLines={1}
                              style={[styles.episodeListName, isCurrent && styles.episodeListNameActive]}
                            >
                              {label}
                            </Text>
                            {!!ep.releaseDate && (
                              <Text
                                style={[styles.episodeListDate, isCurrent && styles.episodeListDateActive]}
                              >
                                {ep.releaseDate}
                              </Text>
                            )}
                          </View>
                          {!!ep.synopsis && (
                            <Text
                              numberOfLines={2}
                              style={[
                                styles.episodeListSynopsis,
                                isCurrent && styles.episodeListSynopsisActive,
                              ]}
                            >
                              {ep.synopsis}
                            </Text>
                          )}
                        </View>
                      </View>
                    )}
                  </TVFocusablePressable>
                );
              })}
            </ScrollView>
          </View>
        </View>
      </Modal>
    </View>
  );
};

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#000000',
  },
  centerLoading: {
    ...StyleSheet.absoluteFillObject,
    justifyContent: 'center',
    alignItems: 'center',
  },
  torrentStatusText: {
    marginTop: 16,
    maxWidth: 720,
    paddingHorizontal: 24,
    color: '#E5E7EB',
    fontSize: 20,
    textAlign: 'center',
  },
  // ---- "Up Next" popup ----------------------------------------------
  nextUpOverlay: {
    flex: 1,
    justifyContent: 'flex-end',
    alignItems: 'flex-end',
    padding: 16,
  },
  nextUpCard: {
    width: 400,
    height: 150,
    borderRadius: 12,
    overflow: 'hidden',
  },
  nextUpPosterWrap: {
    position: 'absolute',
    top: 0,
    right: 0,
    bottom: 0,
    width: 170,
  },
  nextUpTextCol: {
    flex: 1,
    paddingVertical: 16,
    paddingLeft: 22,
    paddingRight: 12,
    justifyContent: 'center',
  },
  nextUpShowTitle: {
    color: '#FFFFFF',
    fontSize: 22,
    fontWeight: '600',
    marginBottom: 8,
  },
  nextUpEpisodeLine: {
    color: '#F3F4F6',
    fontSize: 15,
    fontWeight: '600',
    marginBottom: 14,
  },
  nextUpActionsRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 20,
  },
  nextUpBtnInner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  nextUpPlayBtn: {
    backgroundColor: 'rgba(255, 255, 255, 0.88)',
    paddingVertical: 10,
    paddingHorizontal: 16,
  },
  nextUpPlayBtnText: {
    color: '#0A0A0E',
    fontSize: 15,
    fontWeight: '600',
  },
  nextUpDismissBtn: {
    paddingVertical: 10,
    paddingHorizontal: 6,
  },
  nextUpDismissText: {
    color: '#F3F4F6',
    fontSize: 15,
    fontWeight: '600',
  },

  // ---- Skip Intro/Recap popup --------------------------------------------
  skipPopupOverlay: {
    flex: 1,
    justifyContent: 'flex-end',
    alignItems: 'flex-end',
    padding: 36,
  },
  skipPopupBtn: {
    flexDirection: 'row',
    backgroundColor: '#FFFFFF',
    paddingVertical: 12,
    paddingHorizontal: 20,
    borderRadius: 8,
  },
  skipPopupBtnText: {
    color: '#0A0A0E',
    fontSize: 15,
    fontWeight: '800',
  },

  // ---- "Videos" episode picker -----------------------------------------
  // A compact, right-of-center panel rather than a full-screen takeover --
  // it leaves the paused frame (and, below it, the player's own bottom
  // control bar) visible and only lightly dimmed around the edges.
  episodesOverlay: {
    flex: 1,
    backgroundColor: 'rgba(0, 0, 0, 0.4)',
    alignItems: 'center',
    justifyContent: 'center',
    paddingTop: 40,
    paddingBottom: 64,
  },
  // Narrower and taller than a first pass at this -- a compact row height
  // (small thumbnail, tight padding) is what actually gets several
  // episodes on screen at once, matching Stremio's own compact "Videos"
  // list rather than a couple of oversized cards.
  episodesCard: {
    width: 720,
    maxWidth: '56%',
    flex: 1,
    alignSelf: 'center',
    backgroundColor: 'rgba(15, 15, 19, 0.96)',
    borderRadius: 16,
    padding: 22,
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.1)',
  },
  episodesTitle: {
    color: '#FFFFFF',
    fontSize: 20,
    fontWeight: '800',
    marginBottom: 12,
  },
  episodesListContent: {
    gap: 8,
    paddingBottom: 10,
  },
  episodeListRow: {
    backgroundColor: 'rgba(255, 255, 255, 0.04)',
    borderRadius: 10,
    padding: 10,
  },
  episodeListRowActive: {
    backgroundColor: 'rgba(255, 255, 255, 0.92)',
  },
  episodeListRowInner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
  },
  episodeListThumb: {
    width: 140,
    height: 79,
    borderRadius: 6,
    backgroundColor: '#1E1E28',
  },
  episodeListThumbFallback: {
    justifyContent: 'center',
    alignItems: 'center',
  },
  episodeListTextCol: {
    flex: 1,
  },
  episodeListHeaderRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 8,
    marginBottom: 3,
  },
  episodeListName: {
    flex: 1,
    color: '#FFFFFF',
    fontSize: 15,
    fontWeight: '800',
  },
  episodeListNameActive: {
    color: '#111114',
  },
  episodeListDate: {
    color: '#9CA3AF',
    fontSize: 11,
    fontWeight: '600',
  },
  episodeListDateActive: {
    color: '#4B5563',
  },
  episodeListSynopsis: {
    color: '#9CA3AF',
    fontSize: 12,
    lineHeight: 16,
  },
  episodeListSynopsisActive: {
    color: '#3F3F46',
  },
});

export default TVPlayerScreen;
