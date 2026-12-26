import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { saf } from "./bridge";
import {
  deserializeNativeError,
  NativeBridgeError,
  UnsupportedInBrowserError,
} from "./errors";
import {
  mapSelectResultToFilePaths,
  type SafDirectoryInfo,
  type SafSelectDirectoryResult,
} from "./native-bridge";

const sampleDirectory: SafDirectoryInfo = {
  uri: "content://com.android.externalstorage.documents/tree/primary%3AGames",
  displayName: "Games",
  authority: "com.android.externalstorage.documents",
  hasPersistedRead: true,
  hasPersistedWrite: true,
  persistedAtMs: 1735200000000,
  exists: true,
  isDirectory: true,
  canRead: true,
  canWrite: true,
  accessible: true,
  status: "valid",
  errorCode: null,
  errorMessage: null,
};

describe("SAF bridge browser fallback", () => {
  it("selectDirectory rejects with UnsupportedInBrowserError in non-Android environment", async () => {
    await assert.rejects(
      () => saf.selectDirectory(),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.code, "UNSUPPORTED_IN_BROWSER");
        assert.equal(err.capability, "saf.selectDirectory");
        return true;
      }
    );
  });

  it("getSelectedDirectories rejects with UnsupportedInBrowserError", async () => {
    await assert.rejects(
      () => saf.getSelectedDirectories(),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.code, "UNSUPPORTED_IN_BROWSER");
        assert.equal(err.capability, "saf.getSelectedDirectories");
        return true;
      }
    );
  });

  it("validateDirectory rejects with UnsupportedInBrowserError", async () => {
    await assert.rejects(
      () => saf.validateDirectory(sampleDirectory.uri),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.code, "UNSUPPORTED_IN_BROWSER");
        assert.equal(err.capability, "saf.validateDirectory");
        return true;
      }
    );
  });

  it("releaseDirectoryPermission rejects with UnsupportedInBrowserError", async () => {
    await assert.rejects(
      () => saf.releaseDirectoryPermission(sampleDirectory.uri),
      (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.code, "UNSUPPORTED_IN_BROWSER");
        assert.equal(err.capability, "saf.releaseDirectoryPermission");
        return true;
      }
    );
  });
});

describe("SAF error deserialization", () => {
  const safCodes = [
    "INVALID_URI",
    "PERMISSION_DENIED",
    "MISSING_DOCUMENT",
    "NOT_A_DIRECTORY",
    "PROVIDER_ERROR",
    "PICKER_ALREADY_ACTIVE",
  ] as const;

  for (const code of safCodes) {
    it(`maps ${code} into NativeBridgeError`, () => {
      const err = deserializeNativeError(
        {
          code,
          data: {
            code,
            capability: "saf.validateDirectory",
            message: `Error: ${code}`,
          },
        },
        "saf.fallback"
      );

      assert.ok(err instanceof NativeBridgeError);
      assert.equal(err.code, code);
      assert.equal(err.capability, "saf.validateDirectory");
      assert.equal(err.message, `Error: ${code}`);
    });
  }
});

describe("mapSelectResultToFilePaths", () => {
  it("returns [uri] when status is selected with directory", () => {
    const result: SafSelectDirectoryResult = {
      status: "selected",
      directory: sampleDirectory,
      code: null,
      message: null,
    };
    assert.deepEqual(mapSelectResultToFilePaths(result), [sampleDirectory.uri]);
  });

  it("returns [] when status is cancelled", () => {
    const result: SafSelectDirectoryResult = {
      status: "cancelled",
      directory: null,
      code: null,
      message: "Cancelled",
    };
    assert.deepEqual(mapSelectResultToFilePaths(result), []);
  });

  it("throws PERMISSION_DENIED on permission_denied status", () => {
    const result: SafSelectDirectoryResult = {
      status: "permission_denied",
      directory: null,
      code: null,
      message: "Access refused",
    };
    assert.throws(
      () => mapSelectResultToFilePaths(result),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "PERMISSION_DENIED");
        assert.equal(err.capability, "electron.showOpenDialog");
        return true;
      }
    );
  });

  it("preserves specific error codes on provider_error", () => {
    const result: SafSelectDirectoryResult = {
      status: "provider_error",
      directory: null,
      code: "PICKER_ALREADY_ACTIVE",
      message: "Picker already open",
    };
    assert.throws(
      () => mapSelectResultToFilePaths(result),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "PICKER_ALREADY_ACTIVE");
        assert.equal(err.message, "Picker already open");
        return true;
      }
    );
  });

  it("throws PROVIDER_ERROR if selected result is missing directory", () => {
    const result: SafSelectDirectoryResult = {
      status: "selected",
      directory: null,
      code: null,
      message: null,
    };
    assert.throws(
      () => mapSelectResultToFilePaths(result),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "PROVIDER_ERROR");
        return true;
      }
    );
  });
});
