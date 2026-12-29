import type { InstallLocationSummary } from "common/butlerd/messages";
import { APP_PRIVATE_DESTINATION_ID } from "./auto-saf-export";
import type { AndroidStorageInfo } from "./native-bridge";
import type { SafLocationEntry } from "./saf-locations";

export interface AndroidPlanDestination {
  id: string;
  label: string;
  isSaf: boolean;
  treeUri: string | null;
  summary: InstallLocationSummary;
}

export function buildAndroidPlanDestinations(
  storage: AndroidStorageInfo | null,
  safLocations: SafLocationEntry[]
): AndroidPlanDestination[] {
  const hasRealStorage = Boolean(storage && storage.totalBytes > 0);
  const sizeInfo = {
    installedSize: 0,
    freeSize: hasRealStorage ? storage!.availableBytes : 0,
    totalSize: hasRealStorage ? storage!.totalBytes : 0,
  };
  const internal: AndroidPlanDestination = {
    id: APP_PRIVATE_DESTINATION_ID,
    label: "App storage (internal)",
    isSaf: false,
    treeUri: null,
    summary: {
      id: APP_PRIVATE_DESTINATION_ID,
      path: "App storage (internal)",
      sizeInfo,
    },
  };

  const safItems: AndroidPlanDestination[] = safLocations.map((loc) => ({
    id: loc.uri,
    label: `${loc.displayName} (auto-export copy)`,
    isSaf: true,
    treeUri: loc.uri,
    summary: {
      id: loc.uri,
      path: `${loc.displayName} (auto-export copy)`,
      sizeInfo,
    },
  }));

  return [internal, ...safItems];
}
