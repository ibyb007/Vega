import {isLiveProvider} from '../player/drm';

const LIVE_MEDIA_TYPES = new Set([
  'tv',
  'live',
  'livetv',
  'live-tv',
  'channel',
  'channels',
  'event',
  'events',
  'sport',
  'sports',
  'iptv',
]);

const LIVE_ROW_TITLE_REGEX =
  /\b(?:live\s*tv|live\s*channels?|live\s*sports?|live\s*events?|tv\s*channels?|iptv)\b/i;

const LIVE_TAG_REGEX = /^(?:live|live\s*tv|event|events)$/i;

const LANDSCAPE_ASPECT_THRESHOLD = 1.3;

const parseAspectRatio = (raw: unknown): number | null => {
  if (typeof raw === 'number' && Number.isFinite(raw) && raw > 0) {
    return raw;
  }
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    const ratioMatch = trimmed.match(
      /^(\d+(?:\.\d+)?)\s*[:/]\s*(\d+(?:\.\d+)?)$/,
    );
    if (ratioMatch) {
      const w = Number(ratioMatch[1]);
      const h = Number(ratioMatch[2]);
      if (w > 0 && h > 0) {
        return w / h;
      }
    }
    const num = Number(trimmed);
    if (Number.isFinite(num) && num > 0) {
      return num;
    }
  }
  return null;
};

const extractFilterType = (filter?: string | null): string => {
  if (!filter) {
    return '';
  }
  const parts = String(filter).split('|');
  if (parts.length >= 3 && (parts[0] === 'nuvio' || parts[0] === 'addon')) {
    return parts[1].trim().toLowerCase();
  }
  if (parts.length >= 2) {
    return parts[0].trim().toLowerCase();
  }
  return '';
};

export interface LiveCardLayoutContext {
  providerValue?: string | null;
  rowFilter?: string | null;
  rowTitle?: string | null;
  catalogType?: string | null;
}

/**
 * True when an item or row represents Live TV, a channel, an event, or
 * landscape-shaped media so Home/Discover/Search render horizontal live cards
 * instead of portrait movie posters.
 */
export const isHorizontalLiveItem = (
  item: any,
  context?: LiveCardLayoutContext,
): boolean => {
  if (isLiveProvider(item?.provider || context?.providerValue)) {
    return true;
  }

  const posterShape = String(item?.posterShape || '')
    .trim()
    .toLowerCase();
  if (posterShape === 'landscape') {
    return true;
  }

  const ratio = parseAspectRatio(item?.aspectRatio);
  if (ratio !== null && ratio >= LANDSCAPE_ASPECT_THRESHOLD) {
    return true;
  }

  const itemType = String(item?.type || '')
    .trim()
    .toLowerCase();
  if (itemType && LIVE_MEDIA_TYPES.has(itemType)) {
    return true;
  }

  const tag = String(item?.tag || '').trim();
  if (tag && LIVE_TAG_REGEX.test(tag)) {
    return true;
  }

  const linkType = extractFilterType(item?.link);
  if (linkType && LIVE_MEDIA_TYPES.has(linkType)) {
    return true;
  }

  const catalogType = String(context?.catalogType || '')
    .trim()
    .toLowerCase();
  if (catalogType && LIVE_MEDIA_TYPES.has(catalogType)) {
    return true;
  }

  const filterType = extractFilterType(context?.rowFilter);
  if (filterType && LIVE_MEDIA_TYPES.has(filterType)) {
    return true;
  }

  const rowTitle = String(context?.rowTitle || '').trim();
  if (rowTitle && LIVE_ROW_TITLE_REGEX.test(rowTitle)) {
    return true;
  }

  return false;
};
