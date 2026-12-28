import React, { useCallback, useEffect, useState } from "react";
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
import {
  DEFAULT_ITCH_HOME_URL,
  ITCH_QUICK_LINKS,
  normalizeItchBrowserUrl,
  openItchInAppBrowser,
} from "web/in-app-browser";
import { isAndroidNative } from "web/native-bridge";
import { sanitizeUserErrorMessage } from "web/reactors/downloads";

/**
 * Android/Web replacement for `src/renderer/pages/BrowserPage/index.tsx`.
 *
 * Launches the isolated, hardened native Android `ItchBrowserActivity` so users
 * can browse `https://itch.io` and individual game pages inside the app without
 * exposing Capacitor or Android JS bridges to arbitrary web content.
 */
const BrowserPage = ({ visible }: MeatProps) => {
  const tab = useTab();
  const dispatch = useAppDispatch();
  const nativeAndroid = isAndroidNative();
  const sleepy = useAppSelector((rs) => ambientTab(rs, { tab }).sleepy);
  const routeUrl = useAppSelector(
    (rs) => ambientTab(rs, { tab }).location?.url
  );

  const initialUrl =
    routeUrl && /^https?:\/\//i.test(routeUrl)
      ? normalizeItchBrowserUrl(routeUrl) ?? DEFAULT_ITCH_HOME_URL
      : DEFAULT_ITCH_HOME_URL;

  const [address, setAddress] = useState(initialUrl);
  const [opening, setOpening] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [selectedGame, setSelectedGame] = useState<{
    url: string;
    openInstallHint: boolean;
  } | null>(null);

  useEffect(() => {
    if (routeUrl && /^https?:\/\//i.test(routeUrl)) {
      const normalized = normalizeItchBrowserUrl(routeUrl);
      if (normalized) {
        setAddress(normalized);
      }
    }
  }, [routeUrl]);

  const launchBrowser = useCallback(
    async (targetUrl: string) => {
      setError(null);
      setSelectedGame(null);
      const normalized = normalizeItchBrowserUrl(targetUrl);
      if (!normalized) {
        setError(
          "Only https:// itch.io addresses can open in the in-app browser."
        );
        return;
      }
      setAddress(normalized);

      if (!nativeAndroid) {
        dispatch(actions.openInExternalBrowser({ url: normalized }));
        return;
      }

      setOpening(true);
      try {
        const result = await openItchInAppBrowser(normalized);
        if (result.selectedGameUrl) {
          setSelectedGame({
            url: result.selectedGameUrl,
            openInstallHint: result.openInstallHint,
          });
          setAddress(result.selectedGameUrl);
          dispatch(
            actions.statusMessage({
              message: result.openInstallHint
                ? "Game download selected. Open the game in your library or view its page to install."
                : `Selected game page: ${result.selectedGameUrl}`,
            })
          );
        }
      } catch (err: any) {
        setError(
          sanitizeUserErrorMessage(
            err,
            "Could not open the in-app itch.io browser."
          )
        );
      } finally {
        setOpening(false);
      }
    },
    [dispatch, nativeAndroid]
  );

  const canExternal = Boolean(routeUrl && /^https?:\/\//i.test(routeUrl));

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
              <Icon icon="earth" /> In-App itch.io Browser
            </strong>
            {canExternal && routeUrl ? (
              <Button
                icon="open"
                onClick={() =>
                  dispatch(actions.openInExternalBrowser({ url: routeUrl }))
                }
              >
                External
              </Button>
            ) : null}
          </div>

          <form
            className="android-browser-form"
            onSubmit={(e) => {
              e.preventDefault();
              void launchBrowser(address);
            }}
          >
            <input
              type="url"
              className="android-browser-input"
              aria-label="itch.io page URL"
              placeholder="https://itch.io/"
              value={address}
              onChange={(e) => setAddress(e.target.value)}
            />
            <Button
              primary
              type="submit"
              icon="earth"
              disabled={opening}
            >
              {opening ? "Opening…" : "Browse"}
            </Button>
          </form>

          {error ? <p className="android-error-text">{error}</p> : null}

          <p className="android-note">
            {nativeAndroid
              ? "Opens itch.io and game pages in an isolated in-app browser with back, forward, reload, and error retry. External non-itch.io links open outside the app."
              : "In desktop web mode, itch.io links open in a new browser tab. On Android, they open inside the isolated in-app browser."}
          </p>

          <div className="android-browser-quicklinks">
            {ITCH_QUICK_LINKS.map((link) => (
              <Button
                key={link.id}
                icon={link.icon}
                disabled={opening}
                onClick={() => void launchBrowser(link.url)}
              >
                {link.label}
              </Button>
            ))}
          </div>
        </section>

        {selectedGame ? (
          <section className="android-panel android-panel-active">
            <div className="android-panel-header">
              <strong>
                <Icon icon="checkmark" /> Game page selected
              </strong>
              <Button
                icon="cross"
                onClick={() => setSelectedGame(null)}
              >
                Dismiss
              </Button>
            </div>
            <div className="android-path-box">{selectedGame.url}</div>
            <p className="android-muted">
              {selectedGame.openInstallHint
                ? "To download and verify files with Butler, find this game in your Library or reopen it in the in-app browser."
                : "You returned from this itch.io game page. Reopen it anytime or jump to your Library to manage owned games."}
            </p>
            <div className="android-game-actions">
              <Button
                primary
                icon="earth"
                onClick={() => void launchBrowser(selectedGame.url)}
              >
                Reopen in App
              </Button>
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
                icon="open"
                onClick={() =>
                  dispatch(
                    actions.openInExternalBrowser({ url: selectedGame.url })
                  )
                }
              >
                Open Externally
              </Button>
            </div>
          </section>
        ) : null}

        <section className="android-panel">
          <div className="android-panel-header">
            <strong>App Shortcuts</strong>
          </div>
          <div className="android-game-actions">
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
