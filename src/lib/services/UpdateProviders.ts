import { extensionStorage, ProviderExtension } from '../storage/extensionStorage';
import { extensionManager } from './ExtensionManager';
import { providerManager } from './ProviderManager';
import { settingsStorage } from '../storage';
import useContentStore from '../zustand/contentStore';

export interface UpdateInfo {
  provider: ProviderExtension;
  hasUpdate: boolean;
  latestVersion?: string;
}

class UpdateProvidersService {
  private intervalId: NodeJS.Timeout | null = null;

  async checkForUpdatesManual(force = false): Promise<UpdateInfo[]> {
    // Every configured source, not just the default one: providers installed
    // from a second source (e.g. the Zenda-Cross repo) must be checked too.
    const sources = extensionStorage.getProviderSources();
    const defaultSource = extensionStorage.getProviderSource();
    const allSources =
      sources.length > 0 ? sources : defaultSource ? [defaultSource] : [];
    if (allSources.length === 0) {
      return [];
    }

    const updates: UpdateInfo[] = [];

    for (const source of allSources) {
      try {
        const availableProviders = await extensionManager.fetchManifest(
          source,
          force,
        );
        const installedProviders = extensionStorage.getInstalledProviders() || [];

        // Keep each installed provider's `hasSettings` flag in step with the
        // manifest, so the Settings button shows up without a reinstall.
        let flagsChanged = false;
        const synced = installedProviders.map(installed => {
          if (installed.source?.author !== source.author) return installed;
          const available = availableProviders.find(
            p => p.value === installed.value,
          );
          if (
            available &&
            Boolean(available.hasSettings) !== Boolean(installed.hasSettings)
          ) {
            flagsChanged = true;
            return { ...installed, hasSettings: Boolean(available.hasSettings) };
          }
          return installed;
        });
        if (flagsChanged) {
          extensionStorage.setInstalledProviders(synced);
        }

        for (const installed of synced) {
          if (installed.source?.author !== source.author) continue;
          const available = availableProviders.find(
            p => p.value === installed.value,
          );

          if (available && this.isNewerVersion(installed.version, available.version)) {
            updates.push({
              provider: available,
              hasUpdate: true,
              latestVersion: available.version,
            });
          }
        }
      } catch (error) {
        console.warn('[UpdateProviders] Check failed:', source.author, error);
      }
    }

    return updates;
  }

  private updating = false;

  /**
   * Checks every source and actually installs any newer provider versions.
   * Previously the startup check only looked for updates and nothing applied
   * them, so an installed provider kept its old code (and old server list)
   * until it was uninstalled and installed again by hand.
   */
  async autoUpdateInstalledProviders(force = true): Promise<number> {
    if (this.updating) return 0;
    this.updating = true;
    let updated = 0;
    try {
      const updates = await this.checkForUpdatesManual(force);
      for (const update of updates) {
        const ok = await this.updateProvider(update.provider);
        if (ok) {
          updated += 1;
          // Drop the cached settings schema / state of the old version.
          providerManager.clearProviderState(update.provider.value);
        }
      }
      if (updated > 0 || updates.length === 0) {
        // Flag syncs and updates both change what the UI should show.
        useContentStore
          .getState()
          .setInstalledProviders(extensionStorage.getInstalledProviders());
      }
      if (updated > 0) {
        console.log(`[UpdateProviders] Updated ${updated} provider(s)`);
      }
    } catch (error) {
      console.warn('[UpdateProviders] Auto-update failed:', error);
    } finally {
      this.updating = false;
    }
    return updated;
  }

  async updateProvider(provider: ProviderExtension): Promise<boolean> {
    try {
      await extensionManager.installProvider(provider);
      return true;
    } catch (error) {
      console.error('[UpdateProviders] Failed to update provider:', error);
      return false;
    }
  }

  startAutomaticUpdateCheck() {
    if (this.intervalId) return;

    // Check and install on startup (forced, so a still-fresh manifest cache
    // can't hide a new provider version)
    this.autoUpdateInstalledProviders(true).catch(() => {});

    // Periodic check every 6 hours
    this.intervalId = setInterval(() => {
      this.autoUpdateInstalledProviders(true).catch(() => {});
    }, 6 * 60 * 60 * 1000);
  }

  stopAutomaticUpdateCheck() {
    if (this.intervalId) {
      clearInterval(this.intervalId);
      this.intervalId = null;
    }
  }

  private isNewerVersion(current?: string, latest?: string): boolean {
    if (!latest) return false;
    if (!current) return true;

    const currentParts = current.split('.').map(Number);
    const latestParts = latest.split('.').map(Number);

    for (let i = 0; i < Math.max(currentParts.length, latestParts.length); i++) {
      const c = currentParts[i] || 0;
      const l = latestParts[i] || 0;
      if (l > c) return true;
      if (l < c) return false;
    }

    return false;
  }
}

export const updateProvidersService = new UpdateProvidersService();
