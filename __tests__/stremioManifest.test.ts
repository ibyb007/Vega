import {describe, expect, it} from '@jest/globals';
import {
  buildAddonEndpointUrl,
  buildCatalogPathWithExtras,
  catalogSupportsExtra,
  isSearchOnlyCatalog,
  normalizeAddonManifestUrl,
  resolveCatalogDefaultExtras,
  shouldShowCatalogOnHome,
} from '../src/lib/services/stremioManifest';

describe('stremioManifest (NuvioTV-aligned)', () => {
  it('normalizes stremio://, missing manifest.json, and query parameters', () => {
    expect(normalizeAddonManifestUrl('stremio://addon.example/cfg/manifest.json')).toBe(
      'https://addon.example/cfg/manifest.json',
    );
    expect(normalizeAddonManifestUrl('https://addon.example/cfg?token=abc')).toBe(
      'https://addon.example/cfg/manifest.json?token=abc',
    );
    expect(
      buildAddonEndpointUrl(
        'https://addon.example/cfg/manifest.json?token=abc',
        buildCatalogPathWithExtras('anime', 'top', {genre: 'Action'}, 20),
      ),
    ).toBe('https://addon.example/cfg/catalog/anime/top/genre=Action&skip=20.json?token=abc');
  });

  it('includes non-movie/series catalog types and catalogs with defaultable required extras', () => {
    expect(shouldShowCatalogOnHome({type: 'tv', id: 'live-channels', name: 'Live TV'})).toBe(true);
    expect(shouldShowCatalogOnHome({type: 'anime', id: 'airing', name: 'Airing'})).toBe(true);
    expect(shouldShowCatalogOnHome({type: 'events', id: 'ppv', name: 'PPV Events'})).toBe(true);

    const genreCat = {
      type: 'movie',
      id: 'by-genre',
      extra: [{name: 'genre', isRequired: true, options: ['Action', 'Drama']}],
    };
    expect(shouldShowCatalogOnHome(genreCat)).toBe(true);
    expect(resolveCatalogDefaultExtras(genreCat)).toEqual({genre: 'Action'});
  });

  it('excludes search-only, showInHome=false, and unresolvable required-extra catalogs', () => {
    expect(
      isSearchOnlyCatalog({
        type: 'movie',
        id: 'search',
        extra: [{name: 'search', isRequired: true}],
      }),
    ).toBe(true);
    expect(
      shouldShowCatalogOnHome({
        type: 'movie',
        id: 'search',
        extraRequired: ['search'],
      }),
    ).toBe(false);
    expect(
      shouldShowCatalogOnHome({
        type: 'movie',
        id: 'hidden',
        showInHome: false,
      }),
    ).toBe(false);
    expect(
      shouldShowCatalogOnHome({
        type: 'other',
        id: 'calendar',
        extraRequired: ['calendarVideosIds'],
      }),
    ).toBe(false);
    expect(
      catalogSupportsExtra({type: 'movie', id: 'top', extra: ['search', 'skip']}, 'search'),
    ).toBe(true);
  });
});
