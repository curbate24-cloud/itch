import { actions } from "common/actions";
import * as messages from "common/butlerd/messages";
import { ambientTab, urlForGame } from "common/util/navigation";
import React from "react";
import Button from "renderer/basics/Button";
import ErrorState from "renderer/basics/ErrorState";
import FiltersContainer from "renderer/basics/FiltersContainer";
import { dispatchTabEvolve } from "renderer/helpers/tab-utils";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useButlerd } from "renderer/hooks/useButlerd";
import { useTab } from "renderer/hooks/useTab";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";

import { isHtmlUpload } from "web/html-game";

/**
 * Android override for `src/renderer/pages/CavePage.tsx`.
 *
 * Launches HTML5 caves immediately via `actions.queueLaunch({ cave })` (matching
 * desktop's CavePage behavior). Non-HTML5 desktop binaries navigate to the game
 * page where the user can inspect status, files, update, export, or uninstall.
 */
const AndroidCaveRedirect = ({ caveId }: { caveId: string }) => {
  const tab = useTab();
  const dispatch = useAppDispatch();

  const { loading, error, result } = useButlerd(
    messages.FetchCave,
    { caveId },
    {
      onResult: ({ cave }) => {
        if (cave?.game?.id) {
          if (isHtmlUpload(cave.upload)) {
            dispatch(actions.queueLaunch({ cave }));
          }
          dispatchTabEvolve(
            { tab, dispatch },
            {
              replace: true,
              url: urlForGame(cave.game.id),
              resource: `games/${cave.game.id}`,
            }
          );
        }
      },
    }
  );

  if (error) {
    return (
      <Page>
        <ErrorState error={error} />
      </Page>
    );
  }

  if (!loading && !result?.cave?.game?.id) {
    return (
      <Page>
        <div className="android-game-page">
          <section className="android-panel">
            <strong>Installed game not found</strong>
            <p className="android-muted">
              This installed entry could not be loaded from Butler.
            </p>
            <div className="android-game-actions">
              <Button
                icon="list"
                onClick={() =>
                  dispatch(
                    actions.navigate({
                      wind: "root",
                      url: "itch://library/installed",
                    })
                  )
                }
              >
                Back to Installed Games
              </Button>
            </div>
          </section>
        </div>
      </Page>
    );
  }

  return (
    <Page>
      <FiltersContainer loading={loading} />
    </Page>
  );
};

const CavePage = (_props: MeatProps) => {
  const tab = useTab();
  const caveId = useAppSelector(
    (rs) => ambientTab(rs, { tab }).location?.firstPathElement
  );

  if (!caveId) {
    return <ErrorState error={new Error("Missing cave id in URL")} />;
  }
  return <AndroidCaveRedirect caveId={caveId} />;
};

export default CavePage;
