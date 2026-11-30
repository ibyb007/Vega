import {beforeEach, describe, expect, it, jest} from '@jest/globals';

const mockNativeFetch = jest.fn();

jest.mock('react-native', () => ({
  Platform: {OS: 'android'},
  NativeModules: {
    ProviderHttpModule: {
      fetch: (...args: unknown[]) => mockNativeFetch(...args),
    },
  },
}));

jest.mock('axios', () => ({
  __esModule: true,
  default: {request: jest.fn()},
}));

jest.mock('../src/lib/services/cookieManager', () => ({
  getCookieHeader: jest.fn(),
  setCookieString: jest.fn(),
}));

jest.mock('../src/lib/sandbox/rateLimiter', () => ({
  providerRateLimiter: {
    acquire: jest.fn(async () => jest.fn()),
  },
}));

import {NativeModules} from 'react-native';
import axios from 'axios';
import {getCookieHeader} from '../src/lib/services/cookieManager';
import {providerFetch} from '../src/lib/sandbox/providerFetch';

const mockAxiosRequest = jest.mocked(axios.request);
const mockGetCookieHeader = jest.mocked(getCookieHeader);

const emptyRequest = {
  method: 'POST',
  headers: [] as Array<[string, string]>,
  body: {kind: 'none' as const},
};

describe('providerFetch cookies', () => {
  beforeEach(() => {
    mockNativeFetch.mockReset();
    (NativeModules as any).ProviderHttpModule = undefined;
    mockAxiosRequest.mockReset();
    mockGetCookieHeader.mockReset();
    mockGetCookieHeader.mockResolvedValue('');
    mockAxiosRequest.mockResolvedValue({
      status: 200,
      statusText: 'OK',
      headers: {},
      data: new Uint8Array(0),
      request: {responseURL: 'https://drive.example.com/form'},
    });
  });

  it('injects cookies scoped to the request URL', async () => {
    mockGetCookieHeader.mockResolvedValue('session=mobile-token');

    await providerFetch('https://drive.example.com/form', emptyRequest);

    expect(mockGetCookieHeader).toHaveBeenCalledWith(
      'https://drive.example.com/form',
    );
    expect(mockAxiosRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        headers: expect.objectContaining({Cookie: 'session=mobile-token'}),
      }),
    );
  });

  it('does not replace a provider supplied cookie header', async () => {
    mockGetCookieHeader.mockResolvedValue('session=native-token');

    await providerFetch('https://drive.example.com/form', {
      ...emptyRequest,
      headers: [['cookie', 'session=provider-token']],
    });

    expect(mockAxiosRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        headers: expect.objectContaining({
          cookie: 'session=provider-token',
        }),
      }),
    );
  });

  it('adds native companion cookies to a provider supplied WAF cookie', async () => {
    mockGetCookieHeader.mockResolvedValue(
      'cf_clearance=native-token; wordpress_test_cookie=WP%20Cookie%20check',
    );

    await providerFetch('https://cinevood.example/hollywood/', {
      ...emptyRequest,
      headers: [['Cookie', 'cf_clearance=provider-token']],
    });

    expect(mockAxiosRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        headers: expect.objectContaining({
          Cookie:
            'cf_clearance=provider-token; wordpress_test_cookie=WP%20Cookie%20check',
        }),
      }),
    );
  });
});

describe('providerFetch native ProviderHttpModule redirects', () => {
  beforeEach(() => {
    mockNativeFetch.mockReset();
    (NativeModules as any).ProviderHttpModule = {fetch: mockNativeFetch};
    mockGetCookieHeader.mockReset();
    mockGetCookieHeader.mockResolvedValue('');
  });

  it('returns 302 and Location without following when redirect is manual', async () => {
    mockNativeFetch.mockResolvedValueOnce({
      status: 302,
      statusText: 'Found',
      url: 'https://vegadrive.example/d/abc/buzzheavier',
      headers: [['location', 'https://buzzheavier.example/xyz']],
      bodyBase64: '',
      cookies: [],
    });

    const res = await providerFetch('https://vegadrive.example/d/abc/buzzheavier', {
      method: 'GET',
      headers: [],
      body: {kind: 'none'},
      redirect: 'manual',
    });

    expect(mockNativeFetch).toHaveBeenCalledTimes(1);
    expect(res.status).toBe(302);
    expect(res.headers).toContainEqual(['location', 'https://buzzheavier.example/xyz']);
  });

  it('follows redirects hop-by-hop and carries same-host cookies when redirect is follow', async () => {
    mockNativeFetch
      .mockResolvedValueOnce({
        status: 302,
        statusText: 'Found',
        url: 'https://vegadrive.example/s/abc',
        headers: [['Location', '/s/abc/step2']],
        bodyBase64: '',
        cookies: [['https://vegadrive.example/s/abc', 'vd_session=123; Path=/']],
      })
      .mockResolvedValueOnce({
        status: 200,
        statusText: 'OK',
        url: 'https://vegadrive.example/s/abc/step2',
        headers: [['Content-Type', 'text/html']],
        bodyBase64: '',
        cookies: [],
      });

    const res = await providerFetch('https://vegadrive.example/s/abc', {
      method: 'GET',
      headers: [],
      body: {kind: 'none'},
      redirect: 'follow',
    });

    expect(mockNativeFetch).toHaveBeenCalledTimes(2);
    expect(mockNativeFetch.mock.calls[1][0]).toBe('https://vegadrive.example/s/abc/step2');
    expect(mockNativeFetch.mock.calls[1][1]).toEqual(
      expect.objectContaining({
        headers: expect.arrayContaining([['Cookie', 'vd_session=123']]),
      }),
    );
    expect(res.status).toBe(200);
    expect(res.url).toBe('https://vegadrive.example/s/abc/step2');
  });
});
