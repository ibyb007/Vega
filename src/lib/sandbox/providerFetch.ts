import {NativeModules, Platform} from 'react-native';
import axios, {type AxiosRequestConfig} from 'axios';
import {headers as commonHeaders} from '../providers/headers';
import {getCookieHeader, setCookieString} from '../services/cookieManager';
import {bytesToBase64, base64ToBytes} from './base64';
import {providerRateLimiter} from './rateLimiter';
import {
  MAX_RESPONSE_BYTES,
  type SerializedRequest,
  type SerializedResponse,
} from './protocol';
import {isPrivateHostname, validateProviderUrl} from './urlGuard';

const REQUEST_TIMEOUT_MS = 30_000;
const MAX_REDIRECTS = 10;
const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);

let nextRequestId = 0;

/** `Set-Cookie` is response-only. `Cookie` remains allowed for provider WAF flows. */
const BLOCKED_REQUEST_HEADERS = new Set(['set-cookie', 'set-cookie2']);

const toAxiosBody = (body: SerializedRequest['body']): unknown => {
  if (body.kind === 'none') {
    return undefined;
  }
  if (body.kind === 'text') {
    return body.value;
  }
  return base64ToBytes(body.value);
};

const normalizeHeaders = (
  entries: Array<[string, string]>,
): Record<string, string> => {
  const merged: Record<string, string> = {...commonHeaders};
  for (const [rawKey, value] of entries) {
    const key = String(rawKey).trim();
    if (!key || BLOCKED_REQUEST_HEADERS.has(key.toLowerCase())) {
      continue;
    }
    // Reject header injection attempts outright.
    if (/[\r\n]/.test(key) || /[\r\n]/.test(String(value))) {
      throw new Error('Invalid header value');
    }
    merged[key] = String(value);
  }
  return merged;
};

const hasHeader = (headers: Record<string, string>, name: string): boolean =>
  Object.keys(headers).some(key => key.toLowerCase() === name.toLowerCase());

const deleteHeader = (headers: Record<string, string>, name: string): void => {
  for (const key of Object.keys(headers)) {
    if (key.toLowerCase() === name.toLowerCase()) {
      delete headers[key];
    }
  }
};

const getHeaderValue = (
  headers: Record<string, string>,
  name: string,
): string | undefined => {
  const key = Object.keys(headers).find(
    k => k.toLowerCase() === name.toLowerCase(),
  );
  return key ? headers[key] : undefined;
};

const mergeCookieHeader = (
  existing: string | undefined,
  setCookies: string[],
): string => {
  const map: Record<string, string> = {};
  if (existing) {
    for (const part of existing.split(';')) {
      const eq = part.indexOf('=');
      if (eq > 0) {
        map[part.slice(0, eq).trim()] = part.slice(eq + 1).trim();
      }
    }
  }
  for (const raw of setCookies) {
    const pair = raw.split(';', 1)[0] ?? '';
    const eq = pair.indexOf('=');
    if (eq > 0) {
      map[pair.slice(0, eq).trim()] = pair.slice(eq + 1).trim();
    }
  }
  return Object.entries(map)
    .map(([k, v]) => `${k}=${v}`)
    .join('; ');
};

const toBytes = (data: unknown): Uint8Array => {
  if (data == null) {
    return new Uint8Array(0);
  }
  if (data instanceof ArrayBuffer) {
    return new Uint8Array(data);
  }
  if (data instanceof Uint8Array) {
    return data;
  }
  if (typeof data === 'string') {
    const bytes = new Uint8Array(data.length);
    for (let i = 0; i < data.length; i++) {
      // Axios returns binary strings on some RN versions.
      // eslint-disable-next-line no-bitwise
      bytes[i] = data.charCodeAt(i) & 0xff;
    }
    return bytes;
  }
  const text = JSON.stringify(data) ?? '';
  const bytes = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i++) {
    // eslint-disable-next-line no-bitwise
    bytes[i] = text.charCodeAt(i) & 0xff;
  }
  return bytes;
};

const flattenResponseHeaders = (raw: unknown): Array<[string, string]> => {
  const entries: Array<[string, string]> = [];
  if (!raw || typeof raw !== 'object') {
    return entries;
  }
  for (const [key, value] of Object.entries(raw as Record<string, unknown>)) {
    if (Array.isArray(value)) {
      entries.push([key, value.join(', ')]);
    } else if (value != null) {
      entries.push([key, String(value)]);
    }
  }
  return entries;
};

export const providerFetch = async (
  rawUrl: unknown,
  request: SerializedRequest,
): Promise<SerializedResponse> => {
  const url = validateProviderUrl(rawUrl);
  const release = await providerRateLimiter.acquire(url.hostname);

  try {
    const headers = normalizeHeaders(request.headers ?? []);
    const body = request.body ?? {kind: 'none'};
    if (
      body.kind === 'base64' &&
      body.contentType &&
      !hasHeader(headers, 'content-type')
    ) {
      headers['Content-Type'] = body.contentType;
    }
    const cookieKey = Object.keys(headers).find(
      key => key.toLowerCase() === 'cookie',
    );
    if (cookieKey && headers[cookieKey]) {
      // Sync manual Cookie header into native Android CookieManager so OkHttpClient sends it
      await setCookieString?.(url.toString(), headers[cookieKey]);
    }
    const nativeCookieHeader = await getCookieHeader(url.toString());
    if (nativeCookieHeader) {
      if (cookieKey && headers[cookieKey]) {
        const suppliedCookieNames = new Set(
          headers[cookieKey]
            .split(';')
            .map(cookie => cookie.split('=', 1)[0]?.trim())
            .filter(Boolean),
        );
        const missingNativeCookies = nativeCookieHeader
          .split(';')
          .map(cookie => cookie.trim())
          .filter(cookie => !suppliedCookieNames.has(cookie.split('=', 1)[0]));
        if (missingNativeCookies.length) {
          headers[cookieKey] =
            `${headers[cookieKey]}; ${missingNativeCookies.join('; ')}`;
        }
      } else {
        headers.Cookie = nativeCookieHeader;
      }
    }

    const nativeProviderHttp = NativeModules.ProviderHttpModule;
    if (Platform.OS === 'android' && nativeProviderHttp?.fetch) {
      // Native never follows redirects so `redirect: 'manual'` (`maxRedirects: 0`)
      // returns 3xx + Location untouched and every followed hop is SSRF-checked.
      const followRedirects = request.redirect !== 'manual';
      let hopUrl = url;
      let method = (request.method || 'GET').toUpperCase();
      let hopBody = body;
      const requestId = `provider-http-${++nextRequestId}`;

      for (let redirects = 0; ; redirects++) {
        const options: Record<string, unknown> = {
          method,
          headers: Object.entries(headers),
          redirect: 'manual',
          timeoutMs: REQUEST_TIMEOUT_MS,
          requestId,
        };
        if (hopBody.kind === 'base64') {
          options.bodyBase64 = hopBody.value;
          if (hopBody.contentType) {
            options.contentType = hopBody.contentType;
          }
        } else if (hopBody.kind === 'text') {
          options.bodyText = hopBody.value;
        }

        const res = await nativeProviderHttp.fetch(hopUrl.toString(), options);
        const finalUrl: string = res.url || hopUrl.toString();

        const rawResHeaders = (res.headers || []) as Array<[string, string]>;
        const location = rawResHeaders.find(
          pair =>
            pair && pair.length >= 2 && pair[0].toLowerCase() === 'location',
        )?.[1];

        if (
          !followRedirects ||
          !REDIRECT_STATUSES.has(res.status) ||
          !location
        ) {
          const outHeaders: Array<[string, string]> = [];
          for (const pair of rawResHeaders) {
            if (pair && pair.length >= 2) {
              outHeaders.push(pair);
              if (pair[0].toLowerCase() === 'set-cookie') {
                outHeaders.push(['x-set-cookie', pair[1]]);
              }
            }
          }
          return {
            status: res.status,
            statusText: res.statusText || '',
            url: finalUrl,
            headers: outHeaders,
            bodyBase64: res.bodyBase64 || '',
          };
        }

        if (redirects >= MAX_REDIRECTS) {
          throw new Error('Too many provider redirects');
        }

        let nextUrl: URL;
        try {
          nextUrl = validateProviderUrl(new URL(location, hopUrl).toString());
        } catch {
          throw new Error('Provider request redirected to a blocked host');
        }

        if (
          res.status === 303 ||
          ((res.status === 301 || res.status === 302) &&
            method !== 'GET' &&
            method !== 'HEAD')
        ) {
          if (method !== 'HEAD') {
            method = 'GET';
          }
          hopBody = {kind: 'none'};
          deleteHeader(headers, 'content-type');
          deleteHeader(headers, 'content-length');
        }

        if (nextUrl.host !== hopUrl.host) {
          deleteHeader(headers, 'authorization');
        }

        const hopSetCookies = ((res.cookies || []) as Array<[string, string]>)
          .filter(pair => pair && pair.length >= 2)
          .map(pair => pair[1]);
        const currentCookie = getHeaderValue(headers, 'cookie');
        deleteHeader(headers, 'cookie');

        if (nextUrl.hostname === hopUrl.hostname) {
          const merged = mergeCookieHeader(currentCookie, hopSetCookies);
          if (merged) {
            headers.Cookie = merged;
          }
        } else {
          const nextHostCookies = await getCookieHeader(nextUrl.toString());
          if (nextHostCookies) {
            headers.Cookie = nextHostCookies;
          }
        }

        hopUrl = nextUrl;
      }
    }

    const config: AxiosRequestConfig = {
      url: url.toString(),
      method: (
        request.method || 'GET'
      ).toUpperCase() as AxiosRequestConfig['method'],
      headers,
      data: toAxiosBody(body),
      responseType: 'arraybuffer',
      timeout: REQUEST_TIMEOUT_MS,
      maxRedirects: request.redirect === 'manual' ? 0 : 5,
      // Providers inspect non-2xx responses (WAF detection), so never throw.
      validateStatus: () => true,
      transformResponse: [],
    };

    const response = await axios.request(config);

    const finalUrl: string =
      (response.request?.responseURL as string | undefined) || url.toString();
    try {
      const resolved = new URL(finalUrl);
      if (isPrivateHostname(resolved.hostname)) {
        throw new Error('Provider request redirected to a blocked host');
      }
    } catch (error) {
      if (error instanceof Error && error.message.includes('blocked host')) {
        throw error;
      }
      // Unparseable responseURL: fall through with the validated request URL.
    }

    const bytes = toBytes(response.data);
    if (bytes.byteLength > MAX_RESPONSE_BYTES) {
      throw new Error('Provider response is too large');
    }

    return {
      status: response.status,
      statusText: response.statusText ?? '',
      url: finalUrl,
      headers: flattenResponseHeaders(response.headers),
      bodyBase64: bytesToBase64(bytes),
    };
  } finally {
    release();
  }
};
