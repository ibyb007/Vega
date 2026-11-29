import {NativeModules} from 'react-native';

export interface AndroidImageColors {
  platform: 'android';
  vibrant?: string;
  dominant?: string;
  darkVibrant?: string;
  lightVibrant?: string;
  muted?: string;
  darkMuted?: string;
  lightMuted?: string;
  average?: string;
}

export interface IOSImageColors {
  platform: 'ios';
  primary?: string;
  secondary?: string;
  detail?: string;
  background?: string;
}

export type ImageColorsResult = AndroidImageColors | IOSImageColors;

interface NativeImageAccentModule {
  getColors(
    uri: string,
    config?: {
      cache?: boolean;
      fallback?: string;
      key?: string;
      pixelSpacing?: number;
    },
  ): Promise<AndroidImageColors>;
  removeCacheItem(key: string): void;
  clearCache(): void;
}

const nativeModule = NativeModules.ImageAccentModule as
  | NativeImageAccentModule
  | undefined;

export const cache = {
  removeItem(key: string): void {
    nativeModule?.removeCacheItem(key);
  },
  clear(): void {
    nativeModule?.clearCache();
  },
};

export const getColors = async (
  uri: string,
  config?: {
    cache?: boolean;
    fallback?: string;
    key?: string;
    pixelSpacing?: number;
  },
): Promise<ImageColorsResult> => {
  if (!nativeModule) {
    throw new Error('ImageAccentModule is not linked');
  }
  return nativeModule.getColors(uri, config);
};
