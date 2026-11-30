import {describe, expect, it} from '@jest/globals';
import {
  filterVisibleProviderSettings,
  isHiddenProviderSetting,
} from '../src/lib/providers/settingsFilter';
import type {SettingsField} from '../src/lib/providers/types';

const makeField = (key: string, type: SettingsField['type'] = 'toggle'): SettingsField =>
  ({key, type, label: key} as SettingsField);

describe('provider settingsFilter', () => {
  it('hides quick download, preferred download server, and skip timings across providers', () => {
    const vmovies = [
      makeField('vega_quickDownload'),
      makeField('vega_preferredDownloadServer', 'select'),
      makeField('vega_skipTimings'),
    ];
    expect(filterVisibleProviderSettings(vmovies)).toEqual([]);

    const movieBoxWeb = [
      makeField('quickDownload'),
      makeField('downloadSubtitle', 'select'),
      makeField('downloadQuality', 'select'),
    ];
    expect(filterVisibleProviderSettings(movieBoxWeb)).toEqual([]);

    const topmovies = [makeField('topmovies_skipTimings')];
    expect(filterVisibleProviderSettings(topmovies)).toEqual([]);
  });

  it('keeps non-download settings on Torrentio, CNCVerse, HdHub4u, and MultiStream', () => {
    const torrentio = [
      makeField('debridService', 'select'),
      makeField('debridApiKey', 'text'),
      makeField('qualityFilter', 'select'),
      makeField('sortBy', 'select'),
      makeField('customInstanceUrl', 'text'),
      makeField('includeP2PFallback'),
      makeField('torrentio_skipTimings'),
    ];
    expect(filterVisibleProviderSettings(torrentio).map(f => f.key)).toEqual([
      'debridService',
      'debridApiKey',
      'qualityFilter',
      'sortBy',
      'customInstanceUrl',
      'includeP2PFallback',
    ]);

    const cncverse = [
      makeField('cncverse_bridgeUrl', 'text'),
      makeField('cncverse_connect', 'button'),
      makeField('cncverse_hideCatalogs', 'multiselect'),
      makeField('cncverse_lookupTitles'),
      makeField('cncverse_resolutions', 'multiselect'),
      makeField('cncverse_refresh', 'button'),
    ];
    expect(filterVisibleProviderSettings(cncverse).map(f => f.key)).toEqual(
      cncverse.map(f => f.key),
    );

    const hdhub4u = [
      makeField('hdhub4u_preferredQualities', 'multiselect'),
      makeField('hdhub4u_quickDownload'),
      makeField('hdhub4u_preferredDownloadServer', 'select'),
      makeField('hdhub4u_skipTimings'),
    ];
    expect(filterVisibleProviderSettings(hdhub4u).map(f => f.key)).toEqual([
      'hdhub4u_preferredQualities',
    ]);

    const autoEmbed = [
      makeField('autoEmbed_st111477Enabled'),
      makeField('autoEmbed_st111477Manifest', 'text'),
      makeField('autoEmbed_skipTimings'),
    ];
    expect(filterVisibleProviderSettings(autoEmbed).map(f => f.key)).toEqual([
      'autoEmbed_st111477Enabled',
      'autoEmbed_st111477Manifest',
    ]);
  });

  it('respects explicit extraHiddenKeys', () => {
    expect(
      isHiddenProviderSetting(makeField('customKey'), ['customKey']),
    ).toBe(true);
  });
});
