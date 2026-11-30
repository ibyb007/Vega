import {describe, expect, it} from '@jest/globals';
import {isHorizontalLiveItem} from '../src/lib/tv/cardLayout';

describe('isHorizontalLiveItem', () => {
  it('detects CNCVerse live TV / events while keeping movies/shows vertical', () => {
    expect(
      isHorizontalLiveItem(
        {
          title: 'Star Sports 1 HD',
          link: 'tv|star_sports_1',
          image: 'https://img.example/ss1.png',
          tag: 'LIVE',
          aspectRatio: 16 / 9,
          provider: 'cncverse',
        },
        {providerValue: 'cncverse', rowFilter: 'tv|cnc_JioTvPlus_tv', rowTitle: 'Jio Tv +'},
      ),
    ).toBe(true);

    expect(
      isHorizontalLiveItem(
        {
          title: 'Inception',
          link: 'other|tt1375666',
          image: 'https://img.example/inception.jpg',
          provider: 'cncverse',
        },
        {providerValue: 'cncverse', rowFilter: 'other|cnc_VegaMovies_other', rowTitle: 'VegaMovies'},
      ),
    ).toBe(false);
  });

  it('detects Stremio and generic addon live TV / events / landscape items', () => {
    expect(
      isHorizontalLiveItem(
        {title: 'F1 Grand Prix', type: 'events', link: 'events/f1'},
        {catalogType: 'events', rowTitle: 'Sports Events'},
      ),
    ).toBe(true);
    expect(
      isHorizontalLiveItem({
        title: 'Channel 4',
        posterShape: 'landscape',
        link: 'movie/ch4',
      }),
    ).toBe(true);
    expect(
      isHorizontalLiveItem(
        {title: 'Live Action Movie', type: 'movie', link: 'movie/tt1'},
        {rowTitle: 'Live Action Movies', rowFilter: 'addon|movie|action'},
      ),
    ).toBe(false);
  });
});
