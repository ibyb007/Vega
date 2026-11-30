import React, {
  useState,
  useEffect,
  useCallback,
  useMemo,
  useRef,
  forwardRef,
  useImperativeHandle,
} from 'react';
import {
  View,
  Text,
  StyleSheet,
  Image,
  ActivityIndicator,
  Modal,
  ToastAndroid,
  useWindowDimensions,
  findNodeHandle,
} from 'react-native';
import MaterialCommunityIcons from '@expo/vector-icons/MaterialCommunityIcons';
import MaterialIcons from '@expo/vector-icons/MaterialIcons';
import { TVHeroMeta, TVHeroMedia } from '../../components/tv/TVHeroMeta';
import { TVFocusablePressable } from '../../components/tv/TVFocusablePressable';
import { TVNoProviderFallback } from '../../components/tv/TVNoProviderFallback';
import useContentStore from '../../lib/zustand/contentStore';
import useContinueWatchingStore from '../../lib/zustand/continueWatchingStore';
import { useHomePageData } from '../../lib/hooks/useHomePageData';
import { useNuvioFallbackRows } from '../../lib/hooks/useNuvioFallbackRows';
import {
  hasCustomStremioCatalogSettings,
  isStremioProvider,
  prefetchStremioDetails,
} from '../../lib/services/stremioAddon';
import { providerManager } from '../../lib/services/ProviderManager';
import { getOrFetchMetadata, prefetchMetadata } from '../../lib/services/metadataCache';
import { formatEpisodeLabel } from '../../lib/utils/episodeParsing';
import {
  resolveCinemetaHero,
  completeCinemetaHero,
  CinemetaHeroData,
} from '../../lib/services/cinemetaService';
import { getTmdbApiKey } from '../../lib/hooks/useTmdbStory';
import { fetchTmdbRating, resolveTmdbIdentityLite } from '../../lib/services/tmdbDetailsService';
import { TVRoute } from '../../lib/native/NavRail';
import { registerRailLeftEdge } from '../../lib/tv/registerRailLeftEdge';
import {
  VegaBrowse,
  VegaBrowseItemEvent,
  VegaBrowseNeedMoreEvent,
  VegaBrowseRowPayload,
  focusVegaBrowse,
} from '../../lib/native/VegaBrowse';
import { isHorizontalLiveItem } from '../../lib/tv/cardLayout';

// Stable empty fallback.
const EMPTY_ROWS: any[] = [];
const MAX_ROW_POSTS = 300;
const HERO_APPLY_DELAY_MS = 80;
const PREFETCH_DELAY_MS = 300;
const SECONDARY_FETCH_MAX_DELAY_MS = 4000;

let lastFocusedRowKey: string | null = null;
let lastFocusedCol = 0;

// A row's *identity* -- not its current array position. Continue Watching
// gaining its first-ever poster, or losing its last one, inserts/removes a
// whole row and shifts every later row's index; keying off index alone (the
// old behaviour) made every later row's wrapper -- and every card's focus
// key inside it -- change identity too, on every such shift. `sourceLabel`
// disambiguates the same catalog `filter`/`title` fetched from two
// different providers (primary vs. the secondary provider row).
const getRowId = (row: any): string =>
  `${row?.sourceLabel || (row?.isHistory ? 'continue-watching' : 'primary')}::${row?.filter || row?.title || 'row'}`;

// ---------------------------------------------------------------------------
// Hero enrichment cache
//
// What the hero learned about a title (Cinemeta's 16:9 backdrop, synopsis,
// rating, ...) is remembered per provider+link, so focusing a card again --
// D-pad back and forth along a row, the same title in two rows -- paints the
// finished hero on the very first frame with no network and no poster ->
// backdrop swap. Small plain objects only (never the full Cinemeta meta),
// oldest evicted first. A result without a backdrop is only trusted for a
// few minutes, so a Cinemeta hiccup can't leave a title on the poster
// fallback for the rest of the session.
// ---------------------------------------------------------------------------
interface HeroEnrichment {
  backdrop: string | null;
  description: string;
  rating: string | null;
  year: string | null;
  genres: string[];
  cast: string[];
  runtime: string | null;
  cachedAt: number;
}
const HERO_ENRICHMENT_CACHE_LIMIT = 150;
const HERO_ENRICHMENT_RETRY_MS = 5 * 60 * 1000;
const heroEnrichmentCache = new Map<string, HeroEnrichment>();

const readHeroEnrichment = (key: string): HeroEnrichment | undefined => {
  const cached = heroEnrichmentCache.get(key);
  if (!cached) return undefined;
  if (!cached.backdrop && Date.now() - cached.cachedAt > HERO_ENRICHMENT_RETRY_MS) {
    heroEnrichmentCache.delete(key);
    return undefined;
  }
  return cached;
};

const writeHeroEnrichment = (key: string, value: HeroEnrichment) => {
  heroEnrichmentCache.delete(key);
  heroEnrichmentCache.set(key, value);
  if (heroEnrichmentCache.size > HERO_ENRICHMENT_CACHE_LIMIT) {
    const oldest = heroEnrichmentCache.keys().next().value;
    if (oldest !== undefined) heroEnrichmentCache.delete(oldest);
  }
};

const isEmptyEnrichment = (e: HeroEnrichment) =>
  !e.backdrop &&
  !e.description &&
  !e.rating &&
  !e.year &&
  e.genres.length === 0 &&
  e.cast.length === 0 &&
  !e.runtime;

// Folds what Cinemeta returned into the enrichment being built. The
// provider's own synopsis/rating (already in `enrichment`) win over
// Cinemeta's; everything else Cinemeta has is taken.
const mergeCinemetaHero = (enrichment: HeroEnrichment, hero: CinemetaHeroData) => {
  if (hero.background) enrichment.backdrop = hero.background;
  if (!enrichment.description && hero.description) enrichment.description = hero.description;
  if (!enrichment.rating && hero.rating) enrichment.rating = hero.rating;
  if (hero.year) enrichment.year = hero.year;
  if (hero.genres?.length) enrichment.genres = hero.genres;
  if (hero.cast?.length) enrichment.cast = hero.cast;
  if (hero.runtime) enrichment.runtime = hero.runtime;
};

// Layers an enrichment over a hero. Every field is "only if we have it", so
// whatever the base hero already shows (poster fallback, provider synopsis,
// ...) stays when Cinemeta had nothing better.
// `keepBackdrop`: the title came from the Nuvio catalog and already has its own
// banner; Cinemeta must not swap that for a different image.
const applyEnrichment = (
  hero: TVHeroMedia,
  e: HeroEnrichment,
  isHistory: boolean,
  keepBackdrop: boolean = false
): TVHeroMedia => ({
  ...hero,
  backdropUrl: keepBackdrop ? hero.backdropUrl : e.backdrop || hero.backdropUrl,
  hasLandscapeBackdrop: keepBackdrop ? hero.hasLandscapeBackdrop : e.backdrop ? true : hero.hasLandscapeBackdrop,
  isPosterFallback: keepBackdrop ? hero.isPosterFallback : e.backdrop ? false : hero.isPosterFallback,
  // Continue Watching keeps its "Resume watching (N%)" line.
  overview: isHistory ? hero.overview : e.description || hero.overview,
  rating: e.rating || hero.rating,
  year: e.year || hero.year,
  runtime: e.runtime || hero.runtime,
  genres: e.genres.length > 0 ? e.genres : hero.genres,
  cast: e.cast.length > 0 ? e.cast : hero.cast,
});

const tagRowsWithProvider = (rows: any[], providerValue?: string) =>
  rows.map((row) => ({
    ...row,
    Posts: (row.Posts || []).map((post: any) => ({
      ...post,
      provider: post.provider || providerValue,
    })),
  }));

// ---------------------------------------------------------------------------
// Hero host
//
// The hero (backdrop + title/synopsis) used to live in TVHomeScreen's own
// state, so *every* D-pad move -> setActiveHero -> re-rendered the whole
// screen: every row, every card. With a second source active that is twice
// as many rows. The hero state now lives here instead and TVHomeScreen
// drives it imperatively, so a focus change only re-renders this component.
// ---------------------------------------------------------------------------
type HeroSetter = React.Dispatch<React.SetStateAction<TVHeroMedia | null>>;
interface HeroHostHandle {
  set: HeroSetter;
}

const HeroHost = React.memo(
  forwardRef<HeroHostHandle>((_props, ref) => {
    const [media, setMedia] = useState<TVHeroMedia | null>(null);
    useImperativeHandle(ref, () => ({ set: setMedia }), []);
    return <TVHeroMeta media={media} />;
  })
);

interface TVHomeScreenProps {
  onSelectItem: (item: any) => void;
  onResumeItem?: (item: any) => void;
  onOpenDiscoverItem?: (
    item: any,
    resumeHint?: {
      providerValue?: string;
      infoUrl?: string;
      episodeKey?: string;
      episodeLink?: string;
      position?: number;
      duration?: number;
    },
  ) => void;
  onNavigateRoute?: (route: TVRoute) => void;
  onRegisterBackHandler?: (handler: (() => boolean) | null) => void;
  onRegisterEntryHandleGetter?: (getter: (() => number | null) | null) => void;
  onRegisterReturnFocusTrigger?: (trigger: (() => void) | null) => void;
  resetFocusOnMount?: boolean;
}

export const TVHomeScreen: React.FC<TVHomeScreenProps> = ({
  onSelectItem,
  onResumeItem,
  onOpenDiscoverItem,
  onNavigateRoute,
  onRegisterBackHandler,
  onRegisterEntryHandleGetter,
  onRegisterReturnFocusTrigger,
  resetFocusOnMount,
}) => {
  // When the user actually leaves the Home tab for a different rail tab and
  // comes back (a real tab switch, as opposed to opening details/player and
  // returning), App.tsx passes `resetFocusOnMount=true` for this one mount.
  // Forget whatever was last focused so this mount behaves exactly like a
  // fresh app launch: focus lands on the 1st Continue Watching poster if one
  // exists, otherwise the 1st poster of the 1st row. Guarded by a ref so it
  // only runs once per mount and never disturbs normal in-tab resume
  // behaviour (e.g. going to details and back) on later re-renders.
  const resetFocusConsumedRef = useRef(false);
  if (resetFocusOnMount && !resetFocusConsumedRef.current) {
    resetFocusConsumedRef.current = true;
    lastFocusedRowKey = null;
    lastFocusedCol = 0;
  }

  const provider = useContentStore((state) => state.provider);
  const secondaryProvider = useContentStore((state) => state.secondaryProvider);
  const installedProviders = useContentStore((state) => state.installedProviders);
  const continueWatchingItems = useContinueWatchingStore((state) => state.items) || EMPTY_ROWS;
  const removeItemFromHistory = useContinueWatchingStore((state) => state.removeItem);
  const { width: SCREEN_WIDTH, height: SCREEN_HEIGHT } = useWindowDimensions();

  const [itemToDelete, setItemToDelete] = useState<any | null>(null);
  const [confirmingRemoveAll, setConfirmingRemoveAll] = useState(false);

  const heroHostRef = useRef<HeroHostHandle>(null);
  const heroInitializedRef = useRef(false);
  const heroRequestIdRef = useRef(0);
  const heroApplyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const heroEnrichTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const prefetchTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  // The screen's callbacks come from App.tsx as fresh inline arrows on every
  // App render; read them through a ref so the memoised cards below never
  // see a changed handler because of that.
  const propsRef = useRef({ onSelectItem, onOpenDiscoverItem });
  propsRef.current = { onSelectItem, onOpenDiscoverItem };

  const hasProviders = Boolean(
    installedProviders && installedProviders.length > 0 && provider?.value
  );
  const hasSecondaryProvider = Boolean(
    secondaryProvider?.value &&
      secondaryProvider.value !== provider?.value &&
      installedProviders?.some((p) => p.value === secondaryProvider.value)
  );

  const primaryQuery = useHomePageData({
    provider,
    enabled: hasProviders,
  });
  const homeData: any[] = primaryQuery.data ?? EMPTY_ROWS;
  const isLoading = primaryQuery.isLoading;

  // Let the primary source finish its (re)fetch before the secondary one
  // starts its own; both go through the same single provider-sandbox
  // WebView, and hitting it with two full home-page fetches at once is what
  // froze input. Cached rows for the secondary source still show instantly.
  const [secondaryDelayElapsed, setSecondaryDelayElapsed] = useState(false);
  useEffect(() => {
    if (!hasSecondaryProvider) return;
    const timer = setTimeout(() => setSecondaryDelayElapsed(true), SECONDARY_FETCH_MAX_DELAY_MS);
    return () => clearTimeout(timer);
  }, [hasSecondaryProvider]);

  const secondaryQuery = useHomePageData({
    provider: secondaryProvider || provider,
    enabled: hasSecondaryProvider && (!primaryQuery.isFetching || secondaryDelayElapsed),
  });
  const secondaryHomeData: any[] = secondaryQuery.data ?? EMPTY_ROWS;

  // Hardware remote BACK: only handle this screen's own back-stack (the
  // remove/confirm dialog). If there's nothing local to close, report
  // "not handled" so App.tsx moves focus to the Home button on the rail.
  useEffect(() => {
    const handleBack = () => {
      if (itemToDelete) {
        setItemToDelete(null);
        setConfirmingRemoveAll(false);
        return true;
      }
      return false;
    };

    onRegisterBackHandler?.(handleBack);
    return () => onRegisterBackHandler?.(null);
  }, [itemToDelete, onRegisterBackHandler]);

  const watchHistory = useMemo(() => {
    return [...continueWatchingItems]
      .filter((item) => Boolean(item.providerValue || item.infoUrl))
      .sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  }, [continueWatchingItems]);

  // Each source's rows are built in their own memo so a change to one of
  // them (Continue Watching updating, the secondary source finishing its
  // refetch) doesn't rebuild -- and hand new object identities to -- the
  // others. That is what lets the memoised rows below skip re-rendering.
  const historyRow = useMemo(
    () =>
      watchHistory.length > 0
        ? {
            title: 'Continue Watching',
            filter: 'continue-watching',
            Posts: watchHistory,
            isHistory: true,
          }
        : null,
    [watchHistory]
  );

  const primaryRows = useMemo(
    () =>
      tagRowsWithProvider(
        homeData.filter((r) => r.Posts && r.Posts.length > 0),
        provider?.value
      ),
    [homeData, provider?.value]
  );

  const secondaryProviderValue = secondaryProvider?.value;
  const secondaryProviderName = secondaryProvider?.display_name;
  const secondaryRows = useMemo(() => {
    if (!hasSecondaryProvider) return EMPTY_ROWS;
    return tagRowsWithProvider(
      secondaryHomeData.filter((r) => r.Posts && r.Posts.length > 0),
      secondaryProviderValue
    ).map((row) => ({
      ...row,
      sourceLabel: secondaryProviderName,
    }));
  }, [hasSecondaryProvider, secondaryHomeData, secondaryProviderValue, secondaryProviderName]);

  // When the active addon(s) have no catalog of their own (or none of it
  // loaded), fill Home from the Nuvio catalog instead of showing nothing.
  const secondaryBusy = hasSecondaryProvider && secondaryQuery.isPending;
  const needsNuvioFallback =
    hasProviders &&
    !primaryQuery.isLoading &&
    !secondaryBusy &&
    primaryRows.length === 0 &&
    secondaryRows.length === 0 &&
    !hasCustomStremioCatalogSettings(provider?.value);
  const nuvio = useNuvioFallbackRows(needsNuvioFallback);
  const nuvioRows = needsNuvioFallback ? nuvio.rows : EMPTY_ROWS;

  // Extra catalog pages fetched as focus nears the end of a row (see
  // loadMoreRow). Kept apart from the query data so refetches don't drop them.
  const [extraPosts, setExtraPosts] = useState<Record<string, any[]>>({});
  const pagingRef = useRef<Record<string, { page: number; loading: boolean; done: boolean }>>({});
  const pagingAbortRef = useRef<AbortController | null>(null);
  const extraPostsRef = useRef<Record<string, any[]>>({});
  extraPostsRef.current = extraPosts;

  useEffect(() => {
    pagingRef.current = {};
    setExtraPosts({});
  }, [provider?.value, secondaryProviderValue]);
  useEffect(() => () => pagingAbortRef.current?.abort(), []);

  const withExtras = (rows: any[]) =>
    rows.map((row) => {
      const extra = extraPosts[getRowId(row)];
      if (!extra || extra.length === 0) return row;
      const seen = new Set(row.Posts.map((p: any) => p?.link || p?.infoUrl || p?.id));
      const fresh = extra.filter((p) => !seen.has(p?.link || p?.infoUrl || p?.id));
      return fresh.length > 0
        ? { ...row, Posts: [...row.Posts, ...fresh].slice(0, MAX_ROW_POSTS) }
        : row;
    });
  const primaryRowsPaged = useMemo(() => withExtras(primaryRows), [primaryRows, extraPosts]);
  const secondaryRowsPaged = useMemo(() => withExtras(secondaryRows), [secondaryRows, extraPosts]);

  const loadMoreRow = useCallback((row: any) => {
    if (!row || row.isHistory || !row.filter) return;
    const first = row.Posts?.[0];
    const providerValue = first?.provider;
    if (!providerValue || first?.nuvioFallback) return;
    if ((row.Posts?.length || 0) >= MAX_ROW_POSTS) return;

    const rowId = getRowId(row);
    const state = (pagingRef.current[rowId] ||= { page: 1, loading: false, done: false });
    if (state.loading || state.done) return;
    state.loading = true;
    const nextPage = state.page + 1;
    const controller = (pagingAbortRef.current ||= new AbortController());

    providerManager
      .getPosts({ filter: row.filter, page: nextPage, providerValue, signal: controller.signal })
      .then((posts) => {
        const incoming = (posts || []).map((p: any) => ({ ...p, provider: p.provider || providerValue }));
        if (incoming.length === 0) {
          state.done = true;
          return;
        }
        const have = new Set(
          [...(row.Posts || []), ...(extraPostsRef.current[rowId] || [])].map(
            (p: any) => p?.link || p?.infoUrl || p?.id
          )
        );
        const fresh = incoming.filter((p: any) => !have.has(p?.link || p?.infoUrl || p?.id));
        // A provider that ignores `page` just repeats itself: stop asking.
        if (fresh.length === 0) {
          state.done = true;
          return;
        }
        state.page = nextPage;
        if (incoming.length < 5) state.done = true;
        setExtraPosts((prev) => ({ ...prev, [rowId]: [...(prev[rowId] || []), ...fresh] }));
      })
      .catch(() => {
        state.done = true;
      })
      .finally(() => {
        state.loading = false;
      });
  }, []);

  const displayRows = useMemo(() => {
    const rows: any[] = [];
    if (historyRow) rows.push(historyRow);
    rows.push(...primaryRowsPaged);
    rows.push(...secondaryRowsPaged);
    rows.push(...nuvioRows);
    return rows;
  }, [historyRow, primaryRowsPaged, secondaryRowsPaged, nuvioRows]);

  const updateHeroWithBestMetadata = useCallback(
    (item: any, isHistory: boolean = false, immediate: boolean = false) => {
      const requestId = ++heroRequestIdRef.current;
      if (heroApplyTimerRef.current) {
        clearTimeout(heroApplyTimerRef.current);
        heroApplyTimerRef.current = null;
      }
      if (heroEnrichTimerRef.current) {
        clearTimeout(heroEnrichTimerRef.current);
        heroEnrichTimerRef.current = null;
      }

      const posterImage = item.poster || item.background || item.image;
      const targetUrl = item.infoUrl || item.link;
      const targetProvider = item.providerValue || item.provider || provider?.value;

      // For Continue Watching entries resumed via the Discover screen's
      // results inspector, the real 16:9 image lives on the attached
      // `discoverSource` catalog item's own `banner` field (see
      // CatalogMediaItem) -- not on the history entry's top-level
      // background/backdrop fields, which are only ever populated for
      // entries that went through Home's own Cinemeta enrichment. Without
      // this fallback those entries always looked like they had no
      // backdrop at all, even though one was sitting right there.
      const ds = item.discoverSource;
      const sourceBackdrop =
        item.background || item.backdrop || item.banner || ds?.banner || null;
      const hasSourceBackdrop = Boolean(sourceBackdrop);

      const progressPercent =
        item.duration && item.position
          ? Math.min(100, Math.round((item.position / item.duration) * 100))
          : 0;
      const episodeTitle =
        item.episodeTitle ||
        (item.episode?.title && item.episode.title !== item.title
          ? item.episode.title
          : undefined);
      // "S01E02-Trust Fall" style second header line -- only meaningful
      // for a series entry (episodeTitle unset for movies), using the
      // real season/episode numbers carried on the stored episode when
      // available.
      const episodeLabel = episodeTitle
        ? formatEpisodeLabel(item.episode?.season, item.episode?.episodeNumber, episodeTitle)
        : undefined;
      // Don't show a generic "select title to browse..." placeholder before
      // the real synopsis has been fetched -- leave it blank instead and let
      // the enrichment below fill it in once actual metadata arrives.
      const baseOverview = isHistory
        ? `Resume watching (${progressPercent}%)`
        : item.extra || item.description || undefined;

      // Already learned this title's Cinemeta backdrop/metadata? Paint it
      // straight into the first frame instead of poster -> backdrop later.
      // Entries played from Discover already carry a backdrop, but not the
      // rest of the header (runtime, year, rating, genres, cast) -- those
      // are looked up in Cinemeta by the catalog item's IMDb id, so they
      // are enriched too, keyed by that id rather than a provider link.
      const dsImdb: string | null = (() => {
        const id = String(ds?.imdb_id || ds?.id || '').trim();
        return /^tt\d+$/i.test(id) ? id.toLowerCase() : null;
      })();
      const isLiveItem = isHorizontalLiveItem(item, { providerValue: targetProvider });
      // Nuvio-catalog titles (Home fallback rows and Continue Watching entries
      // played from them) carry the catalog's own banner: use it as the
      // backdrop and don't replace it with Cinemeta's. Metadata (synopsis,
      // rating, ...) is still enriched. Separate cache key, since that cached
      // enrichment deliberately has no backdrop.
      const keepNuvioBackdrop = Boolean(ds?.banner);
      const discoverKey = dsImdb
        ? keepNuvioBackdrop
          ? `discover::nb::${dsImdb}`
          : `discover::${dsImdb}`
        : null;
      const enrichKey =
        isLiveItem
          ? null
          : item.nuvioFallback
          ? discoverKey
          : isHistory && ds && dsImdb
          ? discoverKey
          : !hasSourceBackdrop && targetUrl && targetProvider
            ? `${targetProvider}::${targetUrl}`
            : null;
      const cachedEnrichment = enrichKey ? readHeroEnrichment(enrichKey) : undefined;

      const rawBaseHero: TVHeroMedia = {
        // Discover entries: the matched catalog item is Cinemeta-sourced, so
        // its canonical title wins over whatever the playing provider called
        // the post.
        title: ds?.title || item.title,
        subtitle: isHistory ? episodeLabel : undefined,
        backdropUrl: sourceBackdrop || posterImage || undefined,
        posterUrl: posterImage,
        overview: baseOverview,
        year: ds?.year ? String(ds.year) : item.year ? String(item.year) : undefined,
        rating: ds?.rating ? String(ds.rating) : item.rating ? String(item.rating) : undefined,
        runtime: ds?.runtime || item.runtime || undefined,
        genres: ds?.genres?.length ? ds.genres : item.genres?.length ? item.genres : undefined,
        cast: ds?.cast?.length ? ds.cast : undefined,
        hasLandscapeBackdrop: hasSourceBackdrop,
        isPosterFallback: !hasSourceBackdrop,
      };
      const baseHero = cachedEnrichment
        ? applyEnrichment(rawBaseHero, cachedEnrichment, isHistory, keepNuvioBackdrop)
        : rawBaseHero;

      const applyBaseHero = () => {
        heroApplyTimerRef.current = null;
        if (requestId !== heroRequestIdRef.current) return;
        heroHostRef.current?.set(baseHero);
      };

      if (immediate) {
        applyBaseHero();
      } else {
        heroApplyTimerRef.current = setTimeout(applyBaseHero, HERO_APPLY_DELAY_MS);
      }

      if (!enrichKey || cachedEnrichment) return;

      heroEnrichTimerRef.current = setTimeout(async () => {
        if (requestId !== heroRequestIdRef.current) return;

        const enrichment: HeroEnrichment = {
          backdrop: null,
          description: '',
          rating: null,
          year: null,
          genres: [],
          cast: [],
          runtime: null,
          cachedAt: Date.now(),
        };
        let info: any = null;
        let completion: Promise<CinemetaHeroData> | null = null;

        // 1. The provider's own details (synopsis, rating, and the type /
        //    ids / year the Cinemeta lookup below can use). Usually already
        //    warm from the neighbour prefetch.
        try {
          if (!enrichKey.startsWith('discover::')) {
            info = await getOrFetchMetadata(targetUrl, targetProvider);
          }
          if (requestId !== heroRequestIdRef.current) return;
          if (info?.synopsis) enrichment.description = info.synopsis;
          if (info?.rating) enrichment.rating = String(info.rating);
        } catch {}

        // 2. Cinemeta's 16:9 backdrop (+ synopsis/rating/year/genres/cast):
        //    by the provider's IMDb id when it gives one, otherwise by
        //    title -- the same matcher the details and Discover screens
        //    use, so a provider without ids still gets artwork. Anything
        //    it can't confidently match simply leaves the hero as it is
        //    now (the provider's own image, poster fallback).
        try {
          const isSeries = Boolean(info?.linkList?.some((l: any) => l?.episodesLink));
          const tagYear = (info?.tags || [])
            .map((t: any) => String(t).trim())
            .find((t: string) => /^(19|20)\d{2}$/.test(t));
          const hero = await resolveCinemetaHero({
            title: ds?.title || info?.title || item.title,
            type: ds ? ds.type : isSeries ? 'series' : info?.type || item.type,
            imdbId: info?.imdbId || (ds ? dsImdb : undefined),
            populateMeta: ds ? true : info?.populateMeta === true,
            tmdbId: info?.tmdbId,
            year: tagYear,
            preferTopRanked: true,
            needsDescription: !enrichment.description,
          });
          if (requestId !== heroRequestIdRef.current) return;

          if (hero) {
            mergeCinemetaHero(enrichment, hero);
            // A title-matched hero comes from a catalog search row: fast,
            // and it has the backdrop/synopsis/year, but not rating,
            // genres or cast. Start the full-meta fetch for those now, in
            // parallel with the backdrop download below, without holding
            // the first paint back for it.
            if (!hero.complete) completion = completeCinemetaHero(hero);
          }
        } catch {}

        if (keepNuvioBackdrop) enrichment.backdrop = null;

        // 3. Load the backdrop into the image cache *before* swapping it in,
        //    so the hero never flashes blank while a big image downloads --
        //    and a dead URL just keeps the current image instead of
        //    replacing it with nothing.
        if (enrichment.backdrop) {
          try {
            await Image.prefetch(enrichment.backdrop);
          } catch {
            enrichment.backdrop = null;
          }
        }

        // First paint: backdrop + synopsis + year, as soon as the image is
        // in the cache. Only if this is still the hero being shown.
        if (requestId === heroRequestIdRef.current && !isEmptyEnrichment(enrichment)) {
          heroHostRef.current?.set((prev) =>
            prev ? applyEnrichment(prev, enrichment, isHistory, keepNuvioBackdrop) : prev
          );
        }

        // Second paint: rating / genres / cast from the full meta. Awaited
        // even if focus has moved on -- the download is already under way
        // and it lets the cache below hold the *finished* result, so
        // coming back to this card never needs the network again.
        if (completion) {
          const full = await completion;
          // The backdrop was already prefetched (or dropped as dead) above;
          // don't let the full meta's copy of the same URL undo that.
          const settledBackdrop = enrichment.backdrop;
          mergeCinemetaHero(enrichment, full);
          enrichment.backdrop = settledBackdrop;
        }

        // Still no rating (provider and Cinemeta both had none): ask TMDB.
        // Needs a TMDB key; silently skipped without one.
        let tmdbRatingAdded = false;
        if (!enrichment.rating && getTmdbApiKey()) {
          try {
            const isSeriesTitle =
              (ds ? ds.type : info?.linkList?.some((l: any) => l?.episodesLink) ? 'series' : info?.type || item.type) ===
              'series';
            const tagYear = (info?.tags || [])
              .map((t: any) => String(t).trim())
              .find((t: string) => /^(19|20)\d{2}$/.test(t));
            const identity = await resolveTmdbIdentityLite({
              tmdbId: info?.tmdbId,
              imdbId: info?.imdbId || (ds ? dsImdb : undefined),
              title: ds?.title || info?.title || item.title,
              year: enrichment.year || tagYear,
              kind: isSeriesTitle ? 'series' : 'movie',
            });
            const tmdbRating = identity ? await fetchTmdbRating(identity) : undefined;
            if (tmdbRating) {
              enrichment.rating = tmdbRating;
              tmdbRatingAdded = true;
            }
          } catch {}
        }

        // A provider that failed to answer isn't cached (nothing learned),
        // so the next focus retries.
        if (info || ds || enrichment.backdrop) writeHeroEnrichment(enrichKey, enrichment);
        if ((completion || tmdbRatingAdded) && requestId === heroRequestIdRef.current) {
          heroHostRef.current?.set((prev) =>
            prev ? applyEnrichment(prev, enrichment, isHistory, keepNuvioBackdrop) : prev
          );
        }
      }, 250);
    },
    [provider?.value]
  );

  useEffect(() => {
    // The hero host only exists once the real screen (not the loading /
    // no-provider fallback) is on screen; wait for it before seeding.
    if (heroInitializedRef.current || !heroHostRef.current) return;
    if (visibleRows.length > 0) {
      const targetRow =
        (lastFocusedRowKey && visibleRows.find((r: any) => getRowId(r) === lastFocusedRowKey)) ||
        visibleRows[0];
      const targetItem =
        targetRow?.Posts?.[lastFocusedCol] || targetRow?.Posts?.[0];
      if (targetItem) {
        heroInitializedRef.current = true;
        updateHeroWithBestMetadata(targetItem, Boolean(targetRow.isHistory), true);
      }
    }
  }, [visibleRows, updateHeroWithBestMetadata, hasProviders, isLoading]);

  useEffect(() => {
    return () => {
      heroRequestIdRef.current += 1;
      if (heroApplyTimerRef.current) {
        clearTimeout(heroApplyTimerRef.current);
        heroApplyTimerRef.current = null;
      }
      if (heroEnrichTimerRef.current) {
        clearTimeout(heroEnrichTimerRef.current);
        heroEnrichTimerRef.current = null;
      }
      if (prefetchTimerRef.current) {
        clearTimeout(prefetchTimerRef.current);
        prefetchTimerRef.current = null;
      }
    };
  }, []);

  const browseNodeRef = useRef<View | null>(null);
  const visibleRows = useMemo(
    () => displayRows.filter((row: any) => row?.Posts && row.Posts.length > 0),
    [displayRows]
  );
  const visibleRowsRef = useRef(visibleRows);
  visibleRowsRef.current = visibleRows;

  const nativeBrowseRows: VegaBrowseRowPayload[] = useMemo(
    () =>
      visibleRows.map((row: any) => {
        const isHistory = Boolean(row.isHistory);
        return {
          key: getRowId(row),
          title: String(row.title || ''),
          sourceLabel: row.sourceLabel ? String(row.sourceLabel) : undefined,
          isHistory,
          items: (row.Posts || []).map((item: any, pIndex: number) => {
            const isLive =
              !isHistory &&
              isHorizontalLiveItem(item, {
                providerValue: item?.provider || provider?.value,
                rowFilter: row.filter,
                rowTitle: row.title,
              });
            const progressPercent =
              item?.duration && item?.position
                ? Math.min(100, Math.round((item.position / item.duration) * 100))
                : 0;
            return {
              id: String(item?.infoUrl || item?.link || item?.id || pIndex),
              title: String(item?.title || ''),
              poster: isLive
                ? String(item?.image || item?.poster || item?.background || '')
                : String(item?.poster || item?.background || item?.image || ''),
              cardType: isLive ? 'live' : isHistory ? 'compact' : 'poster',
              progressPercent,
              badge: isLive ? String(item?.tag || '') : '',
            };
          }),
        };
      }),
    [visibleRows]
  );

  const bindBrowseRef = useCallback((el: View | null) => {
    browseNodeRef.current = el;
    if (el) {
      registerRailLeftEdge('home', el);
    }
  }, []);

  useEffect(() => {
    onRegisterEntryHandleGetter?.(() =>
      browseNodeRef.current ? findNodeHandle(browseNodeRef.current) : null
    );
    return () => onRegisterEntryHandleGetter?.(null);
  }, [onRegisterEntryHandleGetter]);

  useEffect(() => {
    onRegisterReturnFocusTrigger?.(() => focusVegaBrowse(browseNodeRef.current));
    return () => onRegisterReturnFocusTrigger?.(null);
  }, [onRegisterReturnFocusTrigger]);

  // Restore focus to VegaBrowse once the delete confirmation modal closes.
  const prevItemToDeleteRef = useRef<any | null>(null);
  useEffect(() => {
    const hadItem = Boolean(prevItemToDeleteRef.current);
    prevItemToDeleteRef.current = itemToDelete;
    if (hadItem && !itemToDelete) {
      const t = setTimeout(() => focusVegaBrowse(browseNodeRef.current), 40);
      return () => clearTimeout(t);
    }
  }, [itemToDelete]);

  const handleBrowseItemFocused = useCallback(
    (ev: VegaBrowseItemEvent) => {
      const rows = visibleRowsRef.current;
      const row = rows[ev.rowIndex];
      const item = row?.Posts?.[ev.colIndex];
      if (!row || !item) return;

      lastFocusedRowKey = ev.rowKey;
      lastFocusedCol = ev.colIndex;
      heroInitializedRef.current = true;
      const isHistory = Boolean(row.isHistory);

      updateHeroWithBestMetadata(item, isHistory, false);

      if (prefetchTimerRef.current) {
        clearTimeout(prefetchTimerRef.current);
        prefetchTimerRef.current = null;
      }
      const targetUrl = item.infoUrl || item.link;
      const targetProvider = item.providerValue || item.provider || provider?.value;
      if (targetUrl && targetProvider && !item.nuvioFallback) {
        prefetchTimerRef.current = setTimeout(() => {
          prefetchTimerRef.current = null;
          if (isStremioProvider(targetProvider)) {
            prefetchStremioDetails(targetProvider, targetUrl);
          } else {
            prefetchMetadata(targetUrl, targetProvider);
          }
        }, PREFETCH_DELAY_MS);
      }
    },
    [updateHeroWithBestMetadata, provider?.value]
  );

  const handleBrowseItemPress = useCallback((ev: VegaBrowseItemEvent) => {
    const row = visibleRowsRef.current[ev.rowIndex];
    const item = row?.Posts?.[ev.colIndex];
    if (!row || !item) return;

    lastFocusedRowKey = ev.rowKey;
    lastFocusedCol = ev.colIndex;

    const isHistoryRow = Boolean(row.isHistory);
    const { onSelectItem: selectItem, onOpenDiscoverItem: openDiscoverItem } = propsRef.current;
    const posterImage = item.poster || item.background || item.image;

    if (isHistoryRow) {
      if (item.discoverSource && openDiscoverItem) {
        openDiscoverItem(item.discoverSource, {
          providerValue: item.providerValue,
          infoUrl: item.infoUrl,
          episodeKey: item.episodeKey,
          episodeLink: item.episode?.link,
          position: item.position,
          duration: item.duration,
          linkTitle: item.linkTitle,
        });
        return;
      }
      selectItem({
        link: item.infoUrl || item.link,
        provider: item.providerValue || item.provider,
        image: posterImage,
        title: item.title,
        resumeHint: {
          episodeLink: item.episode?.link,
          episodeKey: item.episodeKey,
          position: item.position,
          duration: item.duration,
          linkTitle: item.linkTitle,
        },
      });
    } else if (item.nuvioFallback && item.discoverSource && openDiscoverItem) {
      openDiscoverItem(item.discoverSource);
    } else {
      selectItem(item);
    }
  }, []);

  const handleBrowseItemLongPress = useCallback((ev: VegaBrowseItemEvent) => {
    const row = visibleRowsRef.current[ev.rowIndex];
    const item = row?.Posts?.[ev.colIndex];
    if (row?.isHistory && item) {
      setConfirmingRemoveAll(false);
      setItemToDelete(item);
    }
  }, []);

  const handleBrowseNeedMore = useCallback(
    (ev: VegaBrowseNeedMoreEvent) => {
      const row = visibleRowsRef.current[ev.rowIndex];
      if (row) loadMoreRow(row);
    },
    [loadMoreRow]
  );

  const handleBrowseFocusChange = useCallback((focused: boolean) => {
    if (focused && browseNodeRef.current) {
      registerRailLeftEdge('home', browseNodeRef.current);
    }
  }, []);

  const confirmDeleteFromHistory = () => {
    if (!itemToDelete) return;
    const identifier = itemToDelete.id || itemToDelete.infoUrl || itemToDelete.link;
    if (identifier) {
      removeItemFromHistory(identifier);
      ToastAndroid.show('Removed from Continue Watching', ToastAndroid.SHORT);
    }
    setItemToDelete(null);
    setConfirmingRemoveAll(false);
  };

  const confirmRemoveAllHistory = () => {
    watchHistory.forEach((histItem: any) => {
      const identifier = histItem.id || histItem.infoUrl || histItem.link;
      if (identifier) removeItemFromHistory(identifier);
    });
    ToastAndroid.show('Cleared Continue Watching', ToastAndroid.SHORT);
    setItemToDelete(null);
    setConfirmingRemoveAll(false);
  };

  if (!hasProviders) {
    return (
      <TVNoProviderFallback
        onInstallProviders={() => onNavigateRoute?.('addons')}
        onOpenSettings={() => onNavigateRoute?.('settings')}
      />
    );
  }

  if ((isLoading || (needsNuvioFallback && nuvio.isLoading)) && displayRows.length === 0) {
    return (
      <View style={styles.centerLoading}>
        <ActivityIndicator size="large" color="#8A5CF6" />
        <Text style={styles.loadingText}>
          Loading {provider?.displayTitle || provider?.name} catalog...
        </Text>
      </View>
    );
  }

  return (
    <View style={styles.container}>
      <View style={[styles.fixedHeroContainer, { width: SCREEN_WIDTH, height: SCREEN_HEIGHT }]}>
        <HeroHost ref={heroHostRef} />
      </View>

      <View style={styles.stageViewport}>
        <VegaBrowse
          ref={bindBrowseRef}
          rows={nativeBrowseRows}
          selectedRowKey={lastFocusedRowKey ?? undefined}
          selectedCol={lastFocusedCol}
          allowExitUp={false}
          hasTVPreferredFocus={!itemToDelete}
          onItemFocused={handleBrowseItemFocused}
          onItemPress={handleBrowseItemPress}
          onItemLongPress={handleBrowseItemLongPress}
          onNeedMore={handleBrowseNeedMore}
          onBrowseFocusChange={handleBrowseFocusChange}
          style={styles.slidingRowsContainer}
        />
      </View>

      <Modal
        visible={Boolean(itemToDelete)}
        transparent={true}
        animationType="fade"
        onRequestClose={() => {
          setItemToDelete(null);
          setConfirmingRemoveAll(false);
        }}
      >
        <View style={styles.modalOverlay}>
          <View style={styles.modalBox}>
            <MaterialCommunityIcons
              name={confirmingRemoveAll ? 'playlist-remove' : 'movie-remove-outline'}
              size={38}
              color="#EF4444"
            />
            <Text style={styles.modalTitle}>
              {confirmingRemoveAll ? 'Clear Continue Watching?' : 'Remove From History?'}
            </Text>
            {confirmingRemoveAll ? (
              <Text style={styles.modalDescription}>
                This will remove all {watchHistory.length} title
                {watchHistory.length === 1 ? '' : 's'} and their resume progress from your
                Continue Watching row.
              </Text>
            ) : (
              <>
                <Text numberOfLines={2} style={styles.modalSubtitle}>
                  {itemToDelete?.title}
                </Text>
                <Text style={styles.modalDescription}>
                  This will remove the title and its resume progress from your Continue Watching
                  row.
                </Text>
              </>
            )}

            <View style={styles.modalActions}>
              <TVFocusablePressable
                hasTVPreferredFocus={true}
                scaleFocused={1.04}
                focusedBorderColor="#8A5CF6"
                borderRadius={8}
                onPress={() => {
                  setItemToDelete(null);
                  setConfirmingRemoveAll(false);
                }}
                style={styles.cancelBtn}
              >
                {() => <Text style={styles.cancelBtnText}>Cancel</Text>}
              </TVFocusablePressable>

              {confirmingRemoveAll ? (
                <TVFocusablePressable
                  scaleFocused={1.04}
                  focusedBorderColor="#FFFFFF"
                  borderRadius={8}
                  onPress={confirmRemoveAllHistory}
                  style={styles.removeBtn}
                >
                  {() => <Text style={styles.removeBtnText}>Clear All</Text>}
                </TVFocusablePressable>
              ) : (
                <>
                  <TVFocusablePressable
                    scaleFocused={1.04}
                    focusedBorderColor="#8A5CF6"
                    borderRadius={8}
                    onPress={() => setConfirmingRemoveAll(true)}
                    style={styles.selectAllBtn}
                  >
                    {() => (
                      <View style={styles.selectAllBtnInner}>
                        <MaterialIcons name="select-all" size={16} color="#D1D5DB" />
                        <Text style={styles.selectAllBtnText}>Remove All</Text>
                      </View>
                    )}
                  </TVFocusablePressable>

                  <TVFocusablePressable
                    scaleFocused={1.04}
                    focusedBorderColor="#FFFFFF"
                    borderRadius={8}
                    onPress={confirmDeleteFromHistory}
                    style={styles.removeBtn}
                  >
                    {() => (
                      <View style={styles.selectAllBtnInner}>
                        <MaterialCommunityIcons
                          name="trash-can-outline"
                          size={16}
                          color="#FFFFFF"
                        />
                        <Text style={styles.removeBtnText}>Remove</Text>
                      </View>
                    )}
                  </TVFocusablePressable>
                </>
              )}
            </View>
          </View>
        </View>
      </Modal>
    </View>
  );
};

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#0A0A0E',
    overflow: 'hidden',
  },
  fixedHeroContainer: {
    position: 'absolute',
    top: 0,
    left: 0,
    zIndex: 0,
  },
  stageViewport: {
    position: 'absolute',
    top: 220,
    bottom: 0,
    left: 0,
    right: 0,
    overflow: 'hidden',
    zIndex: 2,
  },
  slidingRowsContainer: {
    flex: 1,
  },
  centerLoading: {
    flex: 1,
    justifyContent: 'center',
    alignItems: 'center',
    backgroundColor: '#0A0A0E',
  },
  loadingText: {
    color: '#9CA3AF',
    fontSize: 16,
    marginTop: 16,
  },
  modalOverlay: {
    flex: 1,
    backgroundColor: 'rgba(0, 0, 0, 0.8)',
    justifyContent: 'center',
    alignItems: 'center',
  },
  modalBox: {
    width: 440,
    backgroundColor: '#16161E',
    borderRadius: 14,
    padding: 22,
    alignItems: 'center',
    borderWidth: 1.5,
    borderColor: 'rgba(255, 255, 255, 0.1)',
  },
  modalTitle: {
    color: '#FFFFFF',
    fontSize: 18,
    fontWeight: '800',
    marginTop: 10,
    marginBottom: 4,
  },
  modalSubtitle: {
    color: '#D1D5DB',
    fontSize: 14,
    fontWeight: '600',
    textAlign: 'center',
    marginBottom: 6,
  },
  modalDescription: {
    color: '#9CA3AF',
    fontSize: 12,
    textAlign: 'center',
    lineHeight: 18,
    marginBottom: 20,
  },
  modalActions: {
    flexDirection: 'row',
    gap: 14,
    width: '100%',
    justifyContent: 'center',
  },
  cancelBtn: {
    backgroundColor: 'rgba(255, 255, 255, 0.1)',
    paddingVertical: 10,
    paddingHorizontal: 22,
    borderRadius: 8,
  },
  cancelBtnText: {
    color: '#D1D5DB',
    fontSize: 13,
    fontWeight: '600',
  },
  removeBtn: {
    backgroundColor: '#EF4444',
    paddingVertical: 10,
    paddingHorizontal: 22,
    borderRadius: 8,
  },
  removeBtnText: {
    color: '#FFFFFF',
    fontSize: 13,
    fontWeight: '700',
  },
  selectAllBtn: {
    backgroundColor: 'rgba(255, 255, 255, 0.1)',
    paddingVertical: 10,
    paddingHorizontal: 18,
    borderRadius: 8,
  },
  selectAllBtnInner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  selectAllBtnText: {
    color: '#D1D5DB',
    fontSize: 13,
    fontWeight: '600',
  },
});

export default TVHomeScreen;
