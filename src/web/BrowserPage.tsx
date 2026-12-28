import React from "react";
import Button from "renderer/basics/Button";
import Icon from "renderer/basics/Icon";
import BrowserBar from "renderer/pages/BrowserPage/BrowserBar";
import BrowserContext from "renderer/pages/BrowserPage/BrowserContext";
import Page from "renderer/pages/common/Page";
import { MeatProps } from "renderer/scenes/HubScene/Meats/types";
import { actions } from "common/actions";
import { ambientTab } from "common/util/navigation";
import { useAppDispatch, useAppSelector } from "renderer/hooks/redux";
import { useTab } from "renderer/hooks/useTab";

/**
 * Android/Web replacement for `src/renderer/pages/BrowserPage/index.tsx`.
 *
 * Clearly distinguishes the external itch.io web/store view from the native
 * Library/Management game view (`itch://games/:id`). Because Electron's
 * `<webview>` element does not exist in Android WebView/browsers, this view
 * avoids dumping users onto a dead-end screen by providing direct external
 * browser launch and working in-app navigation shortcuts.
 */
const BrowserPage = ({ visible }: MeatProps) => {
  const tab = useTab();
  const dispatch = useAppDispatch();
  const sleepy = useAppSelector((rs) => ambientTab(rs, { tab }).sleepy);
  const url = useAppSelector((rs) => ambientTab(rs, { tab }).location?.url);
  const canExternal = Boolean(url && /^https?:\/\//i.test(url));

  if (sleepy && !visible) {
    return null;
  }

  return (
    <Page>
      <BrowserBar />
      <div className="android-browser-page">
        <section className="android-panel">
          <div className="android-panel-header">
            <strong>
              <Icon icon="earth" /> Web Store Page
            </strong>
          </div>

          {url ? <div className="android-path-box">{url}</div> : null}

          <p className="android-muted">
            The embedded desktop web browser (&lt;webview&gt;) is not available
            on Android yet. Open this store page in your Android browser, or
            jump straight to your library, downloads, and storage settings.
          </p>

          <div className="android-game-actions">
            {canExternal && url ? (
              <Button
                primary
                icon="open"
                onClick={() =>
                  dispatch(actions.openInExternalBrowser({ url }))
                }
              >
                Open in Browser
              </Button>
            ) : null}
            <Button
              icon="heart-filled"
              onClick={() =>
                dispatch(
                  actions.navigate({
                    wind: "root",
                    url: "itch://library/owned",
                  })
                )
              }
            >
              My Library
            </Button>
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
              Installed
            </Button>
            <Button
              icon="download"
              onClick={() =>
                dispatch(
                  actions.navigate({
                    wind: "root",
                    url: "itch://downloads",
                  })
                )
              }
            >
              Downloads
            </Button>
            <Button
              icon="folder-open"
              onClick={() =>
                dispatch(
                  actions.navigate({
                    wind: "root",
                    url: "itch://locations",
                  })
                )
              }
            >
              Install Locations
            </Button>
          </div>
        </section>
      </div>
      <BrowserContext />
    </Page>
  );
};

export default BrowserPage;
