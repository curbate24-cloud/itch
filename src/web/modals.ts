import { prepModals } from "common/modals";
import uuid from "common/util/uuid";

/**
 * Shared modal definitions prepared with `common/util/uuid` so web reactors
 * work identically in both the esbuild browser bundle and Node unit tests
 * without importing `renderer/*`.
 */
const modals = prepModals(uuid);
export default modals;
