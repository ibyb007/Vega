import {ToastAndroid} from 'react-native';
import axios from 'axios';
import {headers as commonHeaders} from '../providers/headers';
import {Catalog, EpisodeLink, Info, Post, Stream, SettingsField} from '../providers/types';
import {extensionManager} from './ExtensionManager';
import {extensionStorage} from '../storage/extensionStorage';
import {providerKvStorage} from '../storage/StorageService';
import {MAX_STATE_BYTES} from '../sandbox/protocol';
import {sandboxBridge, setSandboxStateHandler} from '../sandbox/sandboxBridge';
import {
  getStremioCatalog,
  getStremioEpisodes,
  getStremioMeta,
  getStremioPosts,
  getStremioSettingsSchema,
  getStremioStreams,
  isStremioProvider,
  searchStremio,
} from './stremioAddon';

const getErrorMessage = (error: unknown, fallback: string): string => {
  if (error instanceof Error && error.message) {
    return error.message;
  }
  if (typeof error === 'string' && error) {
    return error;
  }
  try {
    const serialized = JSON.stringify(error);
    return serialized || fallback;
  } catch {
    return fallback;
  }
};


// LiveTG TV: the sports group should be the first row on the home screen.
// "Live Sports" wins over any other group with "sport" in its name; the rest
// keep their original order (Array.prototype.sort is stable on Hermes/V8).
const sportsRank = (item: Catalog): number => {
  const title = item.title || '';
  if (/live\s*sports?/i.test(title)) {
    return 0;
  }
  return /sports?/i.test(title) ? 1 : 2;
};

const prioritizeSportsRow = (catalogs: Catalog[]): Catalog[] =>
  catalogs
    .map((item, index) => ({item, index}))
    .sort((a, b) => sportsRank(a.item) - sportsRank(b.item) || a.index - b.index)
    .map(({item}) => item);

export class ProviderManager {
  private readonly providerState = new Map<string, Record<string, unknown>>();
  private readonly settingsSchemaCache = new Map<string, SettingsField[]>();

  constructor() {
    setSandboxStateHandler((providerValue, state) => {
      try {
        this.saveProviderState(providerValue, state);
      } catch (error) {
        console.warn('Discarding provider state:', error);
      }
    });
  }

  clearProviderState(providerValue: string): void {
    this.providerState.delete(providerValue);
    for (const key of Array.from(this.settingsSchemaCache.keys())) {
      if (key.endsWith(`:${providerValue}`)) {
        this.settingsSchemaCache.delete(key);
        this.settingsActionModules.delete(key);
      }
    }
  }

  private getProviderState(providerValue: string): Record<string, unknown> {
    const current = this.providerState.get(providerValue);
    if (!current) {
      return {};
    }
    try {
      return JSON.parse(JSON.stringify(current));
    } catch {
      return {};
    }
  }

  private saveProviderState(providerValue: string, value: unknown): void {
    if (!value || typeof value !== 'object' || Array.isArray(value)) {
      throw new Error('Provider state must be an object');
    }
    const serialized = JSON.stringify(value);
    if (serialized === undefined || serialized.length > MAX_STATE_BYTES) {
      throw new Error('Provider state exceeds the 256 KB limit');
    }
    this.providerState.set(
      providerValue,
      JSON.parse(serialized) as Record<string, unknown>,
    );
  }

  private getModule(
    providerValue: string,
    key: 'catalog' | 'posts' | 'meta' | 'stream' | 'episodes' | 'settings',
  ): string | undefined {
    return extensionManager.getProviderModules(providerValue)?.modules[key];
  }

  private executeModule<T>(
    moduleCode: string,
    providerValue: string,
    exportName?: string,
    args: Record<string, unknown> = {},
    signal?: AbortSignal,
  ): Promise<T> {
    return sandboxBridge.invoke<T>({
      moduleCode,
      providerValue,
      exportName,
      // commonHeaders is passed per invoke because it is platform dependent and
      // the sandbox realm cannot read Platform itself.
      args: {...args, commonHeaders},
      state: this.getProviderState(providerValue),
      signal,
    });
  }

  private requireArray<T>(
    value: unknown,
    providerValue: string,
    operation: string,
  ): T[] {
    if (!Array.isArray(value)) {
      const actualType = value === null ? 'null' : typeof value;
      throw new Error(
        `Provider ${providerValue} ${operation} returned ${actualType}, expected an array`,
      );
    }
    return value as T[];
  }

  /**
   * Reads `catalog` / `genres` from a catalog module. Most providers export
   * plain arrays, but dynamic providers (e.g. LiveTG TV, whose groups come from
   * a remote playlist) export `async (params) => Catalog[]`. Functions cannot
   * cross the sandbox bridge, so a tiny export is appended to the module that
   * resolves either shape inside the sandbox and returns serializable data.
   */
  private async loadCatalogExport(
    catalogModule: string,
    providerValue: string,
    which: 'catalog' | 'genres',
  ): Promise<unknown> {
    const wrapped =
      `${catalogModule}\n;module.exports.__vegaCatalogExport = async function (args) {` +
      ` var value = module.exports[args.__which];` +
      ` return typeof value === 'function' ? await value(args) : value; };`;
    return this.executeModule<unknown>(
      wrapped,
      providerValue,
      '__vegaCatalogExport',
      {__which: which, providerValue},
    );
  }
  getCatalog = async ({
    providerValue,
  }: {
    providerValue: string;
  }): Promise<Catalog[]> => {
    if (isStremioProvider(providerValue)) {
      return getStremioCatalog(providerValue);
    }
    const catalogModule = this.getModule(providerValue, 'catalog');
    if (!catalogModule) {
      return [];
    }
    try {
      const catalog = await this.loadCatalogExport(
        catalogModule,
        providerValue,
        'catalog',
      );
      const list = this.requireArray<Catalog>(
        catalog ?? [],
        providerValue,
        'catalog',
      );
      return providerValue === 'liveTgTv' ? prioritizeSportsRow(list) : list;
    } catch (error) {
      console.error('Error loading catalog:', error);
      throw new Error(
        getErrorMessage(
          error,
          `Invalid catalog module for provider: ${providerValue}`,
        ),
      );
    }
  };
  getGenres = async ({
    providerValue,
  }: {
    providerValue: string;
  }): Promise<Catalog[]> => {
    if (isStremioProvider(providerValue)) {
      return [];
    }
    const catalogModule = this.getModule(providerValue, 'catalog');
    if (!catalogModule) {
      return [];
    }
    try {
      const genres = await this.loadCatalogExport(
        catalogModule,
        providerValue,
        'genres',
      );
      return this.requireArray<Catalog>(genres ?? [], providerValue, 'genres');
    } catch (error) {
      console.error('Error loading genres:', error);
      throw new Error(
        getErrorMessage(
          error,
          `Invalid catalog module for provider: ${providerValue}`,
        ),
      );
    }
  };
  getPosts = async ({
    filter,
    page,
    providerValue,
    signal,
  }: {
    filter: string;
    page: number;
    providerValue: string;
    signal: AbortSignal;
  }): Promise<Post[]> => {
    if (isStremioProvider(providerValue)) {
      return getStremioPosts({filter, page, providerValue, signal});
    }
    const getPostsModule = this.getModule(providerValue, 'posts');
    if (!getPostsModule) {
      throw new Error(`No posts module found for provider: ${providerValue}`);
    }
    try {
      const posts = await this.executeModule<Post[]>(
        getPostsModule,
        providerValue,
        'getPosts',
        {filter, page, providerValue},
        signal,
      );
      return this.requireArray<Post>(posts, providerValue, 'getPosts');
    } catch (error) {
      console.error('Error in posts function:', error);
      throw new Error(
        getErrorMessage(
          error,
          `Failed to get posts from provider: ${providerValue}`,
        ),
      );
    }
  };
  getSearchPosts = async ({
    searchQuery,
    page,
    providerValue,
    signal,
  }: {
    searchQuery: string;
    page: number;
    providerValue: string;
    signal: AbortSignal;
  }): Promise<Post[]> => {
    if (isStremioProvider(providerValue)) {
      return searchStremio({searchQuery, page, providerValue, signal});
    }
    const getPostsModule = this.getModule(providerValue, 'posts');
    if (!getPostsModule) {
      throw new Error(`No posts module found for provider: ${providerValue}`);
    }
    try {
      const posts = await this.executeModule<Post[]>(
        getPostsModule,
        providerValue,
        'getSearchPosts',
        {searchQuery, page, providerValue},
        signal,
      );
      return this.requireArray<Post>(posts, providerValue, 'getSearchPosts');
    } catch (error) {
      console.error('Error in search posts function:', error);
      throw new Error(
        getErrorMessage(
          error,
          `Failed to search posts from provider: ${providerValue}`,
        ),
      );
    }
  };
  getMetaData = async ({
    link,
    provider,
  }: {
    link: string;
    provider: string;
  }): Promise<Info> => {
    if (isStremioProvider(provider)) {
      return getStremioMeta({link, provider});
    }
    const getMetaDataModule = this.getModule(provider, 'meta');
    if (!getMetaDataModule) {
      throw new Error(`No meta data module found for provider: ${provider}`);
    }
    try {
      return await this.executeModule<Info>(
        getMetaDataModule,
        provider,
        'getMeta',
        {link, provider},
      );
    } catch (error) {
      console.error('Error in meta data function:', error);
      throw new Error(
        getErrorMessage(
          error,
          `Failed to get metadata from provider: ${provider}`,
        ),
      );
    }
  };
  getStream = async ({
    link,
    type,
    signal,
    providerValue,
    isDownload,
  }: {
    link: string;
    type: string;
    signal?: AbortSignal;
    providerValue: string;
    isDownload?: boolean;
  }): Promise<Stream[]> => {
    if (isStremioProvider(providerValue)) {
      return getStremioStreams({link, providerValue, signal});
    }
    const getStreamModule = this.getModule(providerValue, 'stream');
    if (!getStreamModule) {
      throw new Error(`No stream module found for provider: ${providerValue}`);
    }
    try {
      const streams = await this.executeModule<Stream[]>(
        getStreamModule,
        providerValue,
        'getStream',
        {link, type, isDownload: Boolean(isDownload)},
        signal,
      );
      return this.requireArray<Stream>(streams, providerValue, 'getStream');
    } catch (error) {
      console.error('Error in stream function:', error);
      throw new Error(
        getErrorMessage(
          error,
          `Failed to get stream from provider: ${providerValue}`,
        ),
      );
    }
  };
  getEpisodes = async ({
    url,
    providerValue,
  }: {
    url: string;
    providerValue: string;
  }): Promise<EpisodeLink[]> => {
    if (isStremioProvider(providerValue)) {
      return getStremioEpisodes({url, providerValue});
    }
    const getEpisodeLinksModule = this.getModule(providerValue, 'episodes');
    if (!getEpisodeLinksModule) {
      throw new Error(
        `No episode links module found for provider: ${providerValue}`,
      );
    }
    try {
      const episodes = await this.executeModule<EpisodeLink[]>(
        getEpisodeLinksModule,
        providerValue,
        'getEpisodes',
        {url},
      );
      return this.requireArray<EpisodeLink>(
        episodes,
        providerValue,
        'getEpisodes',
      );
    } catch (error) {
      console.error('Error in episodes function:', error);
      const errorMessage = getErrorMessage(
        error,
        `Failed to get episodes from provider: ${providerValue}`,
      );
      ToastAndroid.show(errorMessage, ToastAndroid.LONG);
      throw new Error(errorMessage);
    }
  };

  private readonly settingsActionModules = new Map<string, string>();

  /** Runs a provider settings `button` field (calls `onSettingsAction`). */
  runSettingsAction = async ({
    providerValue,
    sourceAuthor,
    key,
  }: {
    providerValue: string;
    sourceAuthor?: string;
    key: string;
  }): Promise<void> => {
    const schema = await this.getSettingsSchema({providerValue, sourceAuthor});
    if (!schema.some(field => field.type === 'button' && field.key === key)) {
      throw new Error('Unknown provider settings action');
    }
    const moduleCode = this.settingsActionModules.get(
      `${sourceAuthor || ''}:${providerValue}`,
    );
    if (!moduleCode) {
      throw new Error('Provider settings module is unavailable');
    }
    await this.executeModule(moduleCode, providerValue, 'onSettingsAction', {
      key,
    });
  };

  getCachedSettingsSchema = ({
    providerValue,
    sourceAuthor,
  }: {
    providerValue: string;
    sourceAuthor?: string;
  }): SettingsField[] | undefined => {
    return this.settingsSchemaCache.get(`${sourceAuthor || ''}:${providerValue}`);
  };

  getSettingsSchema = async ({
    providerValue,
    sourceAuthor,
  }: {
    providerValue: string;
    sourceAuthor?: string;
  }): Promise<SettingsField[]> => {
    const cacheKey = `${sourceAuthor || ''}:${providerValue}`;
    const cached = this.settingsSchemaCache.get(cacheKey);
    if (cached) {
      return cached;
    }

    if (isStremioProvider(providerValue)) {
      const schema = await getStremioSettingsSchema(providerValue);
      const hasPopulatedOptions = schema.some(
        field => field.type !== 'multiselect' || field.options.length > 0,
      );
      if (hasPopulatedOptions) {
        this.settingsSchemaCache.set(cacheKey, schema);
      }
      return schema;
    }

    let settingsModule =
      extensionManager.getProviderModules(providerValue, sourceAuthor)?.modules
        ?.settings;

    if (!settingsModule) {
      // Fallback: try on-demand fetch of settings.js
      const activeSource =
        extensionStorage
          .getProviderSources()
          .find(s => !sourceAuthor || s.author === sourceAuthor) ||
        extensionStorage.getProviderSource();
      if (activeSource?.url) {
        try {
          const url = `${activeSource.url}/dist/${providerValue}/settings.js`;
          const res = await axios.get(url, {timeout: 6000});
          if (res.data && typeof res.data === 'string') {
            settingsModule = res.data;
            const existing = extensionStorage.getProviderModules(
              providerValue,
              sourceAuthor,
            );
            if (existing) {
              extensionStorage.cacheProviderModules({
                ...existing,
                modules: {
                  ...existing.modules,
                  settings: settingsModule,
                },
              });
            }
          }
        } catch {
          // ignore download error
        }
      }
    }

    if (!settingsModule) {
      return [];
    }

    this.settingsActionModules.set(cacheKey, settingsModule);
    try {
      const raw = await this.executeModule<unknown>(
        settingsModule,
        providerValue,
        'getSettingsSchema',
      );
      const parsed = this.requireArray<SettingsField>(
        raw,
        providerValue,
        'getSettingsSchema',
      );
      if (parsed.length > 0) {
        this.settingsSchemaCache.set(cacheKey, parsed);
      }
      return parsed;
    } catch (error) {
      console.warn(`Provider ${providerValue} getSettingsSchema failed:`, error);
      return [];
    }
  };

  clearProviderStorage = async (providerValue: string): Promise<void> => {
    this.providerState.delete(providerValue);
    const allKeys = await providerKvStorage.getKeys();
    const prefix = `${providerValue}:`;
    for (const key of allKeys) {
      if (key.startsWith(prefix)) {
        providerKvStorage.delete(key);
      }
    }
  };
}

export const providerManager = new ProviderManager();
