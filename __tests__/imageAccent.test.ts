import {cache, getColors} from '../src/lib/native/ImageColors';
import {extractImageAccent} from '../src/lib/imageAccent';

jest.mock('../src/lib/native/ImageColors', () => ({
  cache: {
    removeItem: jest.fn(),
  },
  getColors: jest.fn(),
}));

const mockGetColors = getColors as jest.MockedFunction<typeof getColors>;
const mockRemoveItem = cache.removeItem as jest.MockedFunction<
  typeof cache.removeItem
>;

describe('extractImageAccent', () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it('evicts fallback results so a later image load can retry', async () => {
    mockGetColors.mockResolvedValue({
      average: '#FFFFFF',
      darkMuted: '#FFFFFF',
      darkVibrant: '#FFFFFF',
      dominant: '#FFFFFF',
      lightMuted: '#FFFFFF',
      lightVibrant: '#FFFFFF',
      muted: '#FFFFFF',
      platform: 'android',
      vibrant: '#FFFFFF',
    });

    await expect(
      extractImageAccent('https://example.test/poster.jpg', 'detail:test'),
    ).resolves.toBeUndefined();
    expect(mockRemoveItem).toHaveBeenCalledWith('detail:test');
  });

  it('returns a valid artwork color without evicting it', async () => {
    mockGetColors.mockResolvedValue({
      average: '#334455',
      darkMuted: '#223344',
      darkVibrant: '#112233',
      dominant: '#334455',
      lightMuted: '#778899',
      lightVibrant: '#88AACC',
      muted: '#556677',
      platform: 'android',
      vibrant: '#3366CC',
    });

    await expect(
      extractImageAccent('https://example.test/poster.jpg', 'detail:test'),
    ).resolves.toBe('#3366CC');
    expect(mockRemoveItem).not.toHaveBeenCalled();
  });
});
