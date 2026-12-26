import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { saf } from "./bridge";
import {
  deserializeNativeError,
  NativeBridgeError,
  UnsupportedInBrowserError,
} from "./errors";
import {
  createSafFileOpsBridge,
  createSafValidateDirectory,
  mapSelectResultToFilePaths,
  type SafDirectoryInfo,
  type SafFileEntry,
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

const sampleFile: SafFileEntry = {
  uri: "content://com.android.externalstorage.documents/tree/primary%3AGames/document/primary%3AGames%2Ftest.txt",
  name: "test.txt",
  mimeType: "text/plain",
  isDirectory: false,
  sizeBytes: 128,
  lastModifiedMs: 1735200001000,
  canRead: true,
  canWrite: true,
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
    "IO_ERROR",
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

describe("SAF file operations browser fallback", () => {
  const cases: Array<{
    name: string;
    capability?: string;
    run: () => Promise<unknown>;
  }> = [
    {
      name: "saf.listFiles",
      run: () => saf.listFiles({ treeUri: sampleDirectory.uri }),
    },
    {
      name: "saf.createFile",
      run: () => saf.createFile({ treeUri: sampleDirectory.uri, name: "a.txt" }),
    },
    {
      name: "saf.writeUtf8",
      run: () =>
        saf.writeUtf8({
          treeUri: sampleDirectory.uri,
          fileUri: sampleFile.uri,
          content: "hello",
        }),
    },
    {
      name: "saf.readUtf8",
      run: () =>
        saf.readUtf8({
          treeUri: sampleDirectory.uri,
          fileUri: sampleFile.uri,
        }),
    },
    {
      name: "saf.copyFile",
      run: () =>
        saf.copyFile({
          treeUri: sampleDirectory.uri,
          sourceFileUri: sampleFile.uri,
          destinationName: "copy.txt",
        }),
    },
    {
      name: "saf.deleteFile",
      run: () =>
        saf.deleteFile({
          treeUri: sampleDirectory.uri,
          fileUri: sampleFile.uri,
        }),
    },
    {
      name: "saf.cancelSafOperation",
      capability: "saf.cancelOperation",
      run: () => saf.cancelSafOperation({ operationId: "op-1" }),
    },
  ];

  for (const tc of cases) {
    const expectedCapability = tc.capability ?? tc.name;
    it(`${tc.name} rejects with UnsupportedInBrowserError`, async () => {
      await assert.rejects(tc.run, (err: unknown) => {
        assert.ok(err instanceof UnsupportedInBrowserError);
        assert.equal(err.code, "UNSUPPORTED_IN_BROWSER");
        assert.equal(err.capability, expectedCapability);
        return true;
      });
    });
  }
});

describe("createSafFileOpsBridge", () => {
  it("forwards exact arguments and omits undefined optional fields", async () => {
    const calls: Array<{ method: string; args: unknown }> = [];
    const wrapper = createSafFileOpsBridge({
      listFiles: async (opts) => {
        calls.push({ method: "listFiles", args: opts });
        return { ok: true, files: [sampleFile], errorCode: null, errorMessage: null };
      },
      createFile: async (opts) => {
        calls.push({ method: "createFile", args: opts });
        return { ok: true, file: sampleFile, errorCode: null, errorMessage: null };
      },
      writeUtf8: async (opts) => {
        calls.push({ method: "writeUtf8", args: opts });
        return {
          ok: true,
          uri: sampleFile.uri,
          bytesWritten: 0,
          sha256: "e3b0c442",
          errorCode: null,
          errorMessage: null,
        };
      },
      readUtf8: async (opts) => {
        calls.push({ method: "readUtf8", args: opts });
        return {
          ok: true,
          uri: sampleFile.uri,
          content: "hello",
          bytesRead: 5,
          sha256: "abc",
          errorCode: null,
          errorMessage: null,
        };
      },
      copyFile: async (opts) => {
        calls.push({ method: "copyFile", args: opts });
        return {
          ok: true,
          status: "ok",
          sourceUri: sampleFile.uri,
          destination: sampleFile,
          bytesCopied: 128,
          sha256: "def",
          partialCleanedUp: null,
          errorCode: null,
          errorMessage: null,
        };
      },
      deleteFile: async (opts) => {
        calls.push({ method: "deleteFile", args: opts });
        return {
          ok: true,
          uri: sampleFile.uri,
          deleted: true,
          errorCode: null,
          errorMessage: null,
        };
      },
      cancelSafOperation: async (opts) => {
        calls.push({ method: "cancelSafOperation", args: opts });
        return { cancelled: true, operationId: opts.operationId };
      },
    });

    const listed = await wrapper.listFiles({ treeUri: sampleDirectory.uri });
    assert.equal(listed.ok, true);
    assert.deepEqual(listed.files, [sampleFile]);

    await wrapper.createFile({ treeUri: sampleDirectory.uri, name: "a.txt" });
    await wrapper.createFile({
      treeUri: sampleDirectory.uri,
      name: "b.bin",
      mimeType: "application/octet-stream",
    });

    // Empty string content must be forwarded verbatim
    await wrapper.writeUtf8({
      treeUri: sampleDirectory.uri,
      fileUri: sampleFile.uri,
      content: "",
    });

    await wrapper.readUtf8({
      treeUri: sampleDirectory.uri,
      fileUri: sampleFile.uri,
    });
    await wrapper.readUtf8({
      treeUri: sampleDirectory.uri,
      fileUri: sampleFile.uri,
      maxBytes: 4096,
      operationId: "read-1",
    });

    await wrapper.copyFile({
      treeUri: sampleDirectory.uri,
      sourceFileUri: sampleFile.uri,
      destinationName: "copy-default.bin",
    });
    await wrapper.copyFile({
      treeUri: sampleDirectory.uri,
      sourceFileUri: sampleFile.uri,
      destinationName: "copy-full.bin",
      mimeType: "application/octet-stream",
      bufferSize: 1024,
      expectedSha256: "abc123",
      operationId: "copy-1",
    });

    const deleted = await wrapper.deleteFile({
      treeUri: sampleDirectory.uri,
      fileUri: sampleFile.uri,
    });
    assert.equal(deleted.deleted, true);

    const cancelled = await wrapper.cancelSafOperation({
      operationId: "copy-1",
    });
    assert.deepEqual(cancelled, { cancelled: true, operationId: "copy-1" });

    assert.deepEqual(calls, [
      { method: "listFiles", args: { treeUri: sampleDirectory.uri } },
      {
        method: "createFile",
        args: { treeUri: sampleDirectory.uri, name: "a.txt" },
      },
      {
        method: "createFile",
        args: {
          treeUri: sampleDirectory.uri,
          name: "b.bin",
          mimeType: "application/octet-stream",
        },
      },
      {
        method: "writeUtf8",
        args: {
          treeUri: sampleDirectory.uri,
          fileUri: sampleFile.uri,
          content: "",
        },
      },
      {
        method: "readUtf8",
        args: { treeUri: sampleDirectory.uri, fileUri: sampleFile.uri },
      },
      {
        method: "readUtf8",
        args: {
          treeUri: sampleDirectory.uri,
          fileUri: sampleFile.uri,
          maxBytes: 4096,
          operationId: "read-1",
        },
      },
      {
        method: "copyFile",
        args: {
          treeUri: sampleDirectory.uri,
          sourceFileUri: sampleFile.uri,
          destinationName: "copy-default.bin",
        },
      },
      {
        method: "copyFile",
        args: {
          treeUri: sampleDirectory.uri,
          sourceFileUri: sampleFile.uri,
          destinationName: "copy-full.bin",
          mimeType: "application/octet-stream",
          bufferSize: 1024,
          expectedSha256: "abc123",
          operationId: "copy-1",
        },
      },
      {
        method: "deleteFile",
        args: { treeUri: sampleDirectory.uri, fileUri: sampleFile.uri },
      },
      { method: "cancelSafOperation", args: { operationId: "copy-1" } },
    ]);
  });

  it("preserves structured native error/cancellation results verbatim", async () => {
    const wrapper = createSafFileOpsBridge({
      copyFile: async () => ({
        ok: false,
        status: "cancelled",
        sourceUri: sampleFile.uri,
        destination: null,
        bytesCopied: 65536,
        sha256: null,
        partialCleanedUp: true,
        errorCode: "CANCELLED",
        errorMessage: "Streaming copy cancelled.",
      }),
      readUtf8: async () => ({
        ok: false,
        uri: sampleFile.uri,
        content: null,
        bytesRead: 0,
        sha256: null,
        errorCode: "OPERATION_ALREADY_ACTIVE",
        errorMessage: "A SAF operation with this operationId is already active.",
      }),
    });

    const copyRes = await wrapper.copyFile({
      treeUri: sampleDirectory.uri,
      sourceFileUri: sampleFile.uri,
      destinationName: "out.bin",
      operationId: "op-c",
    });
    assert.equal(copyRes.ok, false);
    assert.equal(copyRes.status, "cancelled");
    assert.equal(copyRes.partialCleanedUp, true);
    assert.equal(copyRes.errorCode, "CANCELLED");

    const dupRes = await wrapper.readUtf8({
      treeUri: sampleDirectory.uri,
      fileUri: sampleFile.uri,
      operationId: "op-dup",
    });
    assert.equal(dupRes.ok, false);
    assert.equal(dupRes.errorCode, "OPERATION_ALREADY_ACTIVE");
  });

  it("rejects with NOT_IMPLEMENTED when native plugin methods are missing", async () => {
    const wrapper = createSafFileOpsBridge({});
    await assert.rejects(
      () => wrapper.listFiles({ treeUri: sampleDirectory.uri }),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "NOT_IMPLEMENTED");
        assert.equal(err.capability, "saf.listFiles");
        return true;
      }
    );
    await assert.rejects(
      () => wrapper.cancelSafOperation({ operationId: "op-1" }),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "NOT_IMPLEMENTED");
        assert.equal(err.capability, "saf.cancelOperation");
        return true;
      }
    );
  });

  it("deserializes native plugin rejections into typed NativeBridgeError", async () => {
    const wrapper = createSafFileOpsBridge({
      cancelSafOperation: async () => {
        throw {
          code: "INVALID_OPERATION_ID",
          data: {
            code: "INVALID_OPERATION_ID",
            capability: "saf.cancelOperation",
            message: "Missing or invalid operationId for cancelSafOperation.",
          },
        };
      },
    });

    await assert.rejects(
      () => wrapper.cancelSafOperation({ operationId: "" }),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "INVALID_OPERATION_ID");
        assert.equal(err.capability, "saf.cancelOperation");
        return true;
      }
    );
  });
});

describe("createSafValidateDirectory", () => {
  it("forwards a valid persisted tree URI string unchanged as { uri }", async () => {
    const persistedUri =
      "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio";
    const received: Array<{ uri: string }> = [];

    const validateDirectory = createSafValidateDirectory({
      validateDirectory: async (options) => {
        received.push(options);
        return {
          valid: true,
          status: "valid",
          uri: options.uri,
          displayName: "Itchio",
          authority: "com.android.externalstorage.documents",
          hasPersistedRead: true,
          hasPersistedWrite: true,
          persistedAtMs: 1735200000000,
          exists: true,
          isDirectory: true,
          canRead: true,
          canWrite: true,
          errorCode: null,
          errorMessage: null,
        };
      },
    });

    const result = await validateDirectory(persistedUri);
    assert.deepEqual(received, [{ uri: persistedUri }]);
    assert.equal(result.valid, true);
    assert.equal(result.status, "valid");
    assert.equal(result.uri, persistedUri);
  });

  it("rejects non-string arguments such as { treeUri } with INVALID_ARGUMENT", async () => {
    let called = false;
    const validateDirectory = createSafValidateDirectory({
      validateDirectory: async () => {
        called = true;
        throw new Error("Should not be called with non-string URI");
      },
    });

    await assert.rejects(
      () =>
        validateDirectory({
          treeUri:
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio",
        } as unknown as string),
      (err: unknown) => {
        assert.ok(err instanceof NativeBridgeError);
        assert.equal(err.code, "INVALID_ARGUMENT");
        assert.equal(err.capability, "saf.validateDirectory");
        return true;
      }
    );
    assert.equal(called, false);
  });
});
