import React, { forwardRef } from 'react';
import {
  findNodeHandle,
  requireNativeComponent,
  StyleProp,
  UIManager,
  View,
  ViewStyle,
} from 'react-native';

export interface VegaBrowseItemPayload {
  id: string;
  title?: string;
  poster?: string;
  cardType?: 'poster' | 'compact' | 'live';
  progressPercent?: number;
  badge?: string;
}

export interface VegaBrowseRowPayload {
  key: string;
  title: string;
  sourceLabel?: string;
  loading?: boolean;
  isHistory?: boolean;
  items: VegaBrowseItemPayload[];
}

export interface VegaBrowseItemEvent {
  rowKey: string;
  rowIndex: number;
  colIndex: number;
  itemId: string;
}

export interface VegaBrowseNeedMoreEvent {
  rowKey: string;
  rowIndex: number;
}

export interface VegaBrowseProps {
  rows: VegaBrowseRowPayload[];
  selectedRowKey?: string;
  selectedCol?: number;
  allowExitUp?: boolean;
  nextFocusUpTag?: number;
  hasTVPreferredFocus?: boolean;
  style?: StyleProp<ViewStyle>;
  onItemFocused?: (event: VegaBrowseItemEvent) => void;
  onItemPress?: (event: VegaBrowseItemEvent) => void;
  onItemLongPress?: (event: VegaBrowseItemEvent) => void;
  onNeedMore?: (event: VegaBrowseNeedMoreEvent) => void;
  onBrowseFocusChange?: (focused: boolean) => void;
}

const NativeVegaBrowseView = requireNativeComponent<any>('VegaBrowseView');

export function focusVegaBrowse(node: View | null | undefined): void {
  const tag = node ? findNodeHandle(node) : null;
  if (tag != null) {
    UIManager.dispatchViewManagerCommand(tag, 'focus', []);
  }
}

export function selectVegaBrowse(
  node: View | null | undefined,
  rowKey: string,
  col: number,
): void {
  const tag = node ? findNodeHandle(node) : null;
  if (tag != null) {
    UIManager.dispatchViewManagerCommand(tag, 'select', [rowKey, col]);
  }
}

/**
 * Native Kotlin RecyclerView browse grid (`VegaBrowseView.kt`).
 * Forwards its ref straight to the underlying Android View so
 * `findNodeHandle` works with `NavRail` and `nextFocus*` links.
 */
export const VegaBrowse = forwardRef<View, VegaBrowseProps>((props, ref) => {
  const {
    onItemFocused,
    onItemPress,
    onItemLongPress,
    onNeedMore,
    onBrowseFocusChange,
    ...rest
  } = props;

  return (
    <NativeVegaBrowseView
      ref={ref}
      {...rest}
      onVegaItemFocused={
        onItemFocused ? (e: any) => onItemFocused(e.nativeEvent) : undefined
      }
      onVegaItemPress={
        onItemPress ? (e: any) => onItemPress(e.nativeEvent) : undefined
      }
      onVegaItemLongPress={
        onItemLongPress ? (e: any) => onItemLongPress(e.nativeEvent) : undefined
      }
      onVegaNeedMore={
        onNeedMore ? (e: any) => onNeedMore(e.nativeEvent) : undefined
      }
      onVegaBrowseFocusChange={
        onBrowseFocusChange
          ? (e: any) => onBrowseFocusChange(Boolean(e.nativeEvent?.focused))
          : undefined
      }
    />
  );
});

export default VegaBrowse;
