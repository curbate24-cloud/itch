export type NativeBridgeErrorCode =
  | "UNSUPPORTED_IN_BROWSER"
  | "UNSUPPORTED_ON_PLATFORM"
  | "NOT_IMPLEMENTED"
  | "BUTLER_UNAVAILABLE"
  | "BUTLER_TIMEOUT"
  | "BUTLER_CANCELLED"
  | "BUTLER_RPC_ERROR"
  | "INVALID_URL"
  | "INVALID_URI"
  | "INVALID_NAME"
  | "PERMISSION_DENIED"
  | "MISSING_DOCUMENT"
  | "NOT_A_DIRECTORY"
  | "NOT_A_FILE"
  | "FILE_EXISTS"
  | "FILE_TOO_LARGE"
  | "CANCELLED"
  | "PROVIDER_ERROR"
  | "PICKER_ALREADY_ACTIVE"
  | "INVALID_ARGUMENT"
  | "INVALID_OPERATION_ID"
  | "OPERATION_ALREADY_ACTIVE"
  | "NO_ACTIVITY_HANDLER"
  | "OAUTH_LIVE_DISABLED"
  | "OAUTH_INVALID_CONFIG"
  | "OAUTH_ALREADY_IN_PROGRESS"
  | "OAUTH_NO_PENDING_SESSION"
  | "OAUTH_SESSION_EXPIRED"
  | "OAUTH_CANCELLED"
  | "OAUTH_PROVIDER_ERROR"
  | "OAUTH_INVALID_CALLBACK"
  | "OAUTH_STATE_MISMATCH"
  | "OAUTH_MISSING_CODE"
  | "OAUTH_MISSING_STATE"
  | "OAUTH_STORAGE_ERROR"
  | "OAUTH_INVALID_RESPONSE"
  | "OAUTH_BROWSER_LAUNCH_FAILED"
  | "IO_ERROR";

export type UnsupportedErrorCode =
  | "UNSUPPORTED_IN_BROWSER"
  | "BUTLER_UNAVAILABLE";

/**
 * Raised when a renderer code path requests a desktop/native capability
 * (filesystem, native dialogs, sysinfo, GPU probing, etc.) that has no
 * browser implementation. Intentionally fails explicitly rather than
 * returning fabricated data or pretending to succeed.
 */
export class UnsupportedInBrowserError extends Error {
  readonly code: UnsupportedErrorCode = "UNSUPPORTED_IN_BROWSER";
  readonly capability: string;

  constructor(capability: string, detail?: string) {
    super(
      detail
        ? `${capability} is not supported in the standalone browser build: ${detail}`
        : `${capability} is not supported in the standalone browser build.`
    );
    this.name = "UnsupportedInBrowserError";
    this.capability = capability;
  }
}

/**
 * Raised when a butlerd RPC method is invoked without a connected Butler
 * daemon (for example, before the native Android ButlerService bridge is
 * attached).
 */
export class ButlerUnavailableError extends Error {
  readonly code: UnsupportedErrorCode = "BUTLER_UNAVAILABLE";
  readonly method: string;

  constructor(method: string, detail?: string) {
    super(
      detail ||
        `Butler daemon is not connected; cannot call "${method}" in the standalone browser build.`
    );
    this.name = "ButlerUnavailableError";
    this.method = method;
  }
}

/**
 * Typed error representing a serialized rejection from the Kotlin
 * `ItchNativeBridge` Capacitor plugin.
 */
export class NativeBridgeError extends Error {
  readonly code: NativeBridgeErrorCode;
  readonly capability: string;

  constructor(
    code: NativeBridgeErrorCode,
    capability: string,
    message: string
  ) {
    super(message);
    this.name = "NativeBridgeError";
    this.code = code;
    this.capability = capability;
  }
}

/**
 * Typed error representing a JSON-RPC error returned by the live Butler daemon.
 */
export class ButlerRpcError extends Error {
  readonly code: NativeBridgeErrorCode = "BUTLER_RPC_ERROR";
  readonly method: string;
  readonly rpcCode: number;
  readonly data?: unknown;

  constructor(
    method: string,
    rpcCode: number,
    message: string,
    data?: unknown
  ) {
    super(message);
    this.name = "ButlerRpcError";
    this.method = method;
    this.rpcCode = rpcCode;
    this.data = data;
  }
}

const KNOWN_CODES = new Set<NativeBridgeErrorCode>([
  "UNSUPPORTED_IN_BROWSER",
  "UNSUPPORTED_ON_PLATFORM",
  "NOT_IMPLEMENTED",
  "BUTLER_UNAVAILABLE",
  "BUTLER_TIMEOUT",
  "BUTLER_CANCELLED",
  "BUTLER_RPC_ERROR",
  "INVALID_URL",
  "INVALID_URI",
  "INVALID_NAME",
  "PERMISSION_DENIED",
  "MISSING_DOCUMENT",
  "NOT_A_DIRECTORY",
  "NOT_A_FILE",
  "FILE_EXISTS",
  "FILE_TOO_LARGE",
  "CANCELLED",
  "PROVIDER_ERROR",
  "PICKER_ALREADY_ACTIVE",
  "INVALID_ARGUMENT",
  "INVALID_OPERATION_ID",
  "OPERATION_ALREADY_ACTIVE",
  "NO_ACTIVITY_HANDLER",
  "OAUTH_LIVE_DISABLED",
  "OAUTH_INVALID_CONFIG",
  "OAUTH_ALREADY_IN_PROGRESS",
  "OAUTH_NO_PENDING_SESSION",
  "OAUTH_SESSION_EXPIRED",
  "OAUTH_CANCELLED",
  "OAUTH_PROVIDER_ERROR",
  "OAUTH_INVALID_CALLBACK",
  "OAUTH_STATE_MISMATCH",
  "OAUTH_MISSING_CODE",
  "OAUTH_MISSING_STATE",
  "OAUTH_STORAGE_ERROR",
  "OAUTH_INVALID_RESPONSE",
  "OAUTH_BROWSER_LAUNCH_FAILED",
  "IO_ERROR",
]);

/**
 * Maps a raw Capacitor plugin rejection into a predictable typed error so
 * React error boundaries and StatusBar handlers always receive consistent
 * `name`, `code`, `capability`, and `message` fields.
 */
export function deserializeNativeError(
  err: unknown,
  fallbackCapability: string,
  fallbackButlerMethod?: string
): Error {
  if (
    err instanceof NativeBridgeError ||
    err instanceof ButlerUnavailableError ||
    err instanceof ButlerRpcError ||
    err instanceof UnsupportedInBrowserError
  ) {
    return err;
  }

  const raw = err as {
    code?: unknown;
    message?: unknown;
    data?: {
      code?: unknown;
      capability?: unknown;
      message?: unknown;
      rpcCode?: unknown;
      data?: unknown;
    };
  };

  const rawCode =
    typeof raw?.data?.code === "string"
      ? raw.data.code
      : typeof raw?.code === "string"
      ? raw.code
      : "";
  const code: NativeBridgeErrorCode = KNOWN_CODES.has(
    rawCode as NativeBridgeErrorCode
  )
    ? (rawCode as NativeBridgeErrorCode)
    : "IO_ERROR";

  const capability =
    typeof raw?.data?.capability === "string"
      ? raw.data.capability
      : fallbackCapability;

  const message =
    typeof raw?.data?.message === "string" && raw.data.message.length > 0
      ? raw.data.message
      : typeof raw?.message === "string" && raw.message.length > 0
      ? raw.message
      : `Native bridge call "${capability}" failed.`;

  if (code === "BUTLER_UNAVAILABLE") {
    return new ButlerUnavailableError(
      fallbackButlerMethod || capability.replace(/^butlerd\./, ""),
      message
    );
  }

  if (code === "BUTLER_RPC_ERROR") {
    const rpcCode =
      typeof raw?.data?.rpcCode === "number" ? raw.data.rpcCode : -1;
    let parsedData: unknown = raw?.data?.data;
    if (typeof parsedData === "string") {
      try {
        parsedData = JSON.parse(parsedData);
      } catch {
        // Keep raw string.
      }
    }
    return new ButlerRpcError(
      fallbackButlerMethod || capability.replace(/^butlerd\./, ""),
      rpcCode,
      message,
      parsedData
    );
  }

  return new NativeBridgeError(code, capability, message);
}
