import React, { useState, useCallback, useRef, useEffect, useMemo } from 'react';
import {
  View,
  Text,
  StyleSheet,
  TextInput,
  ScrollView,
  Image,
  ActivityIndicator,
  findNodeHandle,
} from 'react-native';
import MaterialCommunityIcons from '@expo/vector-icons/MaterialCommunityIcons';
import LinearGradient from 'react-native-linear-gradient';
import { TVFocusablePressable } from '../components/tv/TVFocusablePressable';
import { registerRailLeftEdge } from '../lib/tv/registerRailLeftEdge';
import {
  VegaBrowse,
  VegaBrowseItemEvent,
  VegaBrowseRowPayload,
  focusVegaBrowse,
} from '../lib/native/VegaBrowse';
import { isHorizontalLiveItem } from '../lib/tv/cardLayout';
import { useTVEntryFocus } from '../lib/tv/useTVEntryFocus';
import useContentStore from '../lib/zustand/contentStore';
import { providerManager } from '../lib/services/ProviderManager';
import { extensionStorage } from '../lib/storage';
import { fetchIMDbSuggestions, type IMDbSuggestion } from '../lib/services/imdbSuggestions';
import { Post, Provider } from '../lib/providers/types';

interface SearchResultGroup {
  provider: Provider;
  providerName: string;
  posts: Post[];
  isLoading: boolean;
  error?: string;
}

interface TVSearchProps {
  onSelectItem: (item: Post) => void;
  onRegisterBackHandler?: (handler: (() => boolean) | null) => void;
  onRegisterEntryHandleGetter?: (getter: (() => number | null) | null) => void;
  onRegisterReturnFocusTrigger?: (trigger: (() => void) | null) => void;
  resetFocusOnMount?: boolean;
}

const getProviderDisplayName = (p: Provider | any): string => {
  return p?.display_name || p?.displayTitle || p?.name || p?.value || 'Provider';
};

// Module-level so it survives this screen unmounting when the user leaves
// the Search tab and comes back -- same pattern as TVHomeScreen's
// `lastFocusedKey`.
let lastFocusedSearchKey: string | null = null;
let lastSearchBrowseRowKey: string | null = null;
let lastSearchBrowseCol = 0;

const SUGGESTION_MIN_CHARS = 2;
const SUGGESTION_DEBOUNCE_MS = 250;
const MAX_SUGGESTIONS = 6;

interface SavedSearchState {
  query: string;
  results: SearchResultGroup[];
  activeTab: string;
  activeHero: {
    title: string;
    backdropUrl?: string;
    overview?: string;
    sourceName?: string;
  } | null;
}
let savedSearchState: SavedSearchState | null = null;

export default function TVSearch({
  onSelectItem,
  onRegisterBackHandler,
  onRegisterEntryHandleGetter,
  onRegisterReturnFocusTrigger,
  resetFocusOnMount,
}: TVSearchProps) {
  const browseHostRef = useRef<View | null>(null);
  const searchInputRef = useRef<TextInput | null>(null);
  const tabAllNodeRef = useRef<unknown>(null);

  const registerReturnTrigger = useCallback(
    (trigger: (() => void) | null) => {
      if (!trigger) {
        onRegisterReturnFocusTrigger?.(null);
        return;
      }
      onRegisterReturnFocusTrigger?.(() => {
        if (lastFocusedSearchKey === 'search-bar') {
          searchInputRef.current?.focus();
          return;
        }
        if (lastFocusedSearchKey === 'browse' && browseHostRef.current) {
          focusVegaBrowse(browseHostRef.current);
          return;
        }
        trigger();
      });
    },
    [onRegisterReturnFocusTrigger]
  );

  const registerEntryGetter = useCallback(
    (getter: (() => number | null) | null) => {
      if (!getter) {
        onRegisterEntryHandleGetter?.(null);
        return;
      }
      onRegisterEntryHandleGetter?.(() => {
        if (lastFocusedSearchKey === 'browse' && browseHostRef.current) {
          return findNodeHandle(browseHostRef.current);
        }
        return getter();
      });
    },
    [onRegisterEntryHandleGetter]
  );

  const { setItemRef, keyFor } = useTVEntryFocus(
    () => lastFocusedSearchKey,
    registerEntryGetter,
    registerReturnTrigger,
    resetFocusOnMount,
    () => {
      lastFocusedSearchKey = null;
      lastSearchBrowseRowKey = null;
      lastSearchBrowseCol = 0;
    }
  );

  const initialFocusKeyRef = useRef<string | null>(lastFocusedSearchKey);
  const preferFocus = (key: string) =>
    initialFocusKeyRef.current === key || keyFor(key) !== key;

  // Fresh visit (or a real rail round-trip): put focus on the search box.
  // Coming back from a details screen restores the poster/tab instead.
  useEffect(() => {
    const last = initialFocusKeyRef.current;
    if (last && last !== 'search-bar') return;
    const focusInput = () => searchInputRef.current?.focus();
    const raf = requestAnimationFrame(focusInput);
    const retry = setTimeout(() => {
      if (!searchInputRef.current?.isFocused()) focusInput();
    }, 200);
    return () => {
      cancelAnimationFrame(raf);
      clearTimeout(retry);
    };
  }, []);

  const [query, setQuery] = useState(savedSearchState?.query ?? '');
  const [isSearching, setIsSearching] = useState(false);
  const [results, setResults] = useState<SearchResultGroup[]>(savedSearchState?.results ?? []);
  const [activeTab, setActiveTab] = useState<string>(savedSearchState?.activeTab ?? 'all');
  const [activeHero, setActiveHero] = useState<{
    title: string;
    backdropUrl?: string;
    overview?: string;
    sourceName?: string;
  } | null>(savedSearchState?.activeHero ?? null);

  useEffect(() => {
    savedSearchState = { query, results, activeTab, activeHero };
  }, [query, results, activeTab, activeHero]);

  const storeProviders = useContentStore((state) => state.installedProviders);
  const setInstalledProviders = useContentStore((state) => state.setInstalledProviders);
  const [activeProviders, setActiveProviders] = useState<Provider[]>([]);
  const abortControllerRef = useRef<AbortController | null>(null);
  const [inputFocused, setInputFocused] = useState(false);
  const [tabAllHandle, setTabAllHandle] = useState<number | null>(null);
  const [searchInputHandle, setSearchInputHandle] = useState<number | null>(null);

  // ---- Inline IMDb suggestions ----
  const [suggestions, setSuggestions] = useState<IMDbSuggestion[]>([]);
  const suppressSuggestionsRef = useRef<boolean>(Boolean(savedSearchState?.query));

  useEffect(() => {
    let cancelled = false;
    const timer = setTimeout(async () => {
      const clean = query.trim();
      if (clean.length >= SUGGESTION_MIN_CHARS && !suppressSuggestionsRef.current) {
        const found = await fetchIMDbSuggestions(clean);
        if (!cancelled && !suppressSuggestionsRef.current) {
          setSuggestions(found.slice(0, MAX_SUGGESTIONS));
        }
      } else {
        setSuggestions([]);
      }
    }, SUGGESTION_DEBOUNCE_MS);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [query]);

  const handleChangeText = useCallback((text: string) => {
    suppressSuggestionsRef.current = false;
    setQuery(text);
  }, []);

  const setSearchInputRef = useCallback(
    (el: TextInput | null) => {
      searchInputRef.current = el;
      setItemRef('search-bar', el);
      const tag = el ? findNodeHandle(el) : null;
      if (tag != null) setSearchInputHandle(tag);
      if (el) registerRailLeftEdge('search', el);
    },
    [setItemRef]
  );

  // No local back-stack on this screen — Back is handled centrally by
  // App.tsx, which moves focus to the Search button on the rail.
  useEffect(() => {
    onRegisterBackHandler?.(() => false);
    return () => onRegisterBackHandler?.(null);
  }, [onRegisterBackHandler]);

  const getPersistedProviders = useCallback((): Provider[] => {
    try {
      const raw = extensionStorage.getString('installedProviders');
      if (raw) {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed) && parsed.length > 0) {
          return parsed;
        }
      }
    } catch (e) {
      console.warn('[Search] Failed to read installedProviders from MMKV:', e);
    }
    return [];
  }, []);

  useEffect(() => {
    let list = storeProviders || [];
    if (!list || list.length === 0) {
      const persisted = getPersistedProviders();
      if (persisted.length > 0) {
        list = persisted;
        setInstalledProviders(persisted);
      }
    }
    setActiveProviders(list);
  }, [storeProviders, getPersistedProviders, setInstalledProviders]);

  const normalizePosts = (data: any, providerValue: string, providerName: string): Post[] => {
    let rawList: any[] = [];
    if (Array.isArray(data)) {
      rawList = data;
    } else if (data && Array.isArray(data.posts)) {
      rawList = data.posts;
    } else if (data && Array.isArray(data.data)) {
      rawList = data.data;
    } else if (data && Array.isArray(data.results)) {
      rawList = data.results;
    }

    return rawList
      .filter((item) => Boolean(item && (item.title || item.name)))
      .map((item) => ({
        ...item,
        title: item.title || item.name || 'Untitled',
        image: item.image || item.poster || item.banner || '',
        link: item.link || item.url || '',
        provider: item.provider || providerValue,
        providerName,
      }));
  };

  const executeMultiProviderSearch = useCallback(
    async (searchQuery: string) => {
      const trimmed = searchQuery.trim();
      if (!trimmed) {
        setResults([]);
        setActiveHero(null);
        return;
      }

      let currentList = activeProviders;
      if (!currentList || currentList.length === 0) {
        currentList = getPersistedProviders();
      }

      if (!currentList || currentList.length === 0) {
        setResults([]);
        return;
      }

      if (abortControllerRef.current) {
        abortControllerRef.current.abort();
      }
      abortControllerRef.current = new AbortController();

      lastSearchBrowseRowKey = null;
      lastSearchBrowseCol = 0;
      setActiveTab('all');
      setIsSearching(true);

      const initialGroups: SearchResultGroup[] = currentList.map((p) => ({
        provider: p,
        providerName: getProviderDisplayName(p),
        posts: [],
        isLoading: true,
      }));
      setResults(initialGroups);

      await Promise.allSettled(
        currentList.map(async (p, index) => {
          const pName = getProviderDisplayName(p);
          try {
            let data: any = null;

            if (typeof (providerManager as any).getSearchPosts === 'function') {
              data = await (providerManager as any).getSearchPosts({
                searchQuery: trimmed,
                page: 1,
                providerValue: p.value,
                signal: abortControllerRef.current?.signal,
              });
            } else if (typeof (providerManager as any).search === 'function') {
              data = await (providerManager as any).search(p.value, trimmed, 1);
            }

            const cleanPosts = normalizePosts(data, p.value, pName);

            setResults((prev) => {
              const next = [...prev];
              if (next[index]) {
                next[index] = {
                  ...next[index],
                  posts: cleanPosts,
                  isLoading: false,
                };
              }
              return next;
            });
          } catch (err: any) {
            setResults((prev) => {
              const next = [...prev];
              if (next[index]) {
                next[index] = {
                  ...next[index],
                  posts: [],
                  isLoading: false,
                  error: err?.message || 'Search failed',
                };
              }
              return next;
            });
          }
        })
      );

      setIsSearching(false);
    },
    [activeProviders, getPersistedProviders]
  );

  const submitSearch = useCallback(
    (text: string) => {
      suppressSuggestionsRef.current = true;
      setSuggestions([]);
      executeMultiProviderSearch(text);
    },
    [executeMultiProviderSearch]
  );

  const handlePickSuggestion = useCallback(
    (title: string) => {
      setQuery(title);
      submitSearch(title);
    },
    [submitSearch]
  );

  const handleClear = useCallback(() => {
    suppressSuggestionsRef.current = false;
    lastSearchBrowseRowKey = null;
    lastSearchBrowseCol = 0;
    setQuery('');
    setSuggestions([]);
    setResults([]);
    setActiveHero(null);
    searchInputRef.current?.focus();
  }, []);

  useEffect(() => {
    if (!activeHero && results.length > 0) {
      for (const group of results) {
        if (group.posts && group.posts.length > 0) {
          const first: any = group.posts[0];
          setActiveHero({
            title: first.title,
            backdropUrl: first.image,
            overview: first.extra || 'Select to browse stream links and episodes.',
            sourceName: group.providerName,
          });
          break;
        }
      }
    }
  }, [results, activeHero]);

  const allPosts = useMemo(() => results.flatMap((r) => r.posts), [results]);
  const displayResults = useMemo(
    () =>
      (activeTab === 'all'
        ? results
        : results.filter((r) => r.provider.value === activeTab)
      ).filter((group) => group.isLoading || group.posts.length > 0),
    [results, activeTab]
  );

  const displayResultsRef = useRef(displayResults);
  displayResultsRef.current = displayResults;

  const nativeBrowseRows: VegaBrowseRowPayload[] = useMemo(
    () =>
      displayResults.map((group) => ({
        key: group.provider.value,
        title: group.providerName,
        sourceLabel:
          group.posts.length > 0 ? `${group.posts.length} results` : undefined,
        loading: group.isLoading && group.posts.length === 0,
        items: group.posts.map((item: any, pIndex: number) => {
          const isLive = isHorizontalLiveItem(item, {
            providerValue: group.provider.value,
          });
          return {
            id: `${group.provider.value}::${item.link || item.id || pIndex}`,
            title: String(item.title || ''),
            poster: String(item.image || item.poster || item.banner || ''),
            cardType: isLive ? ('live' as const) : ('poster' as const),
            badge: isLive ? String(item.tag || '') : '',
          };
        }),
      })),
    [displayResults]
  );

  const bindBrowseRef = useCallback((el: View | null) => {
    browseHostRef.current = el;
    if (el && lastFocusedSearchKey === 'browse') {
      registerRailLeftEdge('search', el);
    }
  }, []);

  const handleBrowseItemFocused = useCallback((ev: VegaBrowseItemEvent) => {
    const group = displayResultsRef.current[ev.rowIndex];
    const item: any = group?.posts?.[ev.colIndex];
    if (!group || !item) return;

    lastFocusedSearchKey = 'browse';
    lastSearchBrowseRowKey = ev.rowKey;
    lastSearchBrowseCol = ev.colIndex;
    setActiveHero({
      title: item.title,
      backdropUrl: item.image,
      overview: item.extra || 'Select to browse stream links and episodes.',
      sourceName: group.providerName,
    });
  }, []);

  const handleBrowseItemPress = useCallback(
    (ev: VegaBrowseItemEvent) => {
      const group = displayResultsRef.current[ev.rowIndex];
      const item: any = group?.posts?.[ev.colIndex];
      if (!group || !item) return;

      lastFocusedSearchKey = 'browse';
      lastSearchBrowseRowKey = ev.rowKey;
      lastSearchBrowseCol = ev.colIndex;
      onSelectItem(item);
    },
    [onSelectItem]
  );

  const handleBrowseFocusChange = useCallback((focused: boolean) => {
    if (focused && browseHostRef.current) {
      lastFocusedSearchKey = 'browse';
      registerRailLeftEdge('search', browseHostRef.current);
    }
  }, []);

  return (
    <View style={styles.container}>
      {activeHero?.backdropUrl && (
        <View style={styles.heroBackgroundContainer} pointerEvents="none">
          <Image
            source={{ uri: activeHero.backdropUrl }}
            style={styles.heroBackgroundImage}
            resizeMode="cover"
          />
          <LinearGradient
            colors={['rgba(10, 10, 14, 0.3)', 'rgba(10, 10, 14, 0.85)', '#0A0A0E']}
            locations={[0, 0.6, 1]}
            style={StyleSheet.absoluteFill}
          />
          <LinearGradient
            colors={['#0A0A0E', 'rgba(10, 10, 14, 0.75)', 'transparent']}
            start={{ x: 0, y: 0 }}
            end={{ x: 0.8, y: 0 }}
            style={StyleSheet.absoluteFill}
          />
        </View>
      )}

      <View style={styles.topSection}>
        <View style={styles.heroMetaWrapper}>
          <View style={styles.heroHeaderRow}>
            <Text numberOfLines={1} style={styles.heroTitle}>
              {activeHero?.title || 'Universal Search'}
            </Text>
            {activeHero?.sourceName ? (
              <View style={styles.sourceBadge}>
                <MaterialCommunityIcons name="server-network" size={12} color="#FFFFFF" />
                <Text style={styles.sourceBadgeText}>{activeHero.sourceName}</Text>
              </View>
            ) : null}
          </View>
          <Text numberOfLines={2} style={styles.heroOverview}>
            {activeHero?.overview ||
              `Simultaneously query across all ${activeProviders.length} active addon providers.`}
          </Text>
        </View>

        <View style={styles.header}>
          <View style={[styles.searchBarWrapper, inputFocused && styles.searchBarWrapperFocused]}>
            <MaterialCommunityIcons name="magnify" size={24} color="#8A5CF6" />
            <TextInput
              ref={setSearchInputRef}
              value={query}
              onChangeText={handleChangeText}
              onSubmitEditing={() => submitSearch(query)}
              onFocus={() => {
                lastFocusedSearchKey = 'search-bar';
                setInputFocused(true);
                if (searchInputRef.current) {
                  registerRailLeftEdge('search', searchInputRef.current);
                }
              }}
              onBlur={() => setInputFocused(false)}
              placeholder="Search movies, TV shows, anime across all addons..."
              placeholderTextColor="#6B7280"
              style={styles.input}
              returnKeyType="search"
              autoCapitalize="none"
              autoCorrect={false}
            />
            {query.length > 0 ? (
              <TVFocusablePressable
                scaleFocused={1.1}
                focusedBorderColor="#8A5CF6"
                borderRadius={8}
                onPress={handleClear}
                style={styles.clearBtn}
              >
                {() => <MaterialCommunityIcons name="close" size={20} color="#9CA3AF" />}
              </TVFocusablePressable>
            ) : (
              <View style={styles.clearBtnSpacer} />
            )}
          </View>

          <TVFocusablePressable
            key={keyFor('search-submit')}
            ref={(el) => setItemRef('search-submit', el)}
            hasTVPreferredFocus={preferFocus('search-submit')}
            onFocus={() => {
              lastFocusedSearchKey = 'search-submit';
            }}
            scaleFocused={1.05}
            focusedBorderColor="#FFFFFF"
            borderRadius={12}
            onPress={() => submitSearch(query)}
            style={styles.searchSubmitBtn}
          >
            {() => (
              <View style={styles.searchBtnContent}>
                {isSearching ? (
                  <ActivityIndicator size="small" color="#FFFFFF" />
                ) : (
                  <>
                    <MaterialCommunityIcons name="cloud-search" size={20} color="#FFFFFF" />
                    <Text style={styles.searchBtnText}>Search</Text>
                  </>
                )}
              </View>
            )}
          </TVFocusablePressable>
        </View>

        {suggestions.length > 0 && (
          <View style={styles.suggestionsPanel}>
            {suggestions.map((sug, idx) => (
              <TVFocusablePressable
                key={`suggest-${idx}-${sug.title}`}
                scaleFocused={1.02}
                focusedBorderColor="#8A5CF6"
                borderRadius={10}
                onPress={() => handlePickSuggestion(sug.title)}
                style={styles.suggestionRow}
              >
                {({ focused }) => (
                  <View style={styles.suggestionInner}>
                    <MaterialCommunityIcons
                      name={sug.type === 'tv' ? 'television' : 'movie-open'}
                      size={20}
                      color={focused ? '#FFFFFF' : '#8A5CF6'}
                    />
                    <Text
                      numberOfLines={1}
                      style={[styles.suggestionTitle, focused && styles.suggestionTitleFocused]}
                    >
                      {sug.title}
                    </Text>
                    <Text style={styles.suggestionMeta}>
                      {sug.type === 'tv' ? 'TV Show' : 'Movie'}
                      {sug.year ? ` • ${sug.year}` : ''}
                    </Text>
                    <MaterialCommunityIcons name="arrow-top-right" size={18} color="#6B7280" />
                  </View>
                )}
              </TVFocusablePressable>
            ))}
          </View>
        )}

        {results.length > 0 && (
          <View style={styles.tabBar}>
            <ScrollView
              horizontal
              showsHorizontalScrollIndicator={false}
              contentContainerStyle={styles.tabScroll}
            >
              <TVFocusablePressable
                key={keyFor('tab-all')}
                ref={(el) => {
                  setItemRef('tab-all', el);
                  tabAllNodeRef.current = el;
                  const tag = el ? findNodeHandle(el) : null;
                  if (tag != null) setTabAllHandle(tag);
                  if (el && lastFocusedSearchKey === 'tab-all') {
                    registerRailLeftEdge('search', el);
                  }
                }}
                hasTVPreferredFocus={preferFocus('tab-all')}
                onFocus={() => {
                  lastFocusedSearchKey = 'tab-all';
                  if (tabAllNodeRef.current) {
                    registerRailLeftEdge('search', tabAllNodeRef.current);
                  }
                }}
                scaleFocused={1.06}
                focusedBorderColor="#8A5CF6"
                borderRadius={20}
                onPress={() => {
                  lastSearchBrowseRowKey = null;
                  lastSearchBrowseCol = 0;
                  setActiveTab('all');
                }}
                style={[styles.tabItem, activeTab === 'all' && styles.tabItemActive]}
              >
                {() => (
                  <Text style={[styles.tabText, activeTab === 'all' && styles.tabTextActive]}>
                    All Addons ({allPosts.length})
                  </Text>
                )}
              </TVFocusablePressable>

              {results.map((group) => {
                const tabKey = `tab-${group.provider.value}`;
                return (
                  <TVFocusablePressable
                    key={keyFor(tabKey)}
                    ref={(el) => setItemRef(tabKey, el)}
                    hasTVPreferredFocus={preferFocus(tabKey)}
                    onFocus={() => (lastFocusedSearchKey = tabKey)}
                    scaleFocused={1.06}
                    focusedBorderColor="#8A5CF6"
                    borderRadius={20}
                    onPress={() => {
                      lastSearchBrowseRowKey = group.provider.value;
                      lastSearchBrowseCol = 0;
                      setActiveTab(group.provider.value);
                    }}
                    style={[
                      styles.tabItem,
                      activeTab === group.provider.value && styles.tabItemActive,
                    ]}
                  >
                    {() => (
                      <View style={styles.tabContentRow}>
                        <Text
                          style={[
                            styles.tabText,
                            activeTab === group.provider.value && styles.tabTextActive,
                          ]}
                        >
                          {group.providerName}
                        </Text>
                        <View style={styles.tabBadge}>
                          <Text style={styles.tabBadgeText}>{group.posts.length}</Text>
                        </View>
                      </View>
                    )}
                  </TVFocusablePressable>
                );
              })}
            </ScrollView>
          </View>
        )}
      </View>

      <View style={styles.resultsViewport}>
        {activeProviders.length === 0 ? (
          <View style={styles.emptyContainer}>
            <MaterialCommunityIcons name="puzzle-outline" size={64} color="#4B5563" />
            <Text style={styles.emptyTitle}>No Addons Installed</Text>
            <Text style={styles.emptySubtitle}>
              Go to the Addons menu and install providers to activate universal search.
            </Text>
          </View>
        ) : results.length === 0 && !isSearching ? (
          <View style={styles.emptyContainer}>
            <MaterialCommunityIcons name="movie-search-outline" size={64} color="#4B5563" />
            <Text style={styles.emptyTitle}>Universal Search</Text>
            <Text style={styles.emptySubtitle}>
              Type your query above to search across all {activeProviders.length} active addon scrapers.
            </Text>
          </View>
        ) : nativeBrowseRows.length === 0 ? (
          <View style={styles.emptyContainer}>
            <MaterialCommunityIcons name="movie-off-outline" size={64} color="#4B5563" />
            <Text style={styles.emptyTitle}>No Results Found</Text>
            <Text style={styles.emptySubtitle}>
              Try a different title or check your installed providers.
            </Text>
          </View>
        ) : (
          <VegaBrowse
            ref={bindBrowseRef}
            rows={nativeBrowseRows}
            selectedRowKey={lastSearchBrowseRowKey ?? undefined}
            selectedCol={lastSearchBrowseCol}
            allowExitUp={true}
            nextFocusUpTag={tabAllHandle ?? searchInputHandle ?? undefined}
            hasTVPreferredFocus={initialFocusKeyRef.current === 'browse'}
            onItemFocused={handleBrowseItemFocused}
            onItemPress={handleBrowseItemPress}
            onBrowseFocusChange={handleBrowseFocusChange}
            style={styles.browseGrid}
          />
        )}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#0A0A0E',
  },
  heroBackgroundContainer: {
    position: 'absolute',
    top: 0,
    right: 0,
    width: '75%',
    height: 380,
    overflow: 'hidden',
  },
  heroBackgroundImage: {
    width: '100%',
    height: '100%',
  },
  topSection: {
    paddingLeft: 20,
    paddingRight: 48,
    paddingTop: 28,
  },
  heroMetaWrapper: {
    maxWidth: 680,
    marginBottom: 16,
  },
  heroHeaderRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    marginBottom: 6,
  },
  heroTitle: {
    color: '#FFFFFF',
    fontSize: 30,
    fontWeight: '800',
    letterSpacing: 0.4,
    textShadowColor: 'rgba(0,0,0,0.9)',
    textShadowOffset: { width: 0, height: 2 },
    textShadowRadius: 6,
  },
  sourceBadge: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 5,
    backgroundColor: '#8A5CF6',
    paddingHorizontal: 8,
    paddingVertical: 3,
    borderRadius: 6,
  },
  sourceBadgeText: {
    color: '#FFFFFF',
    fontSize: 11,
    fontWeight: '700',
  },
  heroOverview: {
    color: '#9CA3AF',
    fontSize: 14,
    lineHeight: 20,
    textShadowColor: 'rgba(0,0,0,0.8)',
    textShadowOffset: { width: 0, height: 1 },
    textShadowRadius: 4,
  },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 16,
    marginBottom: 16,
    maxWidth: 820,
  },
  searchBarWrapper: {
    flex: 1,
    flexDirection: 'row',
    alignItems: 'center',
    paddingHorizontal: 16,
    backgroundColor: '#16161E',
    borderRadius: 14,
    borderWidth: 2,
    borderColor: 'rgba(255, 255, 255, 0.08)',
  },
  searchBarWrapperFocused: {
    borderColor: '#8A5CF6',
  },
  input: {
    flex: 1,
    color: '#FFFFFF',
    fontSize: 15,
    paddingVertical: 12,
    marginLeft: 12,
  },
  clearBtn: {
    padding: 6,
  },
  clearBtnSpacer: {
    width: 36,
    height: 36,
  },
  suggestionsPanel: {
    maxWidth: 820,
    marginTop: -6,
    marginBottom: 14,
    padding: 6,
    backgroundColor: '#16161E',
    borderRadius: 14,
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.08)',
  },
  suggestionRow: {
    backgroundColor: 'transparent',
  },
  suggestionInner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingHorizontal: 12,
    paddingVertical: 10,
  },
  suggestionTitle: {
    flex: 1,
    color: '#D1D5DB',
    fontSize: 15,
    fontWeight: '600',
  },
  suggestionTitleFocused: {
    color: '#FFFFFF',
  },
  suggestionMeta: {
    color: '#6B7280',
    fontSize: 12,
    fontWeight: '600',
  },
  searchSubmitBtn: {
    backgroundColor: '#8A5CF6',
    paddingVertical: 12,
    paddingHorizontal: 22,
  },
  searchBtnContent: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  searchBtnText: {
    color: '#FFFFFF',
    fontSize: 15,
    fontWeight: '700',
  },
  tabBar: {
    marginBottom: 8,
  },
  tabScroll: {
    gap: 10,
    paddingVertical: 4,
  },
  tabItem: {
    backgroundColor: '#16161E',
    paddingHorizontal: 16,
    paddingVertical: 8,
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.08)',
  },
  tabItemActive: {
    backgroundColor: '#8A5CF6',
    borderColor: '#8A5CF6',
  },
  tabText: {
    color: '#9CA3AF',
    fontSize: 13,
    fontWeight: '600',
  },
  tabTextActive: {
    color: '#FFFFFF',
    fontWeight: '700',
  },
  tabContentRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  tabBadge: {
    backgroundColor: 'rgba(255, 255, 255, 0.15)',
    paddingHorizontal: 6,
    paddingVertical: 1,
    borderRadius: 10,
  },
  tabBadgeText: {
    color: '#FFFFFF',
    fontSize: 11,
    fontWeight: '700',
  },
  resultsViewport: {
    flex: 1,
  },
  browseGrid: {
    flex: 1,
  },
  emptyContainer: {
    flex: 1,
    justifyContent: 'center',
    alignItems: 'center',
    paddingBottom: 60,
  },
  emptyTitle: {
    color: '#FFFFFF',
    fontSize: 20,
    fontWeight: '700',
    marginTop: 16,
  },
  emptySubtitle: {
    color: '#9CA3AF',
    fontSize: 14,
    marginTop: 6,
    textAlign: 'center',
    maxWidth: 440,
    lineHeight: 20,
  },
});
