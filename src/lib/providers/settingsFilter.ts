import type {SettingsField} from './types';

/**
 * Provider setting keys omitted on TV:
 * - quick download / download server / download quality & subtitle preferences
 *   (TV streams directly rather than queuing downloads)
 * - per-provider skip-timings toggles (TheIntroDB skip-intro is managed by TVPlayerScreen)
 */
const HIDDEN_SETTING_KEY_PATTERN =
  /(?:^|_)(?:quickDownload|preferredDownloadServer|skipTimings|downloadSubtitle|downloadQuality)$/i;

export const isHiddenProviderSetting = (
  field: Pick<SettingsField, 'key'>,
  extraHiddenKeys?: readonly string[],
): boolean => {
  const key = String(field?.key ?? '').trim();
  if (!key) {
    return false;
  }
  if (extraHiddenKeys?.includes(key)) {
    return true;
  }
  return HIDDEN_SETTING_KEY_PATTERN.test(key);
};

export const filterVisibleProviderSettings = (
  fields: SettingsField[],
  extraHiddenKeys?: readonly string[],
): SettingsField[] =>
  fields.filter(field => !isHiddenProviderSetting(field, extraHiddenKeys));
