import { UploadType, type Upload } from "common/butlerd/messages";
import type { AndroidInstalledFile } from "./native-bridge";

export type AndroidUploadCategory = "html" | "apk" | "desktop" | "other";

export interface ClassifiedUpload {
  upload: Upload;
  category: AndroidUploadCategory;
  compatibleWithAndroidPlayer: boolean;
  warningLabel?: string;
  platformTags: string[];
}

export interface GroupedInstallUploads {
  primary: Upload[];
  other: Upload[];
}

/**
 * Identifies genuine HTML5 / browser game uploads using itch.io's `Upload.type`.
 * Intentionally does NOT treat arbitrary `.zip` archives as HTML games.
 */
export function isHtmlUpload(upload: Upload | undefined | null): boolean {
  if (!upload) return false;
  return upload.type === UploadType.HTML;
}

export function isApkUpload(upload: Upload | undefined | null): boolean {
  if (!upload) return false;
  const filename = (upload.filename || "").toLowerCase();
  return filename.endsWith(".apk");
}

export function formatUploadPlatformTags(upload: Upload): string[] {
  const tags: string[] = [];
  if (isHtmlUpload(upload)) tags.push("HTML5");
  if (isApkUpload(upload)) tags.push("Android APK");
  if (upload.platforms?.windows) {
    tags.push(
      upload.platforms.windows === "386" ? "Windows (32-bit)" : "Windows"
    );
  }
  if (upload.platforms?.linux) {
    tags.push(upload.platforms.linux === "386" ? "Linux (32-bit)" : "Linux");
  }
  if (upload.platforms?.osx) {
    tags.push("macOS");
  }
  if (tags.length === 0) tags.push("Other");
  return tags;
}

export function classifyUploadForAndroid(upload: Upload): ClassifiedUpload {
  const platformTags = formatUploadPlatformTags(upload);
  if (isHtmlUpload(upload)) {
    return {
      upload,
      category: "html",
      compatibleWithAndroidPlayer: true,
      platformTags,
    };
  }
  if (isApkUpload(upload)) {
    return {
      upload,
      category: "apk",
      compatibleWithAndroidPlayer: false,
      warningLabel: "APK installation is not enabled in this build.",
      platformTags,
    };
  }
  const hasDesktopPlatform = Boolean(
    upload.platforms?.windows || upload.platforms?.linux || upload.platforms?.osx
  );
  if (hasDesktopPlatform) {
    return {
      upload,
      category: "desktop",
      compatibleWithAndroidPlayer: false,
      warningLabel:
        "Desktop binary — can be downloaded/archived, cannot run on Android.",
      platformTags,
    };
  }
  return {
    upload,
    category: "other",
    compatibleWithAndroidPlayer: false,
    warningLabel: "Not tagged as an HTML5 browser game.",
    platformTags,
  };
}

/**
 * Groups uploads to match the official itch.io install confirmation dropdown:
 * HTML5 playable uploads first, followed by "OTHER DOWNLOADS" with warnings.
 */
export function groupUploadsForInstallDialog(
  uploads: Upload[],
  incompatibleUploads: Upload[] = []
): GroupedInstallUploads {
  const seen = new Set<number>();
  const primary: Upload[] = [];
  const other: Upload[] = [];

  for (const upload of uploads) {
    if (!upload || seen.has(upload.id)) continue;
    seen.add(upload.id);
    if (isHtmlUpload(upload)) {
      primary.push(upload);
    } else {
      other.push(upload);
    }
  }

  for (const upload of incompatibleUploads) {
    if (!upload || seen.has(upload.id)) continue;
    seen.add(upload.id);
    if (isHtmlUpload(upload)) {
      primary.push(upload);
    } else {
      other.push(upload);
    }
  }

  return { primary, other };
}

/**
 * Safely picks an HTML entry point from an installed game's relative file list.
 * Preference order:
 * 1. root `index.html` / `index.htm`
 * 2. shallowest `<dir>/index.html` / `<dir>/index.htm`
 * 3. sole `.html` / `.htm` file in the package
 *
 * Rejects traversal paths (`..`, backslashes, absolute paths).
 */
export function resolveHtmlEntryPoint(
  files: AndroidInstalledFile[]
): string | null {
  const safeHtmlFiles = files
    .map((f) => (f?.relativePath || "").trim().replace(/^\/+/, ""))
    .filter((rel) => {
      if (!rel || rel.includes("..") || rel.includes("\\") || rel.includes(":")) {
        return false;
      }
      const lower = rel.toLowerCase();
      return lower.endsWith(".html") || lower.endsWith(".htm");
    });

  if (safeHtmlFiles.length === 0) {
    return null;
  }

  const rootIndex = safeHtmlFiles.find((rel) => {
    const lower = rel.toLowerCase();
    return lower === "index.html" || lower === "index.htm";
  });
  if (rootIndex) {
    return rootIndex;
  }

  const nestedIndexes = safeHtmlFiles
    .filter((rel) => {
      const lower = rel.toLowerCase();
      return lower.endsWith("/index.html") || lower.endsWith("/index.htm");
    })
    .sort((a, b) => {
      const depthDiff = a.split("/").length - b.split("/").length;
      return depthDiff !== 0 ? depthDiff : a.localeCompare(b);
    });

  if (nestedIndexes.length > 0) {
    return nestedIndexes[0];
  }

  if (safeHtmlFiles.length === 1) {
    return safeHtmlFiles[0];
  }

  return null;
}
