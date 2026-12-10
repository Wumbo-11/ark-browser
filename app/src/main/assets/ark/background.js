// Ark helper background page: the parts of the app's work that need extension APIs.
//  - "which sites have cookies?", used by fire mode to clear everything but fireproofed sites
//  - hidden elements: per-site CSS registered so it applies before a page draws its first frame
//  - the stylesheet for reading mode
(() => {
  let tries = 0;

  // ---------------------------------------------------------------- hidden elements
  //
  // The app sends the whole list ({ host: [selector, …] }) when it starts and whenever it changes. Each
  // site's selectors become a registered stylesheet matched on that site only, at document_start, as a user
  // sheet: WebExtension-native, so there is no script running per page and nothing ever flashes into view.
  let registered = [];
  let queue = Promise.resolve();
  const curtain = (rules) => {
    queue = queue.then(async () => {
      const old = registered; registered = [];
      for (const r of old) { try { await r.unregister(); } catch (e) {} }
      for (const host of Object.keys(rules || {})) {
        const list = (rules[host] || []).filter(s => typeof s === "string" && s && !/[{}]/.test(s));
        if (!list.length || !/^[a-z0-9.-]+$/i.test(host)) continue;
        // One rule per selector: a selector the engine rejects must not take the others down with it.
        const code = list.map(s => s + "{display:none!important}").join("\n");
        try {
          registered.push(await browser.contentScripts.register({
            matches: ["*://" + host + "/*", "*://*." + host + "/*"],
            css: [{ code }], runAt: "document_start", cssOrigin: "user",
          }));
        } catch (e) {}
      }
    });
  };

  // ---------------------------------------------------------------- reading mode
  //
  // A user sheet wins over anything the page declares, important or not, so the article looks the same on
  // every site. Colours and text size arrive as custom properties on #ark-reader.
  const READER_CSS = `
#ark-reader, #ark-reader * { all: revert !important; box-sizing: border-box !important; }
#ark-reader { position: fixed !important; inset: 0 !important; z-index: 2147483646 !important; display: block !important;
  overflow-x: hidden !important; overflow-y: auto !important; overscroll-behavior: contain !important; margin: 0 !important; padding: 0 !important;
  background: var(--ark-bg) !important; color: var(--ark-fg) !important;
  font: 400 calc(19px * var(--ark-size, 1))/1.7 Georgia, "Noto Serif", "Times New Roman", serif !important;
  -moz-text-size-adjust: none !important; text-size-adjust: none !important; word-wrap: break-word !important; }
#ark-reader .ark-page { display: block !important; max-width: 680px !important; margin: 0 auto !important; padding: 76px 22px 120px !important; }
#ark-reader .ark-site { display: block !important; margin: 0 0 10px !important; color: var(--ark-accent) !important;
  font: 600 13px/1.4 system-ui, sans-serif !important; letter-spacing: .06em !important; text-transform: uppercase !important; }
#ark-reader .ark-title { display: block !important; margin: 0 0 28px !important; color: var(--ark-fg) !important;
  font: 700 calc(30px * var(--ark-size, 1))/1.2 system-ui, sans-serif !important; letter-spacing: -.01em !important; }
#ark-reader .ark-body { display: block !important; }
#ark-reader p, #ark-reader ul, #ark-reader ol, #ark-reader blockquote, #ark-reader pre, #ark-reader table { margin: 0 0 1.15em !important; }
#ark-reader ul, #ark-reader ol { padding-left: 1.4em !important; }
#ark-reader li { margin: 0 0 .4em !important; }
#ark-reader h1, #ark-reader h2, #ark-reader h3, #ark-reader h4, #ark-reader h5, #ark-reader h6 {
  margin: 1.6em 0 .6em !important; font-family: system-ui, sans-serif !important; font-weight: 700 !important; line-height: 1.25 !important; color: var(--ark-fg) !important; }
#ark-reader h1 { font-size: 1.5em !important; } #ark-reader h2 { font-size: 1.32em !important; }
#ark-reader h3 { font-size: 1.14em !important; } #ark-reader h4, #ark-reader h5, #ark-reader h6 { font-size: 1em !important; }
#ark-reader a { color: var(--ark-accent) !important; text-decoration: underline !important; text-underline-offset: 2px !important; }
#ark-reader img, #ark-reader picture { display: block !important; max-width: 100% !important; height: auto !important; margin: 0 auto !important; border-radius: 16px !important; }
#ark-reader figure { display: block !important; margin: 1.5em 0 !important; }
#ark-reader figcaption { display: block !important; margin: .6em 0 0 !important; text-align: center !important; opacity: .7 !important; font: 400 .78em/1.5 system-ui, sans-serif !important; }
#ark-reader blockquote { padding: 0 0 0 16px !important; border-left: 3px solid var(--ark-accent) !important; font-style: italic !important; }
#ark-reader code, #ark-reader pre { font: 400 .82em/1.55 ui-monospace, "Roboto Mono", monospace !important; }
#ark-reader pre { padding: 14px !important; overflow-x: auto !important; border-radius: 16px !important; background: color-mix(in srgb, var(--ark-fg) 9%, transparent) !important; }
#ark-reader table { display: block !important; overflow-x: auto !important; border-collapse: collapse !important; font-size: .85em !important; }
#ark-reader td, #ark-reader th { padding: 6px 10px !important; border: 1px solid color-mix(in srgb, var(--ark-fg) 22%, transparent) !important; }
#ark-reader hr { margin: 2em 0 !important; border: 0 !important; border-top: 1px solid color-mix(in srgb, var(--ark-fg) 22%, transparent) !important; }
#ark-reader .ark-bar { position: fixed !important; top: 12px !important; right: 12px !important; z-index: 2 !important; display: flex !important; gap: 6px !important; }
#ark-reader .ark-btn { display: flex !important; align-items: center !important; justify-content: center !important; width: 48px !important; height: 48px !important;
  border-radius: 24px !important; cursor: pointer !important; user-select: none !important; -moz-user-select: none !important;
  background: color-mix(in srgb, var(--ark-fg) 13%, var(--ark-bg)) !important; color: var(--ark-fg) !important; font: 600 15px/1 system-ui, sans-serif !important; }
`;
  browser.runtime.onMessage.addListener((m, sender) => {
    if (!m || m.type !== "readerCss" || !sender || !sender.tab) return undefined;
    return browser.tabs.insertCSS(sender.tab.id, { code: READER_CSS, cssOrigin: "user", runAt: "document_start" }).then(() => true);
  });

  // ---------------------------------------------------------------- the app's port

  const connect = () => {
    let port;
    try { port = browser.runtime.connectNative("arkbg"); } catch (e) { retry(); return; }
    port.onMessage.addListener(async (m) => {
      if (!m) return;
      if (m.type === "curtain") { curtain(m.rules); return; }
      if (m.type === "cookiesForUrl" && m.url) {
        let cookie = "";
        try {
          const list = await browser.cookies.getAll({ url: m.url });
          cookie = list.map(c => `${c.name}=${c.value}`).join("; ");
        } catch (e) {}
        port.postMessage({ type: "cookiesForUrl", reqId: m.reqId, cookie });
        return;
      }
      if (m.type !== "cookieSites") return;
      const sites = new Set();
      const add = (d) => { if (d) sites.add(String(d).replace(/^\./, "").replace(/^https?:\/\//, "").replace(/[:/].*$/, "")); };
      try {
        const all = await browser.cookies.getAll({ firstPartyDomain: null, partitionKey: {} });
        for (const c of all) {
          add(c.domain);
          if (c.firstPartyDomain) add(c.firstPartyDomain);
          if (c.partitionKey && c.partitionKey.topLevelSite) add(c.partitionKey.topLevelSite);
        }
      } catch (e) {}
      port.postMessage({ type: "cookieSites", sites: [...sites] });
    });
    port.onDisconnect.addListener(() => retry());
  };
  // The app registers its side of the port a moment after the extension starts, so keep trying.
  const retry = () => { if (++tries < 60) setTimeout(connect, 1000); };
  connect();
})();
