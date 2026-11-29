import React, { forwardRef } from 'react';
import {
  requireNativeComponent,
  StyleProp,
  useWindowDimensions,
  View,
  ViewStyle,
} from 'react-native';

export interface VegaDetailRowPayload {
  key: string;
  index: number;
  isEpisode: boolean;
  title: string;
  cardTitle?: string;
  thumb?: string;
  overview?: string;
  releaseDate?: string;
  sizeLabel?: string;
  episodeNumber?: number;
  runtimeLabel?: string;
  ratingLabel?: string;
  ratingSource?: string;
  isResumeTarget?: boolean;
  resumeLabel?: string;
}

export interface VegaEpisodeEvent {
  key: string;
  index: number;
  rowY: number;
  rowHeight: number;
}

export interface VegaEpisodeListProps {
  rows: VegaDetailRowPayload[];
  targetKey?: string | null;
  focusNonce?: number;
  paused?: boolean;
  hasTVPreferredFocus?: boolean;
  style?: StyleProp<ViewStyle>;
  onItemFocused?: (event: VegaEpisodeEvent) => void;
  onItemPress?: (event: VegaEpisodeEvent) => void;
  onFocusChange?: (focused: boolean) => void;
}

export interface VegaCreditPersonPayload {
  name: string;
  role?: string;
  photo?: string;
}

export interface VegaCreditsRowProps {
  directors: VegaCreditPersonPayload[];
  cast: VegaCreditPersonPayload[];
  style?: StyleProp<ViewStyle>;
  onFocusChange?: (focused: boolean) => void;
}

const NativeVegaEpisodeListView = requireNativeComponent<any>('VegaEpisodeListView');
const NativeVegaCreditsRowView = requireNativeComponent<any>('VegaCreditsRowView');

const HORIZONTAL_ROW_HEIGHT = 200;
const VERTICAL_ROW_HEIGHT = 64;

export const VegaEpisodeList = forwardRef<View, VegaEpisodeListProps>(function VegaEpisodeList(
  {
    rows,
    targetKey,
    focusNonce = 0,
    paused = false,
    hasTVPreferredFocus,
    style,
    onItemFocused,
    onItemPress,
    onFocusChange,
  },
  ref,
) {
  const { width: windowWidth } = useWindowDimensions();
  const horizontal = rows[0]?.isEpisode === true;
  const computedSize: ViewStyle = horizontal
    ? { width: windowWidth - 48, height: HORIZONTAL_ROW_HEIGHT }
    : { width: '100%', height: Math.max(VERTICAL_ROW_HEIGHT, rows.length * VERTICAL_ROW_HEIGHT + 4) };

  return (
    <NativeVegaEpisodeListView
      ref={ref}
      rows={rows}
      targetKey={targetKey ?? ''}
      focusNonce={focusNonce}
      paused={paused}
      hasTVPreferredFocus={hasTVPreferredFocus ?? Boolean(targetKey)}
      style={[computedSize, style]}
      onVegaEpisodeFocused={
        onItemFocused ? (e: any) => onItemFocused(e.nativeEvent) : undefined
      }
      onVegaEpisodePress={
        onItemPress ? (e: any) => onItemPress(e.nativeEvent) : undefined
      }
      onVegaEpisodeFocusChange={
        onFocusChange
          ? (e: any) => onFocusChange(Boolean(e.nativeEvent?.focused))
          : undefined
      }
    />
  );
});

export const VegaCreditsRow: React.FC<VegaCreditsRowProps> = ({
  directors,
  cast,
  style,
  onFocusChange,
}) => {
  const { width: windowWidth } = useWindowDimensions();
  return (
    <NativeVegaCreditsRowView
      directors={directors}
      cast={cast}
      style={[{ width: windowWidth - 48, height: 190 }, style]}
      onVegaCreditsFocusChange={
        onFocusChange
          ? (e: any) => onFocusChange(Boolean(e.nativeEvent?.focused))
          : undefined
      }
    />
  );
};
