import classNames from "classnames";
import { actions } from "common/actions";
import { asError } from "common/butlerd/errors";
import * as messages from "common/butlerd/messages";
import {
  InstallGetUploads,
  InstallLocationSummary,
  InstallPlanInfo,
  InstallPlanUpload,
  Upload,
} from "common/butlerd/messages";
import { doAsync } from "common/helpers/doAsync";
import { formatError, getInstallPlanInfoError } from "common/format/errors";
import { fileSize } from "common/format/filesize";
import { formatUploadTitle } from "common/format/upload";
import { ModalWidgetProps } from "common/modals";
import { PlanInstallParams, PlanInstallResponse } from "common/modals/types";
import { RootState } from "common/types";
import uuid from "common/util/uuid";
import { ambientWind } from "common/util/navigation";
import React, { useCallback, useEffect, useRef, useState } from "react";
import { useIntl } from "react-intl";
import { useStore } from "react-redux";
import Button from "renderer/basics/Button";
import Filler from "renderer/basics/Filler";
import Floater from "renderer/basics/Floater";
import Icon from "renderer/basics/Icon";
import { LoadingStateDiv } from "renderer/basics/LoadingState";
import { ModalButtons } from "renderer/basics/modal-styles";
import SimpleSelect from "renderer/basics/SimpleSelect";
import { rcall } from "renderer/butlerd/rcall";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useWatcher } from "renderer/hooks/useWatcher";
import modals from "renderer/modals";
import InstallLocationOptionComponent, {
  InstallLocationOption,
  InstallLocationOptionAdd,
} from "renderer/modal-widgets/PlanInstall/InstallLocationOptionComponent";
import UploadOptionComponent, {
  UploadOption,
} from "renderer/modal-widgets/PlanInstall/UploadOptionComponent";
import styles from "renderer/modal-widgets/PlanInstall/PlanInstall.module.css";
import { ModalWidgetDiv } from "renderer/modal-widgets/styles";
import { FilterSpacer } from "renderer/pages/common/SortsAndFilters";
import StandardGameCover from "renderer/pages/common/StandardGameCover";
import StandardGameDesc from "renderer/pages/common/StandardGameDesc";
import { Box, BoxInner } from "renderer/pages/PageStyles/boxes";
import shared from "renderer/shared.module.css";
import { T, TString, _ } from "renderer/t";
import {
  APP_PRIVATE_DESTINATION_ID,
  clearAutoExportJob,
  enqueueAutoSafExport,
  getPreferredInstallDestination,
  setPreferredInstallDestination,
} from "web/auto-saf-export";
import { downloads, type AndroidStorageInfo } from "web/bridge";
import {
  classifyUploadForAndroid,
  groupUploadsForInstallDialog,
} from "web/html-game";
import { queueAndroidGameInstall } from "web/reactors/downloads";
import {
  isValidSafContentUri,
  listSafLocations,
  type SafLocationEntry,
} from "web/saf-locations";

import {
  buildAndroidPlanDestinations,
  type AndroidPlanDestination,
} from "web/plan-install-helpers";
export { buildAndroidPlanDestinations, type AndroidPlanDestination };

const OtherDownloadsHeader = "header:other-downloads";

function uploadToOption(u: Upload, incompatible?: boolean): UploadOption {
  return {
    label: `${formatUploadTitle(u)} ${u.size > 0 ? fileSize(u.size) : ""}`,
    value: u.id,
    upload: u,
    incompatible,
  };
}

const ComputingSpace = () => (
  <LoadingStateDiv>
    {T(_("plan_install.computing_space_requirements"))}
    <FilterSpacer />
    <Floater />
  </LoadingStateDiv>
);

const Sizes = ({
  requiredSpace,
  freeSpace,
  isEstimated,
}: {
  requiredSpace: number;
  freeSpace: number;
  isEstimated?: boolean;
}) => {
  const haveEnoughSpace =
    requiredSpace >= 0 && freeSpace >= 0 ? requiredSpace <= freeSpace : true;
  return (
    <table className={styles.sizes}>
      <tbody>
        <tr>
          <td className={styles.sizeLabel}>
            {T(_("plan_install.disk_space_required"))}
          </td>
          <td>
            <strong>
              {requiredSpace > 0
                ? `${isEstimated ? "~" : ""}${fileSize(requiredSpace)}`
                : "?"}
            </strong>
          </td>
        </tr>
        <tr>
          <td className={styles.sizeLabel}>
            {T(_("plan_install.disk_space_available"))}
          </td>
          <td className={classNames(!haveEnoughSpace && styles.low)}>
            <strong>{freeSpace >= 0 ? fileSize(freeSpace) : "?"}</strong>
            {haveEnoughSpace ? (
              <Icon className={styles.diskSpaceIcon} icon="checkmark" />
            ) : (
              <Icon className={styles.diskSpaceIcon} icon="warning" />
            )}
          </td>
        </tr>
      </tbody>
    </table>
  );
};

type Props = ModalWidgetProps<PlanInstallParams, PlanInstallResponse>;

/**
 * Android adaptation of the official desktop `PlanInstall` modal dialog.
 *
 * Reuses the exact upstream layout, components, and CSS (`PlanInstall.module.css`,
 * `StandardGameCover`, `StandardGameDesc`, `SimpleSelect`, `UploadOptionComponent`,
 * `InstallLocationOptionComponent`, `ModalButtons`).
 *
 * Adapts only Android-specific location/install mechanics:
 * - Shows app-private Butler POSIX storage plus persisted SAF folders (`+ Add location`).
 * - Never passes SAF `content://` URIs to Butler; downloads & verifies internally,
 *   then automatically exports the complete installed directory to the chosen SAF folder.
 */
const PlanInstall = ({ modal }: Props) => {
  const dispatch = useAppDispatch();
  const intl = useIntl();
  const store = useStore<RootState>();
  const profileId = useAppSelector((rs) => rs.profile.profile?.id);

  const [busy, setBusy] = useState(true);
  const [infoBusy, setInfoBusy] = useState(false);
  const [game, setGame] = useState(modal.widgetParams.game);
  const [primaryUploads, setPrimaryUploads] = useState<Upload[]>([]);
  const [otherUploads, setOtherUploads] = useState<Upload[]>([]);
  const [info, setInfo] = useState<InstallPlanInfo>();
  const [error, setError] = useState<Error>();
  const [locationsError, setLocationsError] = useState<Error>();
  const [storageInfo, setStorageInfo] = useState<AndroidStorageInfo | null>(
    null
  );
  const [destinations, setDestinations] = useState<AndroidPlanDestination[]>(
    () => buildAndroidPlanDestinations(null, [])
  );
  const [pickedUploadId, setPickedUploadId] = useState<number>();
  const [pickedDestinationId, setPickedDestinationId] = useState<string>(
    APP_PRIVATE_DESTINATION_ID
  );
  const planRequestId = useRef<string>();

  const cancelPlanRequest = () => {
    if (planRequestId.current) {
      rcall(messages.InstallCancel, { id: planRequestId.current }).catch(
        () => {}
      );
    }
  };

  const loadDestinations = useCallback(async () => {
    try {
      const [storage, safList] = await Promise.all([
        downloads.storageInfo().catch(() => null),
        listSafLocations().catch(() => [] as SafLocationEntry[]),
      ]);
      setStorageInfo(storage);
      const list = buildAndroidPlanDestinations(storage, safList);
      setDestinations(list);

      const preferred = getPreferredInstallDestination();
      const matched = list.find((d) => d.id === preferred);
      setPickedDestinationId(matched ? matched.id : APP_PRIVATE_DESTINATION_ID);
      setLocationsError(undefined);
    } catch (e) {
      setLocationsError(asError(e));
    }
  }, []);

  const loadPlanInfo = useCallback((uploadId: number) => {
    cancelPlanRequest();
    const requestId = uuid();
    planRequestId.current = requestId;
    setInfoBusy(true);
    setInfo(undefined);
    setError(undefined);

    doAsync(async () => {
      const superseded = () => planRequestId.current !== requestId;
      try {
        const res = await rcall(InstallPlanUpload, { uploadId, id: requestId });
        if (superseded()) {
          return;
        }
        setInfo(res.info);
        if (res.info?.error) {
          setError(getInstallPlanInfoError(res.info) ?? undefined);
        }
      } catch (e) {
        if (superseded()) {
          return;
        }
        // Keep the error non-blocking if upload archive size can still be shown honestly.
        setInfo(undefined);
        setError(undefined);
        console.warn("Install.PlanUpload failed:", asError(e));
      } finally {
        if (!superseded()) {
          planRequestId.current = undefined;
          setInfoBusy(false);
        }
      }
    });
  }, []);

  useWatcher((watcher) => {
    watcher.on(actions.installLocationsChanged, async () => {
      await loadDestinations();
    });
  });

  useEffect(() => {
    void loadDestinations();

    const { uploadId } = modal.widgetParams;
    let unmounted = false;
    doAsync(async () => {
      try {
        const res = await rcall(InstallGetUploads, {
          gameId: game.id,
          profileId,
        });
        if (unmounted) {
          return;
        }
        const grouped = groupUploadsForInstallDialog(
          res.uploads ?? [],
          res.incompatibleUploads ?? []
        );
        setGame(res.game);
        setPrimaryUploads(grouped.primary);
        setOtherUploads(grouped.other);

        const all = [...grouped.primary, ...grouped.other];
        const picked =
          (uploadId && all.find((u) => u.id === uploadId)?.id) ??
          grouped.primary[0]?.id ??
          grouped.other[0]?.id;
        setPickedUploadId(picked);
        setBusy(false);
        if (picked) {
          loadPlanInfo(picked);
        }
      } catch (e) {
        if (unmounted) {
          return;
        }
        setBusy(false);
        setError(asError(e));
      }
    });

    return () => {
      unmounted = true;
      cancelPlanRequest();
    };
  }, []);

  const allUploads = [...primaryUploads, ...otherUploads];
  const pickedUpload = allUploads.find((u) => u.id === pickedUploadId);
  const pickedClassification = pickedUpload
    ? classifyUploadForAndroid(pickedUpload)
    : null;
  const pickedIsIncompatible = Boolean(
    pickedClassification && !pickedClassification.compatibleWithAndroidPlayer
  );
  const pickedDestination =
    destinations.find((d) => d.id === pickedDestinationId) ?? destinations[0];

  const locationOptions: InstallLocationOption[] = destinations.map((dest) => ({
    label: dest.label,
    value: dest.id,
    location: dest.summary,
  }));
  locationOptions.push({
    label: _("preferences.install_location.add"),
    value: InstallLocationOptionAdd,
    location: null,
  });

  const uploadOptions: UploadOption[] = primaryUploads.map((u) =>
    uploadToOption(u, false)
  );
  if (otherUploads.length > 0) {
    if (uploadOptions.length > 0) {
      uploadOptions.push({
        value: OtherDownloadsHeader,
        label: _("plan_install.other_downloads"),
        isHeader: true,
      });
    }
    for (const u of otherUploads) {
      uploadOptions.push(uploadToOption(u, true));
    }
  }

  const requiredSpace =
    info?.diskUsage?.neededFreeSpace && info.diskUsage.neededFreeSpace > 0
      ? info.diskUsage.neededFreeSpace
      : pickedUpload?.size && pickedUpload.size > 0
      ? pickedUpload.size
      : -1;
  const isEstimated = !(
    info?.diskUsage?.neededFreeSpace && info.diskUsage.neededFreeSpace > 0
  );
  const freeSpace = storageInfo?.availableBytes ?? -1;

  const shownError =
    error ?? (destinations.length === 0 ? locationsError : undefined);
  const canInstall =
    !shownError &&
    !busy &&
    Boolean(pickedUpload) &&
    Boolean(pickedDestination) &&
    allUploads.length > 0;

  const close = () => {
    dispatch(actions.closeModal({ wind: modal.wind, id: modal.id }));
  };

  const showError = (err: unknown) => {
    dispatch(
      actions.openModal(
        modals.showError.make({
          wind: ambientWind(),
          title: ["prompt.install_error.title"],
          message: TString(intl, formatError(err)),
          widgetParams: {
            game,
            rawError: err,
            log: "",
          },
          buttons: ["ok"],
        })
      )
    );
  };

  const onInstallLocationChange = (item: InstallLocationOption) => {
    if (item.value === InstallLocationOptionAdd) {
      dispatch(actions.addInstallLocation({ wind: ambientWind() }));
      return;
    }
    setPickedDestinationId(item.value);
    setPreferredInstallDestination(item.value);
  };

  const onUploadChange = (item: UploadOption) => {
    const id = item.value;
    if (typeof id !== "number") {
      return;
    }
    setPickedUploadId(id);
    loadPlanInfo(id);
  };

  const onMoreActions = (ev: React.MouseEvent<HTMLButtonElement>) => {
    ev.preventDefault();
    dispatch(
      actions.openGameContextMenu({
        wind: ambientWind(),
        clientX: ev.clientX,
        clientY: ev.clientY,
        game,
      })
    );
  };

  const onInstall = () => {
    const upload = pickedUpload;
    const destination = pickedDestination;
    close();
    if (!upload || !destination) {
      return;
    }

    setPreferredInstallDestination(destination.id);
    if (destination.isSaf && destination.treeUri && isValidSafContentUri(destination.treeUri)) {
      enqueueAutoSafExport({
        gameId: game.id,
        gameTitle: game.title,
        treeUri: destination.treeUri,
        destinationLabel: destination.label,
      });
    } else {
      clearAutoExportJob(game.id);
    }

    // Always install via Butler using app-private POSIX storage (`android-default`).
    // When a SAF folder is picked, `Downloads.Drive.Finished` automatically exports
    // the verified directory to the selected SAF destination.
    doAsync(async () => {
      const outcome = await queueAndroidGameInstall(store, {
        game,
        upload,
        uploadId: upload.id,
        build: upload.build,
      });
      if (!outcome.ok && outcome.errorMessage) {
        showError(new Error(outcome.errorMessage));
      }
    });
  };

  return (
    <ModalWidgetDiv className={styles.planInstall}>
      <Box className={styles.game}>
        <BoxInner>
          <StandardGameCover game={game} disableLink />
          <FilterSpacer />
          <StandardGameDesc game={game} disableLink />
          <FilterSpacer />
        </BoxInner>
        <button
          type="button"
          className={classNames(shared.resetButton, styles.moreActions)}
          onClick={onMoreActions}
        >
          <Icon className={styles.moreActionsIcon} icon="more_vert" />
          {T(_("plan_install.more_actions"))}
        </button>
      </Box>

      <div className={styles.selectGroup}>
        <h3 className={styles.selectHeader}>
          {T(_("plan_install.select_upload"))}
        </h3>
        <SimpleSelect
          onChange={onUploadChange}
          value={uploadOptions.find((o) => o.value === pickedUploadId)}
          options={uploadOptions}
          OptionComponent={UploadOptionComponent}
          isLoading={busy}
        />
      </div>

      <div className={styles.selectGroup}>
        <h3 className={styles.selectHeader}>
          {T(_("plan_install.select_install_location"))}
        </h3>
        <SimpleSelect
          onChange={onInstallLocationChange}
          value={locationOptions.find((o) => o.value === pickedDestinationId)}
          options={locationOptions}
          OptionComponent={InstallLocationOptionComponent}
        />
      </div>

      <Filler />

      {busy ? (
        <ComputingSpace />
      ) : shownError ? (
        <div className={styles.error}>
          <div className={styles.errorMessage}>
            <Icon icon="error" /> {T(formatError(shownError))}
          </div>
          <div className={styles.errorButtons}>
            <Button
              label={T(["grid.item.view_details"])}
              onClick={() => showError(shownError)}
            />
          </div>
        </div>
      ) : allUploads.length === 0 ? (
        <div className={styles.error}>
          <div className={styles.errorMessage}>
            <Icon icon="error" /> {T(_("plan_install.no_available_downloads"))}
          </div>
        </div>
      ) : (
        <>
          {pickedIsIncompatible && pickedClassification?.warningLabel ? (
            <div className={styles.caution}>
              <Icon className={styles.cautionIcon} icon="warning" />
              <span>{pickedClassification.warningLabel}</span>
            </div>
          ) : null}
          {pickedDestination?.isSaf ? (
            <div className={styles.adoptHint}>
              Downloads and verifies in app-private storage, then automatically
              exports the complete game folder to your selected SAF location.
            </div>
          ) : null}
          {infoBusy ? (
            <ComputingSpace />
          ) : (
            <Sizes
              requiredSpace={requiredSpace}
              freeSpace={freeSpace}
              isEstimated={isEstimated}
            />
          )}
        </>
      )}

      <Filler />

      <ModalButtons>
        <Button onClick={close}>{T(["prompt.action.cancel"])}</Button>
        <Filler />
        <Button
          disabled={!canInstall}
          icon="install"
          primary={!pickedIsIncompatible}
          onClick={onInstall}
          id={canInstall ? "modal-install-now" : undefined}
        >
          {pickedIsIncompatible
            ? T(_("plan_install.install_anyway"))
            : T(["grid.item.install"])}
        </Button>
      </ModalButtons>
    </ModalWidgetDiv>
  );
};

export default PlanInstall;
