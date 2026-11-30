/**
 * Shared Stremio addon manifest & catalog helpers aligned with NuvioTV:
 * - Preserves query parameters across `/manifest.json`, `/catalog/...`, `/meta/...`, `/stream/...`
 * - Supports `stremio://` and base URLs without `/manifest.json`
 * - Parses both object and string `extra` descriptors (`extraRequired`, `extraSupported`, `showInHome`)
 * - Allows all media/catalog types (`movie`, `series`, `anime`, `tv`, `events`, etc.)
 */

export interface NormalizedCatalogExtra {
  name: string;
  isRequired: boolean;
  options?: string[];
  defaultValue?: string;
}

export const splitAddonBaseUrl = (
  rawUrl: string,
): {basePath: string; query: string} => {
  let trimmed = rawUrl.trim();
  if (/^stremio:\/\//i.test(trimmed)) {
    trimmed = trimmed.replace(/^stremio:\/\//i, 'https://');
  }
  const qIdx = trimmed.indexOf('?');
  const rawPath = (qIdx >= 0 ? trimmed.slice(0, qIdx) : trimmed).replace(
    /\/+$/,
    '',
  );
  const query = qIdx >= 0 ? trimmed.slice(qIdx) : '';
  const basePath = rawPath
    .replace(/\/manifest\.json$/i, '')
    .replace(/\/+$/, '');
  return {basePath, query};
};

export const normalizeAddonManifestUrl = (rawUrl: string): string => {
  const {basePath, query} = splitAddonBaseUrl(rawUrl);
  if (!/^https?:\/\//i.test(basePath)) {
    throw new Error('Addon URL must start with http(s):// or stremio://');
  }
  return `${basePath}/manifest.json${query}`;
};

export const buildAddonEndpointUrl = (
  manifestOrBaseUrl: string,
  resourcePath: string,
): string => {
  const {basePath, query} = splitAddonBaseUrl(manifestOrBaseUrl);
  const cleanResource = resourcePath.replace(/^\/+/, '');
  return `${basePath}/${cleanResource}${query}`;
};

export const parseCatalogExtras = (cat: any): NormalizedCatalogExtra[] => {
  const rawExtras = Array.isArray(cat?.extra) ? cat.extra : [];
  const requiredSet = new Set<string>(
    Array.isArray(cat?.extraRequired)
      ? cat.extraRequired
          .map((e: unknown) => String(e || '').trim().toLowerCase())
          .filter(Boolean)
      : [],
  );

  const out: NormalizedCatalogExtra[] = [];
  const seen = new Set<string>();

  for (const raw of rawExtras) {
    if (typeof raw === 'string') {
      const name = raw.trim().toLowerCase();
      if (!name || seen.has(name)) continue;
      seen.add(name);
      out.push({
        name,
        isRequired: requiredSet.has(name),
      });
    } else if (raw && typeof raw === 'object') {
      const name = String(raw.name || '').trim().toLowerCase();
      if (!name || seen.has(name)) continue;
      seen.add(name);
      const isRequired =
        raw.isRequired === true ||
        String(raw.isRequired).toLowerCase() === 'true' ||
        raw.isRequired === 1 ||
        requiredSet.has(name);
      const options = Array.isArray(raw.options)
        ? raw.options
            .filter((o: unknown) => o !== null && o !== undefined)
            .map((o: unknown) => String(o))
            .filter((o: string) => o.length > 0)
        : undefined;
      const defaultValue =
        typeof raw.default === 'string' && raw.default.trim()
          ? raw.default.trim()
          : undefined;
      out.push({
        name,
        isRequired,
        options: options && options.length > 0 ? options : undefined,
        defaultValue,
      });
    }
  }

  for (const reqName of requiredSet) {
    if (!seen.has(reqName)) {
      seen.add(reqName);
      out.push({name: reqName, isRequired: true});
    }
  }

  return out;
};

export const catalogSupportsExtra = (cat: any, extraName: string): boolean => {
  const target = extraName.toLowerCase();
  if (parseCatalogExtras(cat).some(e => e.name === target)) return true;
  if (
    Array.isArray(cat?.extraSupported) &&
    cat.extraSupported.some(
      (e: unknown) => String(e || '').trim().toLowerCase() === target,
    )
  ) {
    return true;
  }
  if (
    Array.isArray(cat?.extraRequired) &&
    cat.extraRequired.some(
      (e: unknown) => String(e || '').trim().toLowerCase() === target,
    )
  ) {
    return true;
  }
  return false;
};

export const isSearchOnlyCatalog = (cat: any): boolean =>
  parseCatalogExtras(cat).some(e => e.name === 'search' && e.isRequired);

/**
 * Resolves required non-search extra arguments for Home/Discover browsing
 * (e.g. a required `genre` extra with `default` or `options[0]`).
 * Returns `null` when the catalog requires an input that cannot be defaulted
 * (such as `search` or an optionless required parameter).
 */
export const resolveCatalogDefaultExtras = (
  cat: any,
): Record<string, string> | null => {
  if (!cat || !cat.id || !String(cat.type || '').trim()) return null;
  if (isSearchOnlyCatalog(cat)) return null;

  const extras = parseCatalogExtras(cat);
  const resolved: Record<string, string> = {};

  for (const extra of extras) {
    if (!extra.isRequired) continue;
    if (extra.defaultValue) {
      resolved[extra.name] = extra.defaultValue;
    } else if (extra.options && extra.options.length > 0) {
      resolved[extra.name] = extra.options[0];
    } else {
      return null;
    }
  }

  return resolved;
};

export const shouldShowCatalogOnHome = (cat: any): boolean => {
  if (!cat || !cat.id || !String(cat.type || '').trim()) return false;
  if (typeof cat.showInHome === 'boolean' && !cat.showInHome) return false;
  return resolveCatalogDefaultExtras(cat) !== null;
};

export const buildCatalogPathWithExtras = (
  type: string,
  id: string,
  extraArgs?: Record<string, string> | null,
  skip = 0,
): string => {
  const params: [string, string][] = [];
  if (extraArgs) {
    for (const [k, v] of Object.entries(extraArgs)) {
      if (k && v !== undefined && v !== null && String(v).length > 0) {
        params.push([k, String(v)]);
      }
    }
  }
  if (skip > 0 && !params.some(([k]) => k === 'skip')) {
    params.push(['skip', String(skip)]);
  }
  const base = `catalog/${encodeURIComponent(type)}/${encodeURIComponent(id)}`;
  if (params.length === 0) {
    return `${base}.json`;
  }
  const encoded = params
    .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`)
    .join('&');
  return `${base}/${encoded}.json`;
};
