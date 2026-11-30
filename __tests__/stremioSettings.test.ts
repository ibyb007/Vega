import {beforeEach, describe, expect, it, jest} from '@jest/globals';

const mockKvMap = new Map<string, string>();
let mockInstalledProviders: any[] = [];

jest.mock('../src/lib/storage/StorageService', () => ({
  providerKvStorage: {
    getString: (key: string) => mockKvMap.get(key),
    setString: (key: string, value: string) => mockKvMap.set(key, value),
    delete: (key: string) => mockKvMap.delete(key),
    contains: (key: string) => mockKvMap.has(key),
    getKeys: async () => Array.from(mockKvMap.keys()),
  },
}));

jest.mock('../src/lib/storage/extensionStorage', () => ({
  extensionStorage: {
    getInstalledProviders: () => mockInstalledProviders,
  },
}));

jest.mock('../src/lib/storage/StremioCatalogStorage', () => ({
  NUVIO_CATALOG_MANIFEST_URL: 'https://nuvio.example/manifest.json',
}));

import {
  getStremioCatalog,
  getStremioSettingsSchema,
  STREMIO_ADDON_CATALOG_KEY,
  STREMIO_HIDE_CATALOGS_KEY,
  STREMIO_NUVIO_CATALOG_KEY,
} from '../src/lib/services/stremioAddon';

const NUVIO_MANIFEST = {
  id: 'nuvio',
  name: 'Nuvio',
  resources: ['catalog', 'meta'],
  catalogs: [
    {type: 'movie', id: 'trending', name: 'Trending'},
    {type: 'series', id: 'popular', name: 'Popular'},
  ],
};

describe('Stremio addon catalog settings', () => {
  beforeEach(() => {
    mockKvMap.clear();
    mockInstalledProviders = [
      {
        value: 'stremio-withcat',
        display_name: 'CatalogAddon',
        source: {author: 'Stremio addon', url: 'https://withcat.example/manifest.json'},
      },
      {
        value: 'stremio-nocat',
        display_name: 'StreamsOnlyAddon',
        source: {author: 'Stremio addon', url: 'https://nocat.example/manifest.json'},
      },
    ];

    (globalThis as any).fetch = jest.fn(async (url: string) => {
      const manifests: Record<string, any> = {
        'https://nuvio.example/manifest.json': NUVIO_MANIFEST,
        'https://withcat.example/manifest.json': {
          id: 'withcat',
          name: 'CatalogAddon',
          resources: ['catalog', 'stream'],
          catalogs: [
            {type: 'movie', id: 'trending', name: 'Trending'},
            {type: 'series', id: 'hits', name: 'Top Hits'},
          ],
        },
        'https://nocat.example/manifest.json': {
          id: 'nocat',
          name: 'StreamsOnlyAddon',
          resources: ['stream'],
          catalogs: [],
        },
      };
      const body = manifests[url];
      if (!body) {
        return {ok: false, status: 404, json: async () => ({})};
      }
      return {ok: true, status: 200, json: async () => body};
    });
  });

  it('exposes Nuvio + Addon toggles (default true) and Hide catalogs when addon has catalogs', async () => {
    const schema = await getStremioSettingsSchema('stremio-withcat');
    expect(schema.map(f => f.key)).toEqual([
      STREMIO_NUVIO_CATALOG_KEY,
      STREMIO_ADDON_CATALOG_KEY,
      STREMIO_HIDE_CATALOGS_KEY,
    ]);
    expect((schema[0] as any).defaultValue).toBe(true);
    expect((schema[1] as any).defaultValue).toBe(true);
    expect((schema[2] as any).options).toEqual([
      {label: 'Nuvio · Trending - Movies', value: 'nuvio|movie|trending'},
      {label: 'Nuvio · Popular - Series', value: 'nuvio|series|popular'},
      {label: 'CatalogAddon · Trending - Movies', value: 'addon|movie|trending'},
      {label: 'CatalogAddon · Top Hits - Series', value: 'addon|series|hits'},
    ]);
  });

  it('omits Nuvio/Addon disable toggles when addon has no browsable catalogs', async () => {
    const schema = await getStremioSettingsSchema('stremio-nocat');
    expect(schema.map(f => f.key)).toEqual([STREMIO_HIDE_CATALOGS_KEY]);
    expect((schema[0] as any).options).toEqual([
      {label: 'Trending - Movies', value: 'nuvio|movie|trending'},
      {label: 'Popular - Series', value: 'nuvio|series|popular'},
    ]);
  });

  it('filters Nuvio, Addon, and hidden categories in getStremioCatalog', async () => {
    // Default: both on, nothing hidden
    let rows = await getStremioCatalog('stremio-withcat');
    expect(rows.map(r => r.filter)).toEqual([
      'nuvio|movie|trending',
      'nuvio|series|popular',
      'addon|movie|trending',
      'addon|series|hits',
    ]);

    // Turn off Nuvio catalog
    mockKvMap.set(`stremio-withcat:${STREMIO_NUVIO_CATALOG_KEY}`, 'false');
    rows = await getStremioCatalog('stremio-withcat');
    expect(rows.map(r => r.filter)).toEqual([
      'addon|movie|trending',
      'addon|series|hits',
    ]);

    // Hide a category while Nuvio is off
    mockKvMap.set(
      `stremio-withcat:${STREMIO_HIDE_CATALOGS_KEY}`,
      JSON.stringify(['addon|movie|trending']),
    );
    rows = await getStremioCatalog('stremio-withcat');
    expect(rows.map(r => r.filter)).toEqual(['addon|series|hits']);

    // Guard against both being disabled simultaneously
    mockKvMap.set(`stremio-withcat:${STREMIO_ADDON_CATALOG_KEY}`, 'false');
    rows = await getStremioCatalog('stremio-withcat');
    expect(rows.map(r => r.filter)).toEqual([
      'nuvio|movie|trending',
      'nuvio|series|popular',
    ]);
  });

  it('always keeps Nuvio active for stream-only Stremio addons while allowing category hiding', async () => {
    mockKvMap.set(`stremio-nocat:${STREMIO_NUVIO_CATALOG_KEY}`, 'false');
    mockKvMap.set(
      `stremio-nocat:${STREMIO_HIDE_CATALOGS_KEY}`,
      JSON.stringify(['nuvio|series|popular']),
    );
    const rows = await getStremioCatalog('stremio-nocat');
    expect(rows.map(r => r.filter)).toEqual(['nuvio|movie|trending']);
  });
});
