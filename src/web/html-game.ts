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
 * Identifies genuine HTML5 / browser game uploads using itch.io's `Upload.type`
 * (or standalone `.html`/`.htm` single-file uploads).
 * Intentionally does NOT treat arbitrary `.zip` archives as HTML games.
 */
export function isHtmlUpload(upload: Upload | undefined | null): boolean {
  if (!upload) return false;
  if (upload.type === UploadType.HTML) return true;
  const filename = (upload.filename || "").trim().toLowerCase();
  const hasDesktopPlatform = Boolean(
    upload.platforms?.windows || upload.platforms?.linux || upload.platforms?.osx
  );
  if (!hasDesktopPlatform && (filename.endsWith(".html") || filename.endsWith(".htm"))) {
    return true;
  }
  return false;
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

const DOC_HTML_BASENAMES = new Set([
  "readme.html",
  "readme.htm",
  "license.html",
  "license.htm",
  "licence.html",
  "licence.htm",
  "changelog.html",
  "changelog.htm",
  "credits.html",
  "credits.htm",
  "manual.html",
  "manual.htm",
  "help.html",
  "help.htm",
  "third-party-notices.html",
]);

function htmlBasename(relPath: string): string {
  const idx = relPath.lastIndexOf("/");
  return (idx >= 0 ? relPath.slice(idx + 1) : relPath).toLowerCase();
}

/**
 * Safely picks an HTML entry point from an installed game's relative file list.
 * Preference order:
 * 1. root `index.html` / `index.htm` (case-insensitive, original casing preserved)
 * 2. shallowest `<dir>/index.html` / `<dir>/index.htm`
 * 3. sole non-documentation `.html` / `.htm` file in the package
 * 4. sole `.html` / `.htm` file overall
 *
 * Rejects traversal paths (`..`, backslashes, absolute drive/scheme colons).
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
      if (/[\u0000-\u001F\u007F]/.test(rel)) {
        return false;
      }
      const segments = rel.split("/");
      if (segments.some((seg) => !seg || seg === "." || seg === "..")) {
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

  const nonDocHtmlFiles = safeHtmlFiles.filter(
    (rel) => !DOC_HTML_BASENAMES.has(htmlBasename(rel))
  );
  if (nonDocHtmlFiles.length === 1) {
    return nonDocHtmlFiles[0];
  }

  if (safeHtmlFiles.length === 1) {
    return safeHtmlFiles[0];
  }

  return null;
}

