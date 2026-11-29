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

export interface VegaPlayerRef {
  seek: (timeSec: number) => void;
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
    />
  );
});

export default VegaPlayer;
