import type { EmbeddedBrowserBounds } from "./native-bridge";

export interface OverlayVisibilityState {
  hasModal: boolean;
  drawerOpen: boolean;
  menuOpen: boolean;
}

type OverlayListener = (hidden: boolean) => void;

let overlayState: OverlayVisibilityState = {
  hasModal: false,
  drawerOpen: false,
  menuOpen: false,
};

const overlayListeners = new Set<OverlayListener>();
const backConsumers = new Map<string, () => boolean>();
let lastRegisteredBackTabId: string | null = null;

export function isEmbeddedBrowserSuppressed(
  state: OverlayVisibilityState = overlayState
): boolean {
  return state.hasModal || state.drawerOpen || state.menuOpen;
}

export function setEmbeddedBrowserOverlayState(
  patch: Partial<OverlayVisibilityState>
): void {
  const prevSuppressed = isEmbeddedBrowserSuppressed(overlayState);
  overlayState = { ...overlayState, ...patch };
  const nextSuppressed = isEmbeddedBrowserSuppressed(overlayState);
  if (prevSuppressed !== nextSuppressed) {
    for (const listener of overlayListeners) {
      listener(nextSuppressed);
    }
  }
}

export function subscribeEmbeddedBrowserOverlay(
  listener: OverlayListener
): () => void {
  overlayListeners.add(listener);
  return () => {
    overlayListeners.delete(listener);
  };
}

/**
 * Registers a tab-scoped embedded WebView back-navigation hook (invoked by
 * Layout's Android hardware Back handler after modals/menus/drawer close).
 */
export function registerEmbeddedBrowserBackConsumer(
  handler: (() => boolean) | null,
  tabId = "default"
): () => void {
  if (!handler) {
    backConsumers.delete(tabId);
    if (lastRegisteredBackTabId === tabId) {
      lastRegisteredBackTabId = null;
    }
    return () => {};
  }
  backConsumers.set(tabId, handler);
  lastRegisteredBackTabId = tabId;
  return () => {
    if (backConsumers.get(tabId) === handler) {
      backConsumers.delete(tabId);
      if (lastRegisteredBackTabId === tabId) {
        lastRegisteredBackTabId = null;
      }
    }
  };
}

export function tryConsumeEmbeddedBrowserBack(tabId?: string): boolean {
  const target = tabId
    ? backConsumers.get(tabId)
    : lastRegisteredBackTabId
      ? backConsumers.get(lastRegisteredBackTabId)
      : undefined;
  if (!target) {
    return false;
  }
  return target();
}

export function computeEmbeddedViewportBounds(
  rect: { left: number; top: number; width: number; height: number } | null | undefined,
  devicePixelRatio?: number,
  viewportSize?: { width: number; height: number } | null
): EmbeddedBrowserBounds | null {
  if (!rect) return null;
  const { left, top, width, height } = rect;
  if (
    !Number.isFinite(left) ||
    !Number.isFinite(top) ||
    !Number.isFinite(width) ||
    !Number.isFinite(height)
  ) {
    return null;
  }
  const clampedX = Math.max(0, left);
  const clampedY = Math.max(0, top);
  let clampedRight = left + width;
  let clampedBottom = top + height;
  if (
    viewportSize &&
    Number.isFinite(viewportSize.width) &&
    Number.isFinite(viewportSize.height) &&
    viewportSize.width > 0 &&
    viewportSize.height > 0
  ) {
    clampedRight = Math.min(clampedRight, viewportSize.width);
    clampedBottom = Math.min(clampedBottom, viewportSize.height);
  }
  const clampedWidth = clampedRight - clampedX;
  const clampedHeight = clampedBottom - clampedY;
  if (clampedWidth < 1 || clampedHeight < 1) {
    return null;
  }
  const scale =
    typeof devicePixelRatio === "number" &&
    Number.isFinite(devicePixelRatio) &&
    devicePixelRatio > 0 &&
    devicePixelRatio <= 10
      ? devicePixelRatio
      : 1;
  return {
    x: clampedX,
    y: clampedY,
    width: clampedWidth,
    height: clampedHeight,
    scale,
  };
}

export function areBrowserUrlsEquivalent(
  a: string | null | undefined,
  b: string | null | undefined
): boolean {
  if (!a || !b) return false;
  return a.trim().replace(/\/+$/, "") === b.trim().replace(/\/+$/, "");
}

export function resolveShowTargetUrl(params: {
  resolvedRouteUrl: string;
  lastWebViewUrl: string | null;
  forceInitialLoad: boolean;
}): string | undefined {
  if (params.forceInitialLoad) {
    return params.resolvedRouteUrl;
  }
  if (
    !areBrowserUrlsEquivalent(params.lastWebViewUrl, params.resolvedRouteUrl)
  ) {
    return params.resolvedRouteUrl;
  }
  return undefined;
}

export function resetEmbeddedBrowserCoordStateForTests(): void {
  overlayState = {
    hasModal: false,
    drawerOpen: false,
    menuOpen: false,
  };
  overlayListeners.clear();
  backConsumers.clear();
  lastRegisteredBackTabId = null;
}
