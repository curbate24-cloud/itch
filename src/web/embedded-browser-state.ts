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
let activeBackConsumer: (() => boolean) | null = null;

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
 * Registers the active embedded WebView back-navigation hook (invoked by
 * Layout's Android hardware Back handler after modals/menus/drawer close).
 */
export function registerEmbeddedBrowserBackConsumer(
  handler: (() => boolean) | null
): () => void {
  activeBackConsumer = handler;
  return () => {
    if (activeBackConsumer === handler) {
      activeBackConsumer = null;
    }
  };
}

export function tryConsumeEmbeddedBrowserBack(): boolean {
  if (!activeBackConsumer) {
    return false;
  }
  return activeBackConsumer();
}

export function computeEmbeddedViewportBounds(
  rect: { left: number; top: number; width: number; height: number } | null | undefined,
  devicePixelRatio?: number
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
  if (width < 1 || height < 1) {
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
    x: Math.max(0, left),
    y: Math.max(0, top),
    width,
    height,
    scale,
  };
}

export function resetEmbeddedBrowserCoordStateForTests(): void {
  overlayState = {
    hasModal: false,
    drawerOpen: false,
    menuOpen: false,
  };
  overlayListeners.clear();
  activeBackConsumer = null;
}
