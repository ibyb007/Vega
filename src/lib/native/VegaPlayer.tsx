import React, { forwardRef, useImperativeHandle, useRef } from 'react';
import {
  findNodeHandle,
  requireNativeComponent,
  StyleProp,
  UIManager,
  ViewStyle,
} from 'react-native';
import type { TextTracks } from '../providers/types';
import type { VideoDrm } from '../player/drm';

export const SelectedTrackType = {
  SYSTEM: 'system',
  DISABLED: 'disabled',
  TITLE: 'title',
  LANGUAGE: 'language',
  INDEX: 'index',
} as const;

export const SelectedVideoTrackType = {
  AUTO: 'auto',
  DISABLED: 'disabled',
  RESOLUTION: 'resolution',
  INDEX: 'index',
} as const;

export type ResizeMode = 'contain' | 'cover' | 'stretch';

export interface VegaPlayerSource {
  uri: string;
  headers?: Record<string, string>;
  type?: 'm3u8' | 'mpd' | 'ism' | 'rtsp' | string;
  drm?: VideoDrm;
}

export interface VegaBufferConfig {
  minBufferMs?: number;
  maxBufferMs?: number;
  bufferForPlaybackMs?: number;
  bufferForPlaybackAfterRebufferMs?: number;
  backBufferDurationMs?: number;
}

export interface VegaSubtitleStyle {
  fontSize?: number;
  paddingBottom?: number;
  opacity?: number;
  subtitlesFollowVideo?: boolean;
  textColor?: string;
  fontFamily?: string;
  edgeType?: string;
  edgeColor?: string;
  outlineWidth?: number;
  backgroundColor?: string;
}

export interface VegaTrackSelection {
  type: string;
  value?: number | string;
}

export interface VegaOverlayOption {
  title: string;
  detail?: string;
  chips?: string[];
  selected?: boolean;
  disabled?: boolean;
  url?: string;
}

export interface VegaSubtitleAddonEntry {
  id: string;
  name: string;
}

export interface VegaAddonSubtitlesState {
  addonId?: string;
  addonName?: string;
  loading: boolean;
  error?: string;
  items: { id: string; title: string; url: string }[];
  selectedTitle?: string;
}

export interface VegaPlayerRef {
  seek: (timeSec: number) => void;
  showControls: () => void;
  hideControls: () => void;
  focusPlayer: () => void;
}

export interface VegaPauseCastMember {
  name: string;
  character?: string;
  photo?: string;
}

export interface VegaPauseMetadata {
  title?: string;
  logoUrl?: string;
  year?: string;
  season?: number;
  episode?: number;
  episodeTitle?: string;
  description?: string;
  cast?: VegaPauseCastMember[];
}

export interface VegaPlayerProps {
  source: VegaPlayerSource;
  style?: StyleProp<ViewStyle>;
  resizeMode?: ResizeMode;
  paused?: boolean;
  playInBackground?: boolean;
  preventsDisplaySleepDuringVideoPlayback?: boolean;
  progressUpdateInterval?: number;
  volume?: number;
  muted?: boolean;
  rate?: number;
  bufferConfig?: VegaBufferConfig;
  selectedAudioTrack?: VegaTrackSelection;
  selectedTextTrack?: VegaTrackSelection;
  selectedVideoTrack?: VegaTrackSelection;
  textTracks?: TextTracks;
  audioBoostGain?: number;
  audioBoostMode?: 'cinematic' | '';
  subtitleStyle?: VegaSubtitleStyle;
  nativeControls?: boolean;
  overlaySuppressed?: boolean;
  mediaTitle?: string;
  hasNextEpisode?: boolean;
  hasEpisodes?: boolean;
  audioBoostProfile?: 'off' | 'dialogue' | 'rich' | 'cinematic';
  selectedSourceQualityLabel?: string;
  activeMediaUrl?: string;
  serverOptions?: VegaOverlayOption[];
  qualityOptions?: VegaOverlayOption[];
  subtitleAddons?: VegaSubtitleAddonEntry[];
  addonSubtitlesState?: VegaAddonSubtitlesState;
  subtitleOffsetMs?: number;
  pauseMetadata?: VegaPauseMetadata;
  onLoad?: (data: any) => void;
  onProgress?: (data: {
    currentTime: number;
    playableDuration: number;
    seekableDuration: number;
  }) => void;
  onBuffer?: (data: { isBuffering: boolean }) => void;
  onEnd?: () => void;
  onError?: (err: { error?: { errorCode?: string; errorString?: string } }) => void;
  onVideoTracks?: (data: { videoTracks: any[] }) => void;
  onAudioTracks?: (data: { audioTracks: any[] }) => void;
  onTextTracks?: (data: { textTracks: any[] }) => void;
  onTogglePause?: (data: { paused: boolean }) => void;
  onUserSeek?: (data: { currentTime: number }) => void;
  onResizeModeChange?: (data: { resizeMode: ResizeMode }) => void;
  onSelectAudio?: (data: { index: number; language: string; title: string }) => void;
  onSelectText?: (data: { index: number; disabled: boolean }) => void;
  onSelectVideo?: (data: { mode: string; index: number }) => void;
  onLoadSubtitleAddon?: (data: { addonId: string }) => void;
  onSelectAddonSubtitle?: (data: { addonId: string; index: number }) => void;
  onSubtitleOffsetChange?: (data: { offsetMs: number }) => void;
  onSelectServer?: (data: { index: number }) => void;
  onSelectQualitySource?: (data: { index: number }) => void;
  onPlayerAction?: (data: {
    action: 'nextEpisode' | 'vlc' | 'episodes' | 'cycleAudioBoost' | 'close' | string;
  }) => void;
  onControlsVisibility?: (data: { controlsVisible: boolean; dialogOpen: boolean }) => void;
}

const NativeVegaPlayerView = requireNativeComponent<any>('VegaPlayerView');

/**
 * Native Media3 (ExoPlayer) video component backed by
 * `native-src/android/com/vega/VegaPlayerView.kt`.
 */
export const VegaPlayer = forwardRef<VegaPlayerRef, VegaPlayerProps>((props, ref) => {
  const nativeRef = useRef<any>(null);

  useImperativeHandle(ref, () => ({
    seek(timeSec: number) {
      const node = findNodeHandle(nativeRef.current);
      if (node == null) return;
      UIManager.dispatchViewManagerCommand(node, 'seek', [Math.max(0, timeSec)]);
    },
    showControls() {
      const node = findNodeHandle(nativeRef.current);
      if (node == null) return;
      UIManager.dispatchViewManagerCommand(node, 'showControls', []);
    },
    hideControls() {
      const node = findNodeHandle(nativeRef.current);
      if (node == null) return;
      UIManager.dispatchViewManagerCommand(node, 'hideControls', []);
    },
    focusPlayer() {
      const node = findNodeHandle(nativeRef.current);
      if (node == null) return;
      UIManager.dispatchViewManagerCommand(node, 'focusPlayer', []);
    },
  }));

  const {
    onLoad,
    onProgress,
    onBuffer,
    onEnd,
    onError,
    onVideoTracks,
    onAudioTracks,
    onTextTracks,
    onTogglePause,
    onUserSeek,
    onResizeModeChange,
    onSelectAudio,
    onSelectText,
    onSelectVideo,
    onLoadSubtitleAddon,
    onSelectAddonSubtitle,
    onSubtitleOffsetChange,
    onSelectServer,
    onSelectQualitySource,
    onPlayerAction,
    onControlsVisibility,
    ...rest
  } = props;

  return (
    <NativeVegaPlayerView
      ref={nativeRef}
      {...rest}
      onVegaLoad={onLoad ? (e: any) => onLoad(e.nativeEvent) : undefined}
      onVegaProgress={onProgress ? (e: any) => onProgress(e.nativeEvent) : undefined}
      onVegaBuffer={onBuffer ? (e: any) => onBuffer(e.nativeEvent) : undefined}
      onVegaEnd={onEnd ? () => onEnd() : undefined}
      onVegaError={onError ? (e: any) => onError(e.nativeEvent) : undefined}
      onVegaVideoTracks={onVideoTracks ? (e: any) => onVideoTracks(e.nativeEvent) : undefined}
      onVegaAudioTracks={onAudioTracks ? (e: any) => onAudioTracks(e.nativeEvent) : undefined}
      onVegaTextTracks={onTextTracks ? (e: any) => onTextTracks(e.nativeEvent) : undefined}
      onVegaTogglePause={onTogglePause ? (e: any) => onTogglePause(e.nativeEvent) : undefined}
      onVegaUserSeek={onUserSeek ? (e: any) => onUserSeek(e.nativeEvent) : undefined}
      onVegaResizeMode={onResizeModeChange ? (e: any) => onResizeModeChange(e.nativeEvent) : undefined}
      onVegaSelectAudio={onSelectAudio ? (e: any) => onSelectAudio(e.nativeEvent) : undefined}
      onVegaSelectText={onSelectText ? (e: any) => onSelectText(e.nativeEvent) : undefined}
      onVegaSelectVideo={onSelectVideo ? (e: any) => onSelectVideo(e.nativeEvent) : undefined}
      onVegaLoadSubtitleAddon={
        onLoadSubtitleAddon ? (e: any) => onLoadSubtitleAddon(e.nativeEvent) : undefined
      }
      onVegaSelectAddonSubtitle={
        onSelectAddonSubtitle ? (e: any) => onSelectAddonSubtitle(e.nativeEvent) : undefined
      }
      onVegaSubtitleOffset={
        onSubtitleOffsetChange ? (e: any) => onSubtitleOffsetChange(e.nativeEvent) : undefined
      }
      onVegaSelectServer={onSelectServer ? (e: any) => onSelectServer(e.nativeEvent) : undefined}
      onVegaSelectQualitySource={
        onSelectQualitySource ? (e: any) => onSelectQualitySource(e.nativeEvent) : undefined
      }
      onVegaPlayerAction={onPlayerAction ? (e: any) => onPlayerAction(e.nativeEvent) : undefined}
      onVegaControlsVisibility={
        onControlsVisibility ? (e: any) => onControlsVisibility(e.nativeEvent) : undefined
      }
    />
  );
});

export default VegaPlayer;
