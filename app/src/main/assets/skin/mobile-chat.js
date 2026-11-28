/*
 * DSH mobile chat skin — runtime layout shim.
 *
 * The stylesheet alone cannot force a single column: the shell frame (AppFrame,
 * @deepseek-ai/dsh-client-ui-layout) receives its `grid-template-columns` as an
 * inline style computed by the frontend, and inline styles beat stylesheet rules
 * unless the latter are `!important`. So this script sets the same inline value
 * (with priority `important`) and keeps it pinned when React re-renders the frame
 * (rotation, panel toggles, session switches).
 *
 * Gate: nothing is applied until the real containers exist in the DOM —
 *   [class*="sidebarCol"]        AppFrame left column (layout plugin, pI_x6G_sidebarCol)
 *   [data-conversation-content]  ConversationRoot body (conversation plugin)
 * Only then does it set html[data-hx-skin], which unlocks the layout rules in
 * mobile-chat.css. If the anchors are missing (another frontend version), the
 * stock desktop GUI is left untouched, no drawer button is created, and a single
 * `[skin] not applied: ...` line is logged.
 *
 * Sessions drawer: the sidebar column is never removed from the DOM. A floating
 * 44dp button (top-left, created only after the gate is on) toggles
 * html[data-hx-drawer="1"]; CSS then paints that column as an off-canvas drawer
 * plus a body-level backdrop and close button. Opening reuses the app's own
 * sidebar toggle (hHd-Xa_toggle, aria "Open sidebar") to expand the phone rail
 * into the real wide sidebar, so "New Session" and the session list stay the
 * harness's own UI — nothing is re-invented here. Closing restores the collapsed
 * rail, and a session switch closes the drawer automatically.
 *
 * Hard rules for this file:
 *  - never call, patch or depend on Harness APIs / `HarnessNative`;
 *  - every entry point is wrapped in try/catch and logs through console.log with
 *    a `[skin]` prefix, so `adb logcat -s DSHWeb` (onConsoleMessage) shows what
 *    was found and what was skipped;
 *  - idempotent: a second injection (onPageFinished can fire twice) only
 *    re-applies.
 *
 * Anchor verification (frontend 0.2.1-rc.5): these selectors live in the client
 * plugin bundles served from /plugins/.../client.js, NOT in the shell dist —
 *   sidebarCol / rightbarCol / leadingSeat / data-shell-*  -> dsh-client-ui-layout
 *   data-conversation-* / data-composer-* / data-window-drag -> dsh-client-ui-conversation
 *   data-chat-flow* / Sixlwa_bubble / stats hooks           -> dsh-client-ui-chat
 *   _toggle (sidebar expand/collapse button)                -> dsh-client-ui-sidebar
 */
(function () {
    "use strict";

    var VERSION = 3;
    var HTML = document.documentElement;
    var CSS_ID = "hx-mobile-chat-skin";
    var FLAG = "data-hx-skin";
    var DRAWER_FLAG = "data-hx-drawer";
    var DRAWER_STATE_FLAG = "data-hx-drawer-state";
    var DRAWER_EXIT_MS = 140; // must match --hx-t-exit in mobile-chat.css
    var SINGLE = "minmax(0, 1fr)";
    var RETRY_MS = 250;
    var DEADLINE_MS = 10000;

    /* Feature anchors: each feature names the selectors it cannot work without, so a
     * frontend that renamed one anchor loses that feature only — the gap is named in
     * the log and in `__hxMobileSkin.features()` instead of disabling the whole skin.
     *
     * `shell` is the gate the stylesheet documents (it only needs the three-column
     * shell frame): it pins the grid to one column and sets `data-hx-skin="1"`.
     * `chat` is the chat-surface scale, which is pure CSS — this module only reports
     * whether its anchor is there. `drawer` needs the shell flag because every drawer
     * rule is scoped `html[data-hx-skin]`. */
    var FEATURES = [
        {
            id: "shell",
            label: "single-column shell",
            needs: [["shell frame ([class*=\"sidebarCol\"])", '[class*="sidebarCol"]']]
        },
        {
            id: "chat",
            label: "chat surface",
            needs: [["conversation body ([data-conversation-content])", "[data-conversation-content]"]]
        },
        {
            id: "drawer",
            label: "sessions drawer",
            needs: [["shell frame ([class*=\"sidebarCol\"])", '[class*="sidebarCol"]']]
        }
    ];

    /* Which features actually turned on; `shell` decides whether boot() settled. */
    var featureState = { shell: false, chat: false, drawer: false };

    var drawerOpen = false;
    var drawerButton = null;
    var drawerBackdrop = null;
    var drawerClose = null;
    /* Elements hidden from the keyboard / assistive tech while the drawer is modal,
     * and where focus goes back to when it closes. */
    var drawerInert = [];
    var drawerFocusBack = null;
    var drawerA11y = null;
    var drawerKeysBound = false;
    var lastSession = null;
    var sessionSeen = false;

    function log() {
        try {
            var args = Array.prototype.slice.call(arguments);
            args.unshift("[skin]");
            console.log.apply(console, args);
        } catch (e) {
            /* diagnostics must never break the page */
        }
    }

    function has(selector) {
        try {
            return document.querySelector(selector) !== null;
        } catch (e) {
            return false;
        }
    }

    function featureGaps(feature) {
        var gaps = [];
        for (var i = 0; i < feature.needs.length; i += 1) {
            if (!has(feature.needs[i][1])) gaps.push(feature.needs[i][0]);
        }
        return gaps;
    }

    /** Every anchor the frontend no longer provides, deduplicated across features. */
    function missingAnchors() {
        var gaps = [];
        for (var i = 0; i < FEATURES.length; i += 1) {
            var own = featureGaps(FEATURES[i]);
            for (var j = 0; j < own.length; j += 1) {
                if (gaps.indexOf(own[j]) === -1) gaps.push(own[j]);
            }
        }
        return gaps;
    }

    /** Per-feature state for `__hxMobileSkin.features()`. */
    function featureReport() {
        var report = {};
        for (var i = 0; i < FEATURES.length; i += 1) {
            var feature = FEATURES[i];
            report[feature.id] = {
                enabled: featureState[feature.id] === true,
                missing: featureGaps(feature)
            };
            if (feature.id === "drawer" && featureState.drawer !== true && featureState.shell !== true) {
                report[feature.id].blockedBy = "shell";
            }
        }
        return report;
    }

    /* --------------------------------------------------------------- helpers */

    /* The grid parent of the sidebar never changes during a session, but finding it
     * costs up to four `getComputedStyle` reads, i.e. a forced style resolution.
     * During streaming `apply()` runs on every structural mutation, so the result is
     * cached and only re-derived when the node is detached or stops containing the
     * sidebar. */
    var frameCache = null;

    function frameElement() {
        var side = document.querySelector('[class*="sidebarCol"]');
        if (!side) return null;
        var cached = frameCache;
        if (
            cached &&
            cached.isConnected &&
            cached !== side &&
            cached.contains(side)
        ) {
            return cached;
        }
        var node = side.parentElement;
        for (var i = 0; i < 4 && node; i += 1) {
            try {
                if (window.getComputedStyle(node).display === "grid") {
                    frameCache = node;
                    return node;
                }
            } catch (e) {
                /* detached node: fall through to the next candidate */
            }
            node = node.parentElement;
        }
        frameCache = side.parentElement;
        return frameCache;
    }

    function framePinned(el) {
        return (
            el.style.getPropertyValue("grid-template-columns") === SINGLE &&
            el.style.getPropertyPriority("grid-template-columns") === "important"
        );
    }

    function frameCollapsed() {
        var el = frameElement();
        if (el === null) return null;
        return el.hasAttribute("data-sidebar-collapsed");
    }

    function sidebarElement() {
        try {
            return document.querySelector('[class*="sidebarCol"]');
        } catch (e) {
            return null;
        }
    }

    /* The app's own expand/collapse control inside the sidebar
     * (dsh-client-ui-sidebar: "hHd-Xa_iconButton hHd-Xa_toggle", aria-label
     * "Open sidebar" / "Collapse sidebar"). Clicking it lets the harness decide
     * collapsed/expanded — we never touch its layout store.
     *
     * `_toggle` alone is ambiguous (48 occurrences across the shell and the
     * plugins: settings switches, deliverables filters...), so the button is
     * anchored inside the sidebar's own logo row / top strip first; only then is
     * the plain fallback tried. */
    function sidebarToggle() {
        var side = sidebarElement();
        if (!side) return null;
        try {
            var scoped = side.querySelector(
                '[class*="logoRow"] button[class*="_toggle"], [class*="topStrip"] button[class*="_toggle"]'
            );
            if (scoped) return scoped;
        } catch (e) {
            /* fall through to the broad lookup */
        }
        var candidates = side.querySelectorAll("button");
        for (var i = 0; i < candidates.length; i += 1) {
            var cls = candidates[i].className;
            if (typeof cls === "string" && cls.indexOf("_toggle") !== -1) return candidates[i];
        }
        return null;
    }

    function pressSidebarToggle() {
        var button = sidebarToggle();
        if (!button) return false;
        try {
            button.click();
            return true;
        } catch (e) {
            return false;
        }
    }

    function watchFrame(el) {
        if (el.__hxWatchFrame === true) return;
        el.__hxWatchFrame = true;
        try {
            var observer = new MutationObserver(function (records) {
                if (!framePinned(el)) schedule();
                for (var i = 0; i < records.length; i += 1) {
                    if (records[i].attributeName === "data-sidebar-collapsed" &&
                        drawerOpen && el.hasAttribute("data-sidebar-collapsed")) {
                        /* The user collapsed the sidebar from inside the drawer. */
                        closeDrawer(false);
                        return;
                    }
                }
            });
            observer.observe(el, {
                attributes: true,
                attributeFilter: ["style", "data-sidebar-collapsed"]
            });
        } catch (e) {
            log("frame observer failed:", e && e.message);
        }
    }

    /* Preferences are read on demand: the user can flip "reduce motion" in
     * Android settings without reloading the page. */
    function motionReduced() {
        try {
            return window.matchMedia("(prefers-reduced-motion: reduce)").matches;
        } catch (e) {
            return false;
        }
    }

    /* ------------------------------------------------------------- the drawer */

    /* The drawer is the app's own sidebar column pulled off-canvas, so it is a modal
     * panel without being a separate dialog element: while it is open the column gets
     * `role="dialog"` + `aria-modal`, everything beside it in the shell frame is made
     * unreachable, focus moves to the close button and comes back to the ☰ button when
     * it closes. The class names and data attributes React owns are never touched, and
     * every attribute added here is removed again (see [setDrawerSemantics]). */

    function addBackdrop() {
        if (drawerBackdrop && drawerBackdrop.parentNode) return;
        try {
            var backdrop = document.createElement("div");
            backdrop.setAttribute("data-hx-drawer-backdrop", "");
            backdrop.setAttribute("aria-hidden", "true");
            backdrop.addEventListener("click", function () {
                closeDrawer(true);
            });
            document.body.appendChild(backdrop);
            drawerBackdrop = backdrop;
        } catch (e) {
            log("drawer backdrop failed:", e && e.message);
        }
    }

    function addCloseButton() {
        if (drawerClose && drawerClose.parentNode) return;
        try {
            var close = document.createElement("button");
            close.type = "button";
            close.setAttribute("data-hx-drawer-close", "");
            close.setAttribute("aria-label", "Закрыть");
            close.addEventListener("click", function () {
                closeDrawer(true);
            });
            document.body.appendChild(close);
            drawerClose = close;
        } catch (e) {
            log("drawer close failed:", e && e.message);
        }
    }

    function removeDrawerChrome() {
        try {
            if (drawerBackdrop && drawerBackdrop.parentNode) drawerBackdrop.parentNode.removeChild(drawerBackdrop);
        } catch (e) {
            /* ignore */
        }
        try {
            if (drawerClose && drawerClose.parentNode) drawerClose.parentNode.removeChild(drawerClose);
        } catch (e) {
            /* ignore */
        }
        drawerBackdrop = null;
        drawerClose = null;
    }

    /* Everything beside the drawer: the other children of the shell frame plus any
     * body-level chrome (a header or an overlay the app portalled out). The sidebar
     * itself, anything that contains it (a `#root` wrapper would otherwise inert the
     * whole page) and the drawer's own three nodes are skipped. */
    function drawerBackgroundNodes() {
        var nodes = [];
        var side = sidebarElement();
        var frame = side ? frameElement() : null;
        if (!side) return nodes;
        var i;
        if (frame) {
            for (i = 0; i < frame.children.length; i += 1) {
                var child = frame.children[i];
                if (child === side || (child.contains && child.contains(side))) continue;
                nodes.push(child);
            }
        }
        var body = document.body;
        if (body && body.children) {
            for (i = 0; i < body.children.length; i += 1) {
                var top = body.children[i];
                if (top === frame || top === drawerButton || top === drawerClose || top === drawerBackdrop) continue;
                if (top.contains && side && top.contains(side)) continue;
                if (top.contains && frame && top.contains(frame)) continue;
                nodes.push(top);
            }
        }
        return nodes;
    }

    /**
     * @param {boolean} on true while the drawer is modal.
     *
     * `inert` is the exact tool (Chrome 102+): it removes the subtree from tab order,
     * hit testing and the accessibility tree in one attribute. An older WebView gets
     * `aria-hidden` instead, which only fixes the screen-reader part — the backdrop
     * still eats taps, so the panel stays usable. Nodes are remembered, because on
     * close the same nodes must come back, not a fresh query.
     */
    function setDrawerBackgroundInert(on) {
        var i;
        if (!on) {
            for (i = 0; i < drawerInert.length; i += 1) {
                try {
                    if (drawerInert[i].mode === "inert") drawerInert[i].node.inert = false;
                    else drawerInert[i].node.removeAttribute("aria-hidden");
                } catch (e) {
                    /* ignore */
                }
            }
            drawerInert = [];
            return;
        }
        if (drawerInert.length) return;
        var nodes = drawerBackgroundNodes();
        for (i = 0; i < nodes.length; i += 1) {
            try {
                if ("inert" in nodes[i]) {
                    nodes[i].inert = true;
                    drawerInert.push({ node: nodes[i], mode: "inert" });
                } else {
                    nodes[i].setAttribute("aria-hidden", "true");
                    drawerInert.push({ node: nodes[i], mode: "hidden" });
                }
            } catch (e) {
                /* ignore */
            }
        }
    }

    /* role/aria-modal/aria-label on the sidebar column, restored from what the app had
     * (usually nothing) — the app's own attributes are never overwritten for good. */
    function setDrawerSemantics(on) {
        var side = sidebarElement();
        if (!side) return;
        try {
            if (on) {
                if (drawerA11y) return;
                drawerA11y = {
                    node: side,
                    role: side.getAttribute("role"),
                    modal: side.getAttribute("aria-modal"),
                    label: side.getAttribute("aria-label")
                };
                side.setAttribute("role", "dialog");
                side.setAttribute("aria-modal", "true");
                if (drawerA11y.label === null) side.setAttribute("aria-label", "Чаты");
                return;
            }
            if (!drawerA11y) return;
            var previous = drawerA11y;
            drawerA11y = null;
            if (!previous.node || !previous.node.removeAttribute) return;
            if (previous.role === null) previous.node.removeAttribute("role");
            else previous.node.setAttribute("role", previous.role);
            if (previous.modal === null) previous.node.removeAttribute("aria-modal");
            else previous.node.setAttribute("aria-modal", previous.modal);
            if (previous.label === null) previous.node.removeAttribute("aria-label");
            else previous.node.setAttribute("aria-label", previous.label);
        } catch (e) {
            log("drawer semantics failed:", e && e.message);
        }
    }

    function focusDrawer() {
        try {
            if (drawerClose && typeof drawerClose.focus === "function") drawerClose.focus();
        } catch (e) {
            /* focus is best effort */
        }
    }

    /* The modal pattern: focus goes back to the control that opened the panel. A tap
     * that left focus on <body> (or on a node that is gone) is not a place to return
     * to, so the ☰ button is the honest fallback. */
    function restoreDrawerFocus() {
        var target = drawerFocusBack;
        drawerFocusBack = null;
        if (!target || target === document.body || target.isConnected === false) {
            target = drawerButton;
        }
        if (!target || target.isConnected === false) return;
        try {
            if (typeof target.focus === "function") target.focus();
        } catch (e) {
            /* ignore */
        }
    }

    /* Hardware keyboards: Escape closes the drawer like the backdrop does. Bound once,
     * and only interesting while the drawer is open. */
    function onDrawerKeydown(event) {
        if (!drawerOpen) return;
        if (event.key !== "Escape" && event.key !== "Esc") return;
        try {
            event.preventDefault();
            event.stopPropagation();
        } catch (e) {
            /* ignore */
        }
        closeDrawer(true);
    }

    function bindDrawerKeys() {
        if (drawerKeysBound) return;
        drawerKeysBound = true;
        try {
            document.addEventListener("keydown", onDrawerKeydown, true);
        } catch (e) {
            log("drawer keys failed:", e && e.message);
        }
    }

    function openDrawer() {
        if (drawerOpen) return false;
        if (!sidebarElement()) {
            log("drawer unavailable: [class*=\"sidebarCol\"] missing");
            return false;
        }
        try {
            /* The phone starts with the sidebar collapsed to a 56px rail; expand
             * it through the app's own control so the real sidebar (session list,
             * New Session) renders at a readable width. */
            if (frameCollapsed() === true && !pressSidebarToggle()) {
                log("drawer: sidebar toggle not found, showing the collapsed rail");
            }
            drawerOpen = true;
            /* A reopen during the exit animation must not inherit "closing". */
            try {
                HTML.removeAttribute(DRAWER_STATE_FLAG);
            } catch (e) {
                /* ignore */
            }
            HTML.setAttribute(DRAWER_FLAG, "1");
            if (drawerButton) drawerButton.setAttribute("aria-expanded", "true");
            addBackdrop();
            addCloseButton();
            /* Modality last: the close button must exist before focus moves to it. */
            drawerFocusBack = document.activeElement;
            setDrawerSemantics(true);
            setDrawerBackgroundInert(true);
            focusDrawer();
            nudgeResize();
            return true;
        } catch (e) {
            log("drawer open failed:", e && e.message);
            drawerOpen = false;
            return false;
        }
    }

    /* The sidebar was display:none until now, so virtualized session lists may
     * have measured a 0px viewport at mount. A resize tick makes them re-measure
     * (the layout store ignores same-width events, so this is a no-op there). */
    function nudgeResize() {
        try {
            window.setTimeout(function () {
                try {
                    if (typeof window.dispatchEvent === "function" && typeof window.Event === "function") {
                        window.dispatchEvent(new window.Event("resize"));
                    }
                } catch (e) {
                    /* ignore */
                }
            }, 80);
        } catch (e) {
            /* ignore */
        }
    }

    /**
     * @param {boolean} restoreCollapse put the app back into its collapsed
     *   (56px rail) state when the sidebar is still expanded. False when the
     *   collapse already happened on the app side.
     */
    function closeDrawer(restoreCollapse) {
        if (!drawerOpen) return false;
        drawerOpen = false;
        if (drawerButton) drawerButton.setAttribute("aria-expanded", "false");

        /* The panel and the backdrop have exit animations, so the attributes are
         * dropped only after they played. `closing` is a separate attribute on
         * purpose: everything that keys off [data-hx-drawer="1"] stays valid for
         * the whole exit, and a reopen can simply cancel the state. */
        function finish() {
            try {
                HTML.removeAttribute(DRAWER_STATE_FLAG);
                HTML.removeAttribute(DRAWER_FLAG);
            } catch (e) {
                /* ignore */
            }
            /* Undo the modal state before the chrome goes away: the close button is
             * what currently has focus, so focus has to move first. */
            setDrawerSemantics(false);
            setDrawerBackgroundInert(false);
            restoreDrawerFocus();
            removeDrawerChrome();
            if (restoreCollapse !== false && frameCollapsed() === false) {
                pressSidebarToggle();
            }
        }

        if (motionReduced()) {
            finish();
            return true;
        }
        try {
            HTML.setAttribute(DRAWER_STATE_FLAG, "closing");
            window.setTimeout(finish, DRAWER_EXIT_MS);
        } catch (e) {
            finish();
        }
        return true;
    }

    /** @returns {boolean} true when the ☰ button exists (i.e. the drawer is usable). */
    function ensureDrawerUi() {
        try {
            if (HTML.getAttribute(FLAG) !== "1") return false;
            if (!sidebarElement()) return false;
            bindDrawerKeys();
            if (drawerButton && drawerButton.parentNode) return true;
            var existing = document.querySelector("[data-hx-drawer-toggle]");
            if (existing) {
                drawerButton = existing;
                return true;
            }
            var button = document.createElement("button");
            button.type = "button";
            button.setAttribute("data-hx-drawer-toggle", "");
            button.setAttribute("aria-label", "Чаты");
            button.setAttribute("aria-haspopup", "dialog");
            button.setAttribute("aria-expanded", "false");
            button.addEventListener("click", function () {
                openDrawer();
            });
            document.body.appendChild(button);
            drawerButton = button;
            log("drawer ready");
            return true;
        } catch (e) {
            log("drawer button failed:", e && e.message);
            return false;
        }
    }

    /* A session switch (row tapped in the drawer, or New Session) must close it. */
    function checkSession() {
        try {
            var body = document.querySelector("[data-conversation-content]");
            var id = body ? body.getAttribute("data-conversation-session") : null;
            var changed = sessionSeen && id !== lastSession;
            lastSession = id;
            sessionSeen = true;
            if (changed && drawerOpen) closeDrawer(true);
        } catch (e) {
            /* ignore */
        }
    }

    /* ------------------------------------------------------ apply / observers */

    /**
     * Turns on every feature whose anchors are present, and reports the rest.
     *
     * Nothing here is all-or-nothing any more: a missing anchor disables its own
     * feature (and is named in the log), while the others keep working. The return
     * value is the `shell` feature, which is what [boot] polls for.
     *
     * @param {boolean} quiet suppress logs while polling before the SPA mounts.
     * @returns {boolean} true when the single-column shell is on.
     */
    function apply(quiet) {
        var shell = FEATURES[0];
        var chat = FEATURES[1];
        var drawer = FEATURES[2];

        var shellGaps = featureGaps(shell);
        var frame = shellGaps.length ? null : frameElement();
        if (!shellGaps.length && frame === null) {
            shellGaps = ["shell frame parent (grid container)"];
        }
        if (shellGaps.length) {
            featureState.shell = false;
            if (quiet !== true) log("feature " + shell.id + " disabled: missing " + shellGaps.join(" + "));
        } else {
            try {
                if (!framePinned(frame)) {
                    frame.style.setProperty("grid-template-columns", SINGLE, "important");
                    log("frame grid pinned to a single column");
                }
                watchFrame(frame);
                if (HTML.getAttribute(FLAG) !== "1") {
                    HTML.setAttribute(FLAG, "1");
                    log("applied: single-column chat layout active");
                }
                featureState.shell = true;
            } catch (e) {
                featureState.shell = false;
                log("frame pin failed:", e && e.message);
            }
        }

        /* The chat-surface rules are pure CSS: their anchor is only reported, because
         * a missing [data-conversation-content] must not switch the shell off. */
        var chatGaps = featureGaps(chat);
        featureState.chat = chatGaps.length === 0;
        if (!featureState.chat && quiet !== true) {
            log("feature " + chat.id + " disabled: missing " + chatGaps.join(" + "));
        }

        /* Every drawer rule is scoped `html[data-hx-skin]`, so the drawer depends on
         * the shell for its looks and on its own anchor for existing at all. */
        var drawerGaps = featureGaps(drawer);
        if (!featureState.shell) {
            featureState.drawer = false;
        } else if (drawerGaps.length) {
            featureState.drawer = false;
            if (quiet !== true) log("feature " + drawer.id + " disabled: missing " + drawerGaps.join(" + "));
        } else {
            featureState.drawer = ensureDrawerUi();
        }
        return featureState.shell;
    }

    /* Our <style> is appended by the Kotlin side; the frontend injects its own
     * plugin CSS into <head> later (one tag per module), so keep ours last. */
    function raiseStyles() {
        var style = document.getElementById(CSS_ID);
        if (!style || !style.parentNode) return;
        var head = style.parentNode;
        if (head.lastElementChild !== style) {
            try {
                head.appendChild(style);
            } catch (e) {
                /* ignore */
            }
        }
    }

    function anchors() {
        var checks = {
            shellFrame: '[class*="sidebarCol"]',
            rightbar: '[class*="rightbarCol"]',
            conversationBody: "[data-conversation-content]",
            conversationScroll: "[data-conversation-scroll]",
            header: "header[data-window-drag]",
            tabs: "[data-conversation-tabs]",
            chatFlow: "[data-chat-flow]",
            userMessage: '[data-chat-flow-kind="user"]',
            assistantMessage: '[data-chat-flow-kind="assistant-step"]',
            composerSeat: "[data-composer-seat]",
            composerCard: "[data-composer-card]",
            composerInput: "[data-composer-input]",
            sendButton: '[data-composer-card] [class*="_primary"]',
            sidebarToggle: '[class*="sidebarCol"] [class*="logoRow"] button[class*="_toggle"]',
            drawerButton: "[data-hx-drawer-toggle]"
        };
        var found = {};
        for (var key in checks) {
            if (!Object.prototype.hasOwnProperty.call(checks, key)) continue;
            found[key] = has(checks[key]);
        }
        log("anchors", JSON.stringify(found));
        return found;
    }

    /* ----------------------------------------------------- observers / loop */

    var pending = false;

    function schedule() {
        if (pending) return;
        pending = true;
        var run = function () {
            pending = false;
            try {
                apply(true);
                raiseStyles();
                checkSession();
            } catch (e) {
                log("reapply failed:", e && e.message);
            }
        };
        if (window.requestAnimationFrame) {
            window.requestAnimationFrame(run);
        } else {
            window.setTimeout(run, 32);
        }
    }

    function observe() {
        /* Streaming appends a node (or a text chunk) into the chat flow for every
         * token. Re-running the whole skin there is pure waste: the layout anchors
         * cannot move because the flow lives inside them. Once the skin is applied and
         * the drawer is closed, mutations that happen *inside* the flow are ignored;
         * everything else (session switch, composer, header, plugin CSS) still goes
         * through. */
        function insideFlow(node) {
            var el = node && node.nodeType === 1 ? node : node && node.parentNode;
            for (var depth = 0; el && el.nodeType === 1 && depth < 64; depth += 1) {
                if (el.hasAttribute && el.hasAttribute("data-chat-flow")) return true;
                el = el.parentElement;
            }
            return false;
        }

        try {
            var body = document.body || HTML;
            var bodyObserver = new MutationObserver(function (records) {
                var relevant = false;
                for (var i = 0; i < records.length; i += 1) {
                    var record = records[i];
                    if (record.type === "attributes") {
                        relevant = true;
                        break;
                    }
                    if (record.type !== "childList") continue;
                    if (!insideFlow(record.target) || HTML.getAttribute(FLAG) !== "1") {
                        relevant = true;
                        break;
                    }
                }
                if (relevant) schedule();
            });
            /* attributeFilter: a session switch re-renders the conversation
             * subtree, but when React only rewrites data-conversation-session we
             * still need to close the drawer. */
            bodyObserver.observe(body, {
                childList: true,
                subtree: true,
                attributes: true,
                attributeFilter: ["data-conversation-session"]
            });
        } catch (e) {
            log("body observer failed:", e && e.message);
        }
        try {
            var headObserver = new MutationObserver(schedule);
            headObserver.observe(document.head || HTML, { childList: true });
        } catch (e) {
            log("head observer failed:", e && e.message);
        }
    }

    /* --------------------------------------------------------------- public */

    function boot() {
        try {
            var startedAt = Date.now();
            var settled = false;

            function attempt() {
                if (settled) return;
                if (apply(true)) {
                    settled = true;
                    raiseStyles();
                    anchors();
                    return;
                }
                if (Date.now() - startedAt < DEADLINE_MS) {
                    window.setTimeout(attempt, RETRY_MS);
                } else {
                    log("not applied: missing " + missingAnchors().join(" + ") +
                        " - stock desktop layout kept");
                }
            }

            observe();
            attempt();
            checkSession();

            window.__hxMobileSkin = {
                version: VERSION,
                apply: function () {
                    return apply(false);
                },
                anchors: anchors,
                missing: missingAnchors,
                features: featureReport,
                drawer: {
                    open: function () {
                        return openDrawer();
                    },
                    close: function () {
                        return closeDrawer(true);
                    },
                    isOpen: function () {
                        return drawerOpen;
                    }
                }
            };
            log("ready (v" + VERSION + ")");
        } catch (e) {
            log("boot failed:", e && e.message);
        }
    }

    /* A second injection only refreshes the existing instance. */
    if (window.__hxMobileSkin) {
        try {
            window.__hxMobileSkin.apply();
            log("re-injected; existing instance reused");
        } catch (e) {
            log("re-injection failed:", e && e.message);
        }
        return;
    }

    if (document.body) {
        boot();
    } else {
        document.addEventListener("DOMContentLoaded", boot, { once: true });
    }
})();

/* ------------------------------------------------------------------ harness settings */

/* Harness tab for the settings dialog. Appended below the chat skin on purpose:
 * it is a separate IIFE with its own re-injection guard, so the chat skin above
 * stays independent of it. */
/* ------------------------------------------------- harness settings section
 *
 * The native launcher (Запустить / Остановить / Настройки) is gone: the same
 * controls now live inside the harness' own Settings dialog as an extra
 * "Harness" nav entry, next to Account / General / Models / Built-in plugins /
 * Agent presets. Nothing here re-invents Android UI — it is plain page UI.
 *
 * Data source: the page channel the shell opens for the trusted origin only
 * (WebShellView.attachBridge + BridgeProtocol in web/): a WebMessagePort pair plus
 * the per-load token this file receives as the argument of the wrapper the shell
 * evaluates around it. Every call answers with `{ ok, data, error }`;
 * `runtimeState` / `scopeState` are the read side, `startHarness` / `stopHarness` /
 * `restartHarness` / `setScope` / `pickPath` / `logTail` are the write side. The
 * dangerous ones are confirmed by a native dialog before they do anything: the
 * answer to such a call arrives only after the user decides. Long native operations
 * push their result back as an event through `window.HarnessUI` (onPathPicked,
 * onScopeApplied, onScopeDenied), exactly like the native panel expects.
 *
 * Idempotency: React creates and destroys the settings dialog on its own, so a
 * single MutationObserver on <html> watches for
 * `[data-shortcut-modal="settings"]`. The tab is presented by setting
 * `data-hx-harness-active` on the dialog; React's panels are only hidden with
 * CSS, never unmounted, so switching back to Account/General is always clean.
 */
(function () {
    "use strict";

    var VERSION = 1;
    var DIALOG_SEL = '[data-shortcut-modal="settings"]';
    var ACTIVE_ATTR = "data-hx-harness-active";
    var NAV_ATTR = "data-hx-harness-nav";
    var PANEL_CLASS = "hx-set";
    var STATE_KEY = "__hxHarnessSettings";

    var RUNTIME_LABEL = {
        running: "Работает",
        starting: "Запускается",
        bootstrapping: "Подготовка",
        stopped: "Остановлен",
        failed: "Ошибка"
    };

    var MODES = [
        {
            id: "SDCARD",
            name: "Только SD-карта",
            desc: "/storage/emulated/0, домашние каталоги Termux и постоянные пути харнесса."
        },
        {
            id: "FULL",
            name: "Полный доступ",
            desc: "Всё, что видит процесс, включая ключи харнесса.",
            danger: true
        },
        {
            id: "WHITELIST",
            name: "Только разрешённые пути",
            desc: "Соседи разрешённого пути скрыты пустым tmpfs."
        },
        {
            id: "BLACKLIST",
            name: "Всё, кроме запрещённых",
            desc: "Запрещённые пути вырезаны из видимости."
        },
        {
            id: "SINGLE_DIR",
            name: "Одна папка",
            desc: "Ровно один каталог, он же /work."
        }
    ];

    /* ------------------------------------------------------------------ log */

    function log() {
        try {
            var args = Array.prototype.slice.call(arguments);
            args.unshift("[hx-settings]");
            console.log.apply(console, args);
        } catch (e) {
            /* diagnostics must never break the page */
        }
    }

    /* ------------------------------------------------------------ bridge io */

    /* The per-load token is the single argument of the wrapper the shell evaluates
     * around this file (WebShellView.injectSkin). It stays in this closure: nothing on
     * `window` exposes it, so a script that merely runs on the page can send requests
     * but cannot sign them, and the app refuses those and logs them. */
    var TOKEN = (typeof hxBridgeToken === "string" && hxBridgeToken) ? hxBridgeToken : null;

    /* How long a call waits for the channel before it reports the bridge as absent. */
    var CHANNEL_WAIT_MS = 2000;

    var channel = null;         // the MessagePort the shell handed over
    var channelSeq = 0;         // request ids
    var channelPending = {};    // id -> resolve
    var channelQueue = [];      // calls made before the port arrived
    var channelDeadline = 0;

    function parseJson(raw) {
        if (raw && typeof raw === "object") return raw;
        if (typeof raw !== "string" || !raw.trim()) return null;
        try {
            return JSON.parse(raw);
        } catch (e) {
            return null;
        }
    }

    /** Sends one message over the page channel; false when there is none (yet). */
    function post(payload) {
        if (!channel) return false;
        try {
            channel.postMessage(JSON.stringify(payload));
            return true;
        } catch (e) {
            log("channel post failed", e && e.message);
            return false;
        }
    }

    /** Turns a native payload into the { ok, data, error } shape callers expect. */
    function settle(resolve, raw) {
        var data = parseJson(raw);
        if (!data) {
            resolve({ ok: false, error: "пустой ответ моста" });
            return;
        }
        resolve({ ok: data.ok !== false, data: data, error: data.error });
    }

    /** Turns a bridge error code into something the panel can show. */
    function humanError(error) {
        if (error === "cancelled") return "отменено на телефоне";
        if (error === "untrusted") return "странице отказано в доступе к приложению";
        if (error === "подтверждение уже открыто") return "на телефоне уже открыт другой запрос";
        return error || "ошибка";
    }

    /** Sends one queued call; ids let several calls be in flight at once. */
    function send(entry) {
        var id = ++channelSeq;
        channelPending[id] = entry.resolve;
        var sent = post({
            type: "dsh-harness-call",
            id: id,
            method: entry.name,
            arg: entry.arg,
            token: TOKEN
        });
        if (!sent) {
            delete channelPending[id];
            entry.resolve({ ok: false, error: "нативный мост недоступен" });
        }
    }

    /** Delivers one native event to window.HarnessUI, as the old bridge did. */
    function deliver(method, payload) {
        var ui = window.HarnessUI;
        if (!ui || typeof ui[method] !== "function") return;
        try {
            ui[method](payload);
        } catch (e) {
            log("event handler failed", method, e && e.message);
        }
    }

    function onChannelMessage(event) {
        var msg = parseJson(event && event.data);
        if (!msg) return;
        if (msg.type === "dsh-harness-reply") {
            var answer = channelPending[msg.id];
            delete channelPending[msg.id];
            if (answer) settle(answer, msg.payload);
            return;
        }
        if (msg.type === "dsh-harness-event") deliver(msg.method, msg.payload);
    }

    /* The shell posts the page side of the channel as the only MessagePort of a window
     * message. A script that captured the port as well still cannot sign a request. */
    window.addEventListener("message", function (event) {
        var port = event && event.ports && event.ports[0];
        if (!port) return;
        // A new channel means the shell replaced the old one (reload or handshake
        // retry): a request still in flight on the old port would never be answered.
        var stale = channelPending;
        channelPending = {};
        for (var key in stale) {
            if (Object.prototype.hasOwnProperty.call(stale, key)) {
                stale[key](JSON.stringify({ ok: false, error: "соединение переустановлено" }));
            }
        }
        channel = port;
        try {
            port.onmessage = onChannelMessage;
            if (typeof port.start === "function") port.start();
        } catch (e) {
            log("channel attach failed", e && e.message);
        }
        if (channelDeadline) {
            clearTimeout(channelDeadline);
            channelDeadline = 0;
        }
        var queued = channelQueue;
        channelQueue = [];
        for (var i = 0; i < queued.length; i++) send(queued[i]);
        log("bridge channel attached");
        post({ type: "dsh-harness-ready" });
    });

    /**
     * Calls one bridge method and always resolves with { ok, data, error }.
     * Never rejects: a missing bridge is a normal state on a browser tab.
     *
     * A call made before the channel arrives is queued, so a panel that boots right
     * after the injection still gets its answer.
     */
    function call(name, arg) {
        return new Promise(function (resolve) {
            if (!TOKEN) {
                resolve({ ok: false, error: "нативный мост недоступен" });
                return;
            }
            var wire = arg;
            if (wire !== undefined && wire !== null && typeof wire !== "string") {
                wire = JSON.stringify(wire);
            }
            var entry = {
                name: name,
                arg: wire === undefined ? null : wire,
                resolve: function (raw) { settle(resolve, raw); }
            };
            if (!channel) {
                channelQueue.push(entry);
                if (!channelDeadline) {
                    channelDeadline = setTimeout(function () {
                        channelDeadline = 0;
                        var pendingCalls = channelQueue;
                        channelQueue = [];
                        for (var i = 0; i < pendingCalls.length; i++) {
                            pendingCalls[i].resolve({ ok: false, error: "нативный мост недоступен" });
                        }
                    }, CHANNEL_WAIT_MS);
                }
                return;
            }
            send(entry);
        });
    }

    /* The agent-done watcher below is a separate IIFE and has no token of its own: it
     * raises a DOM event and this closure, which holds the token, does the call. */
    document.addEventListener("hx-agent-finished", function (event) {
        var detail = (event && event.detail) || {};
        call("agentFinished", detail.title || "");
    });

    function esc(value) {
        return String(value === null || value === undefined ? "" : value)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;");
    }

    /* -------------------------------------------------------------- path rules */

    /* Mirrors `PathRules.normalizePath` (ui/PathRules.kt) one to one, so a path typed
     * into this panel, a path picked in the native picker and a path typed on the
     * native settings screen all end up identical. Native still validates on its own:
     * this is the UX half, not the security half.
     *
     *  1. absolute (`/`) only; NUL, the C0 control characters and DEL are refused;
     *  2. `.` is dropped, `..` is resolved, and a `..` that would walk above `/` is
     *     refused outright instead of being clamped;
     *  3. repeated `/` collapse and a trailing `/` disappears (`/a//b/` -> `/a/b`);
     *  4. `/` itself, `/proc`, `/sys`, `/dev`, `/system` and `/data` (and everything
     *     below them) are refused — the guest can write there, so one entry would hand
     *     it the device;
     *  5. the app's own private dirs need no extra rule here: `filesDir` lives under
     *     `/data`, which rule 4 already refuses (the Kotlin side adds them explicitly
     *     because it can ask for `Context.filesDir`).
     */

    var BLOCKED_ROOTS = ["/proc", "/sys", "/dev", "/system", "/data"];

    function isAsciiSpace(code) {
        return code === 32 || (code >= 9 && code <= 13);
    }

    /* `String.prototype.trim` also strips U+00A0 and friends, Kotlin's `trim` does not;
     * trimming only ASCII whitespace keeps both sides agreeing on "starts with /". */
    function trimAscii(value) {
        var start = 0;
        var end = value.length;
        while (start < end && isAsciiSpace(value.charCodeAt(start))) start += 1;
        while (end > start && isAsciiSpace(value.charCodeAt(end - 1))) end -= 1;
        return value.slice(start, end);
    }

    /**
     * @param {string} raw what the user typed or the picker returned.
     * @returns {{ok: boolean, path: string, reason: string}} `path` is the canonical
     *   path when `ok`, and `reason` is a short Russian explanation when not.
     */
    function normalizeScopePath(raw) {
        var value = typeof raw === "string" ? trimAscii(raw) : "";
        var i;
        if (!value) return { ok: false, path: "", reason: "путь пустой" };
        if (value.charAt(0) !== "/") {
            return { ok: false, path: "", reason: "нужен абсолютный путь, начиная с «/»" };
        }
        for (i = 0; i < value.length; i += 1) {
            var code = value.charCodeAt(i);
            if (code === 0 || code < 0x20 || code === 0x7f) {
                return { ok: false, path: "", reason: "в пути есть управляющие символы" };
            }
        }
        var parts = value.split("/");
        var segments = [];
        for (i = 0; i < parts.length; i += 1) {
            if (parts[i] === "" || parts[i] === ".") continue;
            if (parts[i] === "..") {
                if (!segments.length) return { ok: false, path: "", reason: "«..» выводит выше корня" };
                segments.pop();
                continue;
            }
            segments.push(parts[i]);
        }
        if (!segments.length) return { ok: false, path: "", reason: "нельзя выбрать корень «/»" };
        var path = "/" + segments.join("/");
        for (i = 0; i < BLOCKED_ROOTS.length; i += 1) {
            if (path === BLOCKED_ROOTS[i] || path.indexOf(BLOCKED_ROOTS[i] + "/") === 0) {
                return { ok: false, path: "", reason: "системный каталог " + BLOCKED_ROOTS[i] + " запрещён" };
            }
        }
        return { ok: true, path: path, reason: "" };
    }

    /**
     * Canonicalises a whole list and reports what had to be dropped.
     * @returns {{paths: string[], rejected: Array<{raw: string, reason: string}>}}
     */
    function sanitizePathList(paths) {
        var kept = [];
        var rejected = [];
        for (var i = 0; i < (paths || []).length; i += 1) {
            var verdict = normalizeScopePath(paths[i]);
            if (verdict.ok) {
                if (kept.indexOf(verdict.path) === -1) kept.push(verdict.path);
            } else {
                rejected.push({ raw: String(paths[i]), reason: verdict.reason });
            }
        }
        return { paths: kept, rejected: rejected };
    }

    /* ----------------------------------------------------------- normalizers */

    function normalizeRuntime(data) {
        if (!data) return null;
        var state = String(data.state || "unknown");
        return {
            state: state,
            label: RUNTIME_LABEL[state] || state,
            pid: Number(data.pid) || 0,
            url: String(data.url || "").replace(/token=[^&]+/, "token=…"),
            step: String(data.step || ""),
            message: String(data.message || ""),
            progress: typeof data.progress === "number" ? data.progress : 0,
            tail: String(data.tail || "")
        };
    }

    function normalizeScope(data) {
        if (!data) return null;
        return {
            mode: String(data.mode || "SDCARD").toUpperCase(),
            allowed: (data.allowed || data.allowedPaths || []).slice(),
            denied: (data.denied || data.deniedPaths || []).slice(),
            includeHome: data.includeHome === true,
            root: data.root === true || data.rootEnabled === true,
            rootState: String(data.rootState || "Unknown"),
            rootDetail: String(data.rootDetail || ""),
            roots: (data.paths || data.visibleRoots || []).slice()
        };
    }

    function draftOfScope(scope) {
        if (!scope) return null;
        return {
            mode: scope.mode,
            allowed: scope.allowed.slice(),
            denied: scope.denied.slice(),
            includeHome: scope.includeHome,
            root: scope.root
        };
    }

    /* ---------------------------------------------------------------- state */

    var S = {
        dialog: null,
        navBtn: null,
        panel: null,
        content: null,
        decorated: false,
        active: false,
        loading: false,
        runtime: null,
        runtimeBusy: false,
        scope: null,
        draft: null,
        scopeBusy: false,
        fullAck: false,
        rootsOpen: false,
        pendingPick: null,
        pathInput: { allowed: "", denied: "" },
        logOpen: false,
        resetArmed: false,
        flashText: "",
        flashKind: "",
        errors: {},
        observer: null,
        timers: { poll: null, flash: null },
        navCls: "",
        iconCls: "",
        labelCls: "",
        activeCls: ""
    };

    function flash(text, kind) {
        S.flashText = text || "";
        S.flashKind = kind || "";
        renderFlash();
        if (S.timers.flash) clearTimeout(S.timers.flash);
        if (text) {
            S.timers.flash = setTimeout(function () {
                S.timers.flash = null;
                S.flashText = "";
                S.flashKind = "";
                renderFlash();
            }, 6000);
        }
    }

    function clearTimers() {
        for (var key in S.timers) {
            if (S.timers[key]) {
                clearTimeout(S.timers[key]);
                S.timers[key] = null;
            }
        }
    }

    /* ------------------------------------------------------------- decorate */

    function classOf(el) {
        return (el.getAttribute("class") || "").trim();
    }

    /**
     * Adds the "Harness" nav cell and the panel to the live settings dialog.
     * Cloned class names are reused verbatim so the entry looks like the native
     * rows of the current frontend build even after a version bump.
     */
    function decorate(dialog) {
        var navList = dialog.querySelector('[class*="_navList"]');
        var content = dialog.querySelector('[class*="_content"]');
        var cells = dialog.querySelectorAll('[class*="_navCell"]');
        if (!navList || !content || !cells.length) {
            log("decorate skipped: dialog skeleton not ready");
            return false;
        }
        var sample = cells[0];
        for (var i = 0; i < cells.length; i++) {
            if (!/\bactive\b/i.test(classOf(cells[i]))) {
                sample = cells[i];
                break;
            }
        }
        var activeSample = dialog.querySelector('[class*="_navCell"][class*="_active"]');
        S.navCls = classOf(sample);
        var icon = sample.querySelector("svg");
        var label = sample.querySelector('[class*="_navLabel"]');
        S.iconCls = icon ? classOf(icon) : "";
        S.labelCls = label ? classOf(label) : "";
        S.activeCls = activeSample
            ? classOf(activeSample).split(/\s+/).filter(function (c) { return /active/i.test(c); }).join(" ")
            : "";
        if (S.activeCls === "") S.activeCls = "hx-set__nav-on";

        var btn = document.createElement("button");
        btn.type = "button";
        btn.className = S.navCls;
        btn.setAttribute(NAV_ATTR, "1");
        btn.setAttribute("aria-label", "Harness — запуск и доступ к файлам");
        btn.innerHTML =
            '<svg width="16" height="16" viewBox="0 0 16 16" fill="none" aria-hidden="true" stroke-width="1.3"' +
            (S.iconCls ? ' class="' + esc(S.iconCls) + '"' : "") + ">" +
            '<path d="M2.6 4.6h10.8M2.6 11.4h10.8" stroke="currentColor"></path>' +
            '<circle cx="5.8" cy="4.6" r="1.6" stroke="currentColor"></circle>' +
            '<circle cx="10.2" cy="11.4" r="1.6" stroke="currentColor"></circle>' +
            "</svg>" +
            '<span class="' + esc(S.labelCls) + '">Harness</span>';

        var panel = document.createElement("div");
        panel.className = PANEL_CLASS;
        panel.setAttribute("role", "tabpanel");
        panel.setAttribute("aria-label", "Harness");
        panel.innerHTML =
            '<div class="hx-set__group" data-hx-block="runtime"></div>' +
            '<div class="hx-set__group" data-hx-block="scope"></div>' +
            '<div class="hx-set__group" data-hx-block="maint"></div>' +
            '<div class="hx-set__flash" aria-live="polite"></div>';

        navList.appendChild(btn);
        content.appendChild(panel);

        S.dialog = dialog;
        S.navBtn = btn;
        S.panel = panel;
        S.content = content;
        S.decorated = true;

        btn.addEventListener("click", function (ev) {
            ev.preventDefault();
            ev.stopPropagation();
            activate();
        }, true);

        /* Leaving for one of the app's own tabs must drop `data-hx-harness-active`,
         * otherwise that attribute keeps hiding the app's panels: the nav would
         * highlight General while the dialog still shows Harness. */
        if (!navList.__hxNavBound) {
            navList.__hxNavBound = true;
            navList.addEventListener("click", function (ev) {
                var cell = ev.target && ev.target.closest ? ev.target.closest('[class*="_navCell"]') : null;
                if (cell && cell !== S.navBtn) deactivate();
            }, true);
        }

        panel.addEventListener("click", onPanelClick);
        panel.addEventListener("input", onPanelInput);
        panel.addEventListener("change", onPanelInput);

        log("decorated (v" + VERSION + "), nav clones: " + S.navCls);
        return true;
    }

    function teardown() {
        clearTimers();
        S.dialog = null;
        S.navBtn = null;
        S.panel = null;
        S.content = null;
        S.decorated = false;
        S.active = false;
        S.resetArmed = false;
        S.fullAck = false;
    }

    /* --------------------------------------------------------------- active */

    function activate() {
        if (!S.dialog || !S.panel) return;
        if (S.active) return;
        S.active = true;
        S.dialog.setAttribute(ACTIVE_ATTR, "1");
        if (S.navBtn) {
            S.navBtn.setAttribute("aria-current", "page");
            if (S.activeCls && S.navBtn.className.indexOf(S.activeCls) === -1) {
                S.navBtn.className = S.navCls + " " + S.activeCls;
            }
        }
        S.errors = {};
        loadAll();
        log("activated");
    }

    function deactivate() {
        S.active = false;
        if (S.navBtn) {
            S.navBtn.setAttribute("aria-current", "false");
            S.navBtn.className = S.navCls;
        }
        if (S.dialog) S.dialog.removeAttribute(ACTIVE_ATTR);
        clearTimers();
        S.resetArmed = false;
        log("deactivated");
    }

    /* ------------------------------------------------------------ load data */

    function loadAll() {
        S.loading = true;
        renderAll();
        Promise.all([call("runtimeState"), call("scopeState")]).then(function (res) {
            var runtime = res[0], scope = res[1];
            S.loading = false;
            if (runtime.ok) S.runtime = normalizeRuntime(runtime.data);
            else S.errors.runtime = runtime.error || "runtimeState не ответил";
            if (scope.ok) {
                S.scope = normalizeScope(scope.data);
                S.draft = draftOfScope(S.scope);
                S.fullAck = false;
            } else {
                S.errors.scope = scope.error || "scopeState не ответил";
            }
            renderAll();
            if (S.runtime && (S.runtime.state === "starting" || S.runtime.state === "bootstrapping")) {
                pollRuntime(0);
            }
        });
    }

    function refreshRuntime() {
        return call("runtimeState").then(function (result) {
            if (result.ok) {
                S.runtime = normalizeRuntime(result.data);
                S.errors.runtime = null;
            } else {
                S.errors.runtime = result.error || "runtimeState не ответил";
            }
            renderRuntime();
            renderMaint();
            return S.runtime;
        });
    }

    function refreshScope() {
        return call("scopeState").then(function (result) {
            if (!result.ok) {
                S.errors.scope = result.error || "scopeState не ответил";
                renderScope();
                return;
            }
            S.errors.scope = null;
            S.scope = normalizeScope(result.data);
            S.draft = draftOfScope(S.scope);
            S.fullAck = false;
            renderScope();
        });
    }

    function pollRuntime(attempt) {
        if (!S.active) return;
        if (attempt > 24) return;
        if (S.timers.poll) clearTimeout(S.timers.poll);
        S.timers.poll = setTimeout(function () {
            S.timers.poll = null;
            if (!S.active) return;
            refreshRuntime().then(function (runtime) {
                var state = runtime && runtime.state;
                if (state === "starting" || state === "bootstrapping") pollRuntime(attempt + 1);
            });
        }, 1600);
    }

    /* -------------------------------------------------------------- actions */

    function runRuntime(action, label) {
        if (S.runtimeBusy) return;
        S.runtimeBusy = true;
        S.flashText = label + "…";
        S.flashKind = "";
        renderRuntime();
        renderFlash();
        // Starting, stopping and restarting are confirmed on the phone: if the answer
        // takes a moment, say why instead of looking stuck.
        var hint = setTimeout(function () {
            if (S.runtimeBusy) flash(label + ": подтвердите действие на телефоне", "warn");
        }, 500);
        setTimeout(function () {
            call(action).then(function (result) {
                clearTimeout(hint);
                S.runtimeBusy = false;
                if (result.ok) {
                    S.runtime = normalizeRuntime(result.data);
                    S.errors.runtime = null;
                    flash(label + ": " + (S.runtime ? S.runtime.label : "готово"), "ok");
                    renderRuntime();
                    if (S.runtime && (S.runtime.state === "starting" || S.runtime.state === "bootstrapping")) {
                        pollRuntime(0);
                    }
                } else {
                    flash(label + ": " + humanError(result.error), "err");
                    renderRuntime();
                }
            });
        }, 60);
    }

    function scopeDirtyNow() {
        var scope = S.scope, draft = S.draft;
        if (!scope || !draft) return false;
        return (
            scope.mode !== draft.mode ||
            scope.includeHome !== draft.includeHome ||
            scope.root !== draft.root ||
            JSON.stringify(scope.allowed) !== JSON.stringify(draft.allowed) ||
            JSON.stringify(scope.denied) !== JSON.stringify(draft.denied)
        );
    }

    function applyScope() {
        var draft = S.draft;
        if (!draft || S.scopeBusy) return;
        /* Second gate before the payload leaves the page: an entry can also arrive from
         * a picked path or from a scope the app restored, so the lists are canonicalised
         * again here instead of trusting that they only ever came from `scope-add`.
         *
         * An invalid entry blocks the whole save rather than being dropped: dropping a
         * denied path would *widen* the scope behind the user's back, and the entry is
         * visible in the list with its own ✕ to remove it. */
        var checked = sanitizePathList(draft.allowed);
        var checkedDenied = sanitizePathList(draft.denied);
        if (checked.rejected.length || checkedDenied.rejected.length) {
            var dropped = checked.rejected.concat(checkedDenied.rejected);
            flash("Пути не отправлены: " + dropped[0].reason + " (" + dropped[0].raw + ")", "err");
            return;
        }
        draft.allowed = checked.paths;
        draft.denied = checkedDenied.paths;
        if (draft.mode === "SINGLE_DIR" && !draft.allowed.length) {
            flash("Одна папка требует ровно один каталог в списке", "err");
            return;
        }
        if (draft.mode === "FULL" && S.scope && S.scope.mode !== "FULL" && !S.fullAck) {
            flash("Подтвердите, что понимаете риск режима FULL", "err");
            return;
        }
        S.scopeBusy = true;
        renderScope();
        setTimeout(function () {
            call("setScope", JSON.stringify({
                mode: draft.mode,
                allowedPaths: draft.allowed,
                deniedPaths: draft.denied,
                includeHome: draft.includeHome,
                rootEnabled: draft.root
            })).then(function (result) {
                S.scopeBusy = false;
                if (result && result.confirm) {
                    // FULL access is granted by a native dialog on the phone, not by the
                    // page: the answer arrives later through onScopeApplied/onScopeDenied.
                    flash("Подтвердите полный доступ на телефоне…", "warn");
                    renderScope();
                    return;
                }
                if (!result.ok) {
                    flash("setScope: " + (result.error || "ошибка"), "err");
                    renderScope();
                    return;
                }
                S.scope = normalizeScope(result.data);
                S.draft = draftOfScope(S.scope);
                S.fullAck = false;
                renderScope();
                var running = S.runtime && S.runtime.state === "running";
                flash(running
                    ? "Сохранено. Работающий харнесс подхватит область после перезапуска."
                    : "Сохранено.", "ok");
            });
        }, 60);
    }

    function resetEnvironment() {
        if (S.scopeBusy) return;
        S.scopeBusy = true;
        renderMaint();
        setTimeout(function () {
            call("setScope", JSON.stringify({
                mode: "SDCARD",
                allowedPaths: [],
                deniedPaths: [],
                includeHome: false,
                rootEnabled: true
            })).then(function (result) {
                S.scopeBusy = false;
                S.resetArmed = false;
                if (!result.ok) {
                    flash("Сброс: " + (result.error || "ошибка"), "err");
                    renderMaint();
                    renderScope();
                    return;
                }
                S.scope = normalizeScope(result.data);
                S.draft = draftOfScope(S.scope);
                S.fullAck = false;
                renderScope();
                renderMaint();
                flash("Окружение сброшено: SDCARD, пустые списки, root включён.", "ok");
            });
        }, 60);
    }

    /* ---------------------------------------------------------- HarnessUI */

    window.HarnessUI = window.HarnessUI || {};

    /* Outcome of a scope change that the user confirmed on the native dialog.
     * Native answers with the same envelope setScope returns, so the happy path here is
     * identical to the direct call. */
    window.HarnessUI.onScopeApplied = function (payload) {
        S.scopeBusy = false;
        var result = payload;
        try {
            if (typeof payload === "string") result = JSON.parse(payload);
        } catch (e) {
            result = { ok: false, error: "плохой ответ телефона" };
        }
        if (!result || !result.ok) {
            flash("setScope: " + ((result && result.error) || "ошибка"), "err");
            renderScope();
            return;
        }
        S.scope = normalizeScope(result.data);
        S.draft = draftOfScope(S.scope);
        S.fullAck = false;
        renderScope();
        var running = S.runtime && S.runtime.state === "running";
        flash(running
            ? "Полный доступ разрешён. Работающий харнесс подхватит область после перезапуска."
            : "Полный доступ разрешён.", "ok");
    };

    window.HarnessUI.onScopeDenied = function (reason) {
        S.scopeBusy = false;
        flash("Полный доступ отменён" + (reason ? ": " + reason : ""), "warn");
        renderScope();
    };

    window.HarnessUI.onPathPicked = function (payload) {
        var path = payload && payload.path;
        if (!path || !S.pendingPick || !S.draft) return;
        /* The path comes from the system picker, so it is already a host path — but it
         * goes through the same rules as a typed one, because native and page must
         * never disagree about what may enter the list. */
        var verdict = normalizeScopePath(path);
        var kind = S.pendingPick;
        S.pendingPick = null;
        if (!verdict.ok) {
            flash("Путь отклонён: " + verdict.reason, "err");
            renderScope();
            return;
        }
        var list = kind === "denied" ? S.draft.denied : S.draft.allowed;
        if (list.indexOf(verdict.path) === -1) list.push(verdict.path);
        flash("Путь добавлен: " + verdict.path, "ok");
        renderScope();
    };

    /* --------------------------------------------------------------- render */

    function chip(kind, text) {
        return '<span class="hx-set__chip' + (kind ? " hx-set__chip--" + kind : "") + '">' +
            '<span class="hx-set__dot"></span>' + esc(text) + "</span>";
    }

    function group(title, sub, body, extra) {
        return '<div class="hx-set__title">' + esc(title) +
            (extra || "") + "</div>" +
            (sub ? '<div class="hx-set__sub">' + esc(sub) + "</div>" : "") + body;
    }

    function renderAll() {
        renderRuntime();
        renderScope();
        renderMaint();
        renderFlash();
    }

    function renderFlash() {
        if (!S.panel) return;
        var el = S.panel.querySelector(".hx-set__flash");
        if (!el) return;
        el.textContent = S.flashText || "";
        el.className = "hx-set__flash" +
            (S.flashKind ? " hx-set__flash--" + S.flashKind : "");
    }

    function block(name) {
        return S.panel ? S.panel.querySelector('[data-hx-block="' + name + '"]') : null;
    }

    function runtimeChip(runtime) {
        if (!runtime) return chip("", "нет данных");
        var kind = runtime.state === "running" ? "ok"
            : runtime.state === "failed" ? "err"
                : runtime.state === "stopped" ? "" : "warn";
        return chip(kind, runtime.label);
    }

    function renderRuntime() {
        var el = block("runtime");
        if (!el) return;
        if (S.errors.runtime && !S.runtime) {
            el.innerHTML = group("Среда выполнения", null,
                '<div class="hx-set__banner hx-set__banner--danger">' + esc(S.errors.runtime) + "</div>");
            return;
        }
        var runtime = S.runtime;
        if (!runtime) {
            el.innerHTML = group("Среда выполнения", null,
                '<div class="hx-set__banner">Загружаю состояние…</div>');
            return;
        }
        var detail = [];
        if (runtime.pid) detail.push("pid " + runtime.pid);
        if (runtime.url) detail.push(runtime.url.replace(/^https?:\/\//, ""));
        if (runtime.step && runtime.step !== runtime.label) detail.push(runtime.step);

        var closable = false;
        var body = '<div class="hx-set__card">' +
            '<div class="hx-set__row hx-set__row--stack">' +
            '<div class="hx-set__rowText"><div class="hx-set__rowTitle">Харнесс</div>' +
            '<div class="hx-set__rowDesc">' + (detail.length ? esc(detail.join(" · ")) : "нет процесса") + "</div></div>" +
            runtimeChip(runtime) +
            "</div>" +
            (runtime.state === "failed" && runtime.message
                ? '<div class="hx-set__row"><div class="hx-set__rowText"><div class="hx-set__rowDesc">' +
                esc(runtime.message) + "</div></div></div>"
                : "") +
            "</div>" +
            '<div class="hx-set__actions">' +
            '<button type="button" class="hx-set__btn hx-set__btn--primary" data-act="runtime-restart"' +
            (S.runtimeBusy ? " disabled" : "") + ">Перезапустить</button>" +
            '<button type="button" class="hx-set__btn" data-act="runtime-start"' +
            (S.runtimeBusy || runtime.state === "running" ? " disabled" : "") + ">Запустить</button>" +
            '<button type="button" class="hx-set__btn" data-act="runtime-stop"' +
            (S.runtimeBusy || runtime.state === "stopped" ? " disabled" : "") + ">Остановить</button>" +
            "</div>";
        el.innerHTML = group("Среда выполнения",
            "Харнесс работает в фоне; эти кнопки заменили нативный лаунчер.", body);
    }

    function modeRow(mode) {
        var checked = S.draft && S.draft.mode === mode.id;
        return '<button type="button" class="hx-set__mode" role="radio" aria-checked="' +
            (checked ? "true" : "false") + '" data-act="scope-mode" data-mode="' + mode.id + '">' +
            '<span class="hx-set__radio" aria-hidden="true"></span>' +
            '<span class="hx-set__modeText">' +
            '<span class="hx-set__rowTitle">' + esc(mode.name) +
            (mode.danger ? '<span class="hx-set__risk">RISK</span>' : "") + "</span>" +
            '<span class="hx-set__rowDesc">' + esc(mode.desc) + "</span>" +
            "</span></button>";
    }

    function pathList(kind, paths) {
        if (!paths.length) {
            return '<div class="hx-set__rowDesc">Список пуст.</div>';
        }
        var html = '<div class="hx-set__paths">';
        for (var i = 0; i < paths.length; i++) {
            html += '<div class="hx-set__path"><span class="hx-set__pathText" title="' + esc(paths[i]) + '">' +
                esc(paths[i]) + "</span>" +
                '<button type="button" class="hx-set__x" data-act="scope-path-remove" data-list="' + kind +
                '" data-index="' + i + '" aria-label="Убрать путь">✕</button></div>';
        }
        return html + "</div>";
    }

    function pathEditor(kind, label, placeholder) {
        var list = kind === "denied" ? (S.draft ? S.draft.denied : []) : (S.draft ? S.draft.allowed : []);
        return '<div class="hx-set__subTitle">' + esc(label) + "</div>" +
            pathList(kind, list) +
            '<div class="hx-set__inputRow">' +
            '<input type="text" class="hx-set__input hx-set__input--mono" data-bind="path-' + kind +
            '" placeholder="' + esc(placeholder || "/storage/emulated/0/…") + '" value="' +
            esc(S.pathInput[kind] || "") + '" aria-label="' + esc(label) + '">' +
            '<button type="button" class="hx-set__btn" data-act="scope-add" data-list="' + kind + '">+</button>' +
            "</div>" +
            '<div class="hx-set__inputRow">' +
            '<button type="button" class="hx-set__btn hx-set__btn--ghost" data-act="scope-pick" data-list="' +
            kind + '">Выбрать папку…</button></div>';
    }

    function renderScope() {
        var el = block("scope");
        if (!el) return;
        if (S.errors.scope && !S.scope) {
            el.innerHTML = group("Файлы и доступ", null,
                '<div class="hx-set__banner hx-set__banner--danger">' + esc(S.errors.scope) + "</div>");
            return;
        }
        if (!S.scope || !S.draft) {
            el.innerHTML = group("Файлы и доступ", null,
                '<div class="hx-set__banner">Загружаю область видимости…</div>');
            return;
        }
        var scope = S.scope, draft = S.draft;
        var dirty = scopeDirtyNow();

        var modes = '<div class="hx-set__modes" role="radiogroup" aria-label="Область видимости">';
        for (var i = 0; i < MODES.length; i++) modes += modeRow(MODES[i]);
        modes += "</div>";

        var rootChip = scope.rootState === "Available" ? chip("ok", "root: есть")
            : scope.rootState === "Denied" ? chip("warn", "root: отказано")
                : chip("", "root: неизвестно");

        var extra = "";
        if (draft.mode === "FULL") {
            extra = '<div class="hx-set__banner hx-set__banner--danger">' +
                "<b>FULL</b>: агент видит всё, что доступно процессу, включая личные файлы, " +
                "<code>.dsh/.credentials.yaml</code> и <code>settings.yaml</code>. " +
                "Списки путей не используются.</div>" +
                (scope.mode !== "FULL"
                    ? '<button type="button" class="hx-set__check' + (S.fullAck ? " hx-set__check--on" : "") +
                    '" data-act="scope-full-ack" role="checkbox" aria-checked="' + (S.fullAck ? "true" : "false") + '">' +
                    '<span class="hx-set__checkBox" aria-hidden="true"></span>' +
                    "<span>Понимаю, что агент сможет читать и менять любые доступные файлы.</span></button>"
                    : "");
        } else if (draft.mode === "WHITELIST") {
            extra = pathEditor("allowed", "Разрешённые пути");
        } else if (draft.mode === "BLACKLIST") {
            extra = pathEditor("denied", "Запрещённые пути", "/storage/emulated/0/…");
        } else if (draft.mode === "SINGLE_DIR") {
            extra = pathEditor("allowed", "Каталог (он же /work)", "/storage/emulated/0/Projects/…") +
                '<div class="hx-set__rowDesc">Используется первый путь. Соседи каталога и содержимое родителя скрыты.</div>';
        } else if (draft.mode === "SDCARD") {
            extra = '<div class="hx-set__rowDesc">Фиксированный набор: <code>/storage/emulated/0</code>, домашние каталоги ' +
                'Termux (только чтение) и постоянные пути харнесса — <code>$HOME</code> и его рабочая папка подключены ' +
                'всегда. Списки путей не используются.</div>';
        }

        var roots = "";
        if (scope.roots.length) {
            roots = '<div class="hx-set__row"><div class="hx-set__rowText">' +
                '<div class="hx-set__rowTitle">Видно: ' + scope.roots.length + " " +
                plural(scope.roots.length, "корень", "корня", "корней") + "</div>" +
                '<div class="hx-set__rowDesc">Пути, которые процесс получит после запуска.</div></div>' +
                '<button type="button" class="hx-set__btn hx-set__btn--ghost" data-act="scope-roots-toggle">' +
                (S.rootsOpen ? "Скрыть" : "Показать") + "</button></div>";
            if (S.rootsOpen) {
                roots += '<div class="hx-set__paths">' +
                    scope.roots.map(function (p) {
                        return '<div class="hx-set__path"><span class="hx-set__pathText">' + esc(p) + "</span></div>";
                    }).join("") + "</div>";
            }
        }

        var html = group("Файлы и доступ",
            "Что из файловой системы видит агент внутри контейнера.", "" +
            '<div class="hx-set__card">' + modes + "</div>" +
            extra +
            '<div class="hx-set__card">' +
            '<div class="hx-set__row"><div class="hx-set__rowText">' +
            '<div class="hx-set__rowTitle">Root-доступ</div>' +
            '<div class="hx-set__rowDesc">' +
            esc(scope.rootDetail || (scope.rootState === "Available" ? "su доступен" :
                scope.rootState === "Denied" ? "su отказан" : "состояние неизвестно")) + "</div></div>" +
            '<button type="button" class="hx-set__switch" role="switch" aria-checked="' +
            (draft.root ? "true" : "false") + '" data-act="scope-root-toggle" aria-label="Root-доступ"></button>' +
            "</div>" +
            '<div class="hx-set__row"><div class="hx-set__rowText">' +
            '<div class="hx-set__rowTitle">Доступ к Termux-дому</div>' +
            '<div class="hx-set__rowDesc">Подключает <code>~/.termux</code> и домашние каталоги Termux к песочнице ' +
            '(только чтение). <code>$HOME</code> харнесса и его рабочая папка подключены всегда — без них харнесс ' +
            'не стартует.</div></div>' +
            '<button type="button" class="hx-set__switch" role="switch" aria-checked="' +
            (draft.includeHome ? "true" : "false") + '" data-act="scope-home-toggle" aria-label="Доступ к Termux-дому"></button>' +
            "</div>" +
            roots +
            "</div>" +
            (scope.rootState !== "Available"
                ? '<div class="hx-set__banner">Без root видимость кооперативная: proot просто не монтирует лишние пути, ' +
                "но процесс с ptrace может обойти это. На проверенных ядрах харнессу нужен root, иначе настоящей изоляции соседей нет.</div>"
                : '<div class="hx-set__rowDesc">Root есть: соседние пути скрываются через mount namespace.</div>') +
            '<div class="hx-set__actions">' +
            '<button type="button" class="hx-set__btn hx-set__btn--primary" data-act="scope-apply"' +
            (dirty && !S.scopeBusy ? "" : " disabled") + ">" +
            (dirty ? "Применить изменения" : "Применить") + "</button>" +
            '<button type="button" class="hx-set__btn" data-act="scope-reset"' +
            (dirty || S.scopeBusy ? "" : " disabled") + ">Сбросить</button>" +
            "</div>" +
            '<div class="hx-set__rowDesc">Область применяется к следующему запуску; работающий процесс нужно перезапустить.</div>');
        el.innerHTML = html;
    }

    function plural(n, one, few, many) {
        var mod10 = n % 10, mod100 = n % 100;
        if (mod10 === 1 && mod100 !== 11) return one;
        if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return few;
        return many;
    }

    function renderMaint() {
        var el = block("maint");
        if (!el) return;
        var logHtml = "";
        if (S.logOpen) {
            var tail = S.runtime && S.runtime.tail ? S.runtime.tail : "Журнал пуст.";
            logHtml = '<pre class="hx-set__log">' + esc(tail) + "</pre>" +
                '<div class="hx-set__actions">' +
                '<button type="button" class="hx-set__btn" data-act="log-refresh">Обновить журнал</button></div>';
        }
        var resetHtml = S.resetArmed
            ? '<div class="hx-set__banner hx-set__banner--danger">Вернуть SDCARD, пустые списки путей и включённый root? ' +
            "Работающий харнесс подхватит это после перезапуска.</div>" +
            '<div class="hx-set__actions">' +
            '<button type="button" class="hx-set__btn hx-set__btn--primary" data-act="reset-env-confirm"' +
            (S.scopeBusy ? " disabled" : "") + ">Да, сбросить</button>" +
            '<button type="button" class="hx-set__btn" data-act="reset-env-cancel">Отмена</button></div>'
            : '<div class="hx-set__actions">' +
            '<button type="button" class="hx-set__btn hx-set__btn--ghost" data-act="reset-env">Сбросить окружение</button></div>';

        el.innerHTML = group("Обслуживание", null,
            '<div class="hx-set__card">' +
            '<div class="hx-set__row"><div class="hx-set__rowText">' +
            '<div class="hx-set__rowTitle">Журнал харнесса</div>' +
            '<div class="hx-set__rowDesc">Последние строки вывода dsh web и сервиса.</div></div>' +
            '<button type="button" class="hx-set__btn" data-act="log-toggle">' +
            (S.logOpen ? "Скрыть" : "Показать") + "</button></div>" +
            logHtml +
            "</div>" + resetHtml);
    }

    /* -------------------------------------------------------------- events */

    function onPanelClick(ev) {
        var target = ev.target && ev.target.closest ? ev.target.closest("[data-act]") : null;
        if (!target || !S.panel || !S.panel.contains(target)) return;
        var act = target.getAttribute("data-act");
        log("click", act);
        switch (act) {
            case "runtime-start":
                runRuntime("startHarness", "Запуск");
                return;
            case "runtime-stop":
                runRuntime("stopHarness", "Остановка");
                return;
            case "runtime-restart":
                runRuntime("restartHarness", "Перезапуск");
                return;
            case "scope-mode": {
                if (!S.draft) return;
                var mode = target.getAttribute("data-mode");
                S.draft.mode = mode;
                if (mode === "SINGLE_DIR" && S.draft.allowed.length > 1) {
                    S.draft.allowed = S.draft.allowed.slice(0, 1);
                }
                renderScope();
                return;
            }
            case "scope-root-toggle":
                if (!S.draft) return;
                S.draft.root = !S.draft.root;
                renderScope();
                return;
            case "scope-home-toggle":
                if (!S.draft) return;
                S.draft.includeHome = !S.draft.includeHome;
                renderScope();
                return;
            case "scope-full-ack":
                S.fullAck = !S.fullAck;
                renderScope();
                return;
            case "scope-add": {
                if (!S.draft) return;
                var kind = target.getAttribute("data-list");
                var raw = S.pathInput[kind] || "";
                var verdict = normalizeScopePath(raw);
                if (!verdict.ok) {
                    flash(verdict.reason.charAt(0).toUpperCase() + verdict.reason.slice(1), "err");
                    return;
                }
                var bucket = kind === "denied" ? S.draft.denied : S.draft.allowed;
                if (bucket.indexOf(verdict.path) === -1) bucket.push(verdict.path);
                S.pathInput[kind] = "";
                /* Say it when the path was rewritten, otherwise "/a/../b/" silently
                 * becomes "/b/" and the user never learns the rule. */
                if (verdict.path !== raw) flash("Путь приведён к " + verdict.path, "");
                renderScope();
                return;
            }
            case "scope-pick": {
                S.pendingPick = target.getAttribute("data-list");
                call("pickPath").then(function (result) {
                    if (!result.ok) {
                        S.pendingPick = null;
                        flash("pickPath: " + humanError(result.error), "err");
                        return;
                    }
                    flash("Выберите папку в системном диалоге…", "");
                });
                return;
            }
            case "scope-path-remove": {
                if (!S.draft) return;
                var list = target.getAttribute("data-list");
                var index = Number(target.getAttribute("data-index"));
                var paths = list === "denied" ? S.draft.denied : S.draft.allowed;
                if (index >= 0 && index < paths.length) paths.splice(index, 1);
                renderScope();
                return;
            }
            case "scope-roots-toggle":
                S.rootsOpen = !S.rootsOpen;
                renderScope();
                return;
            case "scope-apply":
                applyScope();
                return;
            case "scope-reset":
                S.pathInput.allowed = "";
                S.pathInput.denied = "";
                S.fullAck = false;
                refreshScope().then(function () { flash("Несохранённые изменения отменены", ""); });
                return;
            case "log-toggle":
                S.logOpen = !S.logOpen;
                renderMaint();
                if (S.logOpen) refreshRuntime();
                return;
            case "log-refresh":
                refreshRuntime().then(function () { flash("Журнал обновлён", ""); });
                return;
            case "reset-env":
                S.resetArmed = true;
                renderMaint();
                return;
            case "reset-env-cancel":
                S.resetArmed = false;
                renderMaint();
                return;
            case "reset-env-confirm":
                resetEnvironment();
                return;
            default:
                return;
        }
    }

    function onPanelInput(ev) {
        var target = ev.target;
        if (!target || !target.getAttribute) return;
        var bind = target.getAttribute("data-bind");
        if (!bind) return;
        if (bind === "path-allowed" || bind === "path-denied") {
            S.pathInput[bind === "path-denied" ? "denied" : "allowed"] = target.value;
        }
    }

    /* -------------------------------------------------------------- observer */

    var scheduled = false;

    function schedule() {
        if (scheduled) return;
        scheduled = true;
        setTimeout(function () {
            scheduled = false;
            tick();
        }, 80);
    }

    function tick() {
        var dialog = document.querySelector(DIALOG_SEL);
        if (!dialog) {
            if (S.dialog) {
                log("settings dialog closed");
                teardown();
            }
            return;
        }
        if (S.dialog !== dialog) {
            teardown();
            S.dialog = dialog;
        }
        if (!S.navBtn || !S.navBtn.isConnected || !S.panel || !S.panel.isConnected) {
            decorate(dialog);
        }
    }

    function boot() {
        try {
            tick();
            var observer = new MutationObserver(schedule);
            observer.observe(document.documentElement, { childList: true, subtree: true });
            S.observer = observer;
            log("booted (v" + VERSION + "); token=" + (TOKEN ? "yes" : "no") +
                " channel=" + (channel ? "open" : "waiting"));
        } catch (e) {
            log("boot failed:", e && e.message);
        }
    }

    /** Removes every trace of this module; only used by the dev injector. */
    function destroy() {
        try {
            if (S.observer) {
                S.observer.disconnect();
                S.observer = null;
            }
            clearTimers();
            if (S.navBtn && S.navBtn.parentNode) S.navBtn.parentNode.removeChild(S.navBtn);
            if (S.panel && S.panel.parentNode) S.panel.parentNode.removeChild(S.panel);
            if (S.dialog) S.dialog.removeAttribute(ACTIVE_ATTR);
            teardown();
            delete window[STATE_KEY];
            log("destroyed");
        } catch (e) {
            log("destroy failed:", e && e.message);
        }
    }

    if (window[STATE_KEY]) {
        try {
            window[STATE_KEY].apply();
            log("re-injected; existing instance reused");
        } catch (e) {
            log("re-injection failed:", e && e.message);
        }
        return;
    }

    /* `paths` is exposed for the same reason the state is: the dev injector and the
     * smoke test can check the rules against the Kotlin ones without a device. */
    window[STATE_KEY] = {
        version: VERSION,
        apply: tick,
        destroy: destroy,
        state: S,
        activate: activate,
        deactivate: deactivate,
        paths: { normalize: normalizeScopePath, sanitize: sanitizePathList }
    };

    if (document.body) {
        boot();
    } else {
        document.addEventListener("DOMContentLoaded", boot, { once: true });
    }
})();
/* ------------------------------------------------------------------ stats strip */

/*
 * The harness prints "N turns N steps · N tok/s · N tok · Cache hit N%" in its
 * composer dock, i.e. under the composer. On a phone that row ends up under the
 * on-screen keyboard, so it is lifted to the top of the chat as a thin status
 * strip under the header.
 *
 * This module does NOT rebuild the row: React's own node keeps updating its
 * numbers in place. All it publishes is the header height and a flag
 * (`data-hx-stats="top"` on <html>) that the CSS block in mobile-chat.css uses
 * to position and show the dock. Without the flag the dock stays hidden, which
 * is what the hero screen wants.
 */
(function () {
    "use strict";

    var KEY = "__hxStatsStrip";
    if (window[KEY]) {
        try { window[KEY].apply(); } catch (e) { /* keep the live instance */ }
        return;
    }

    var state = {
        observer: null,
        dockObserver: null,
        dockResize: null,
        dock: null,
        dockCheck: null,
        scheduled: false,
        header: null,
        resize: null,
        top: -1,
        height: -1,
        has: false
    };

    /* One stat scan per this many milliseconds, at most: the dock rewrites its text on
     * every streamed token and each record used to cost a full `querySelectorAll`. */
    var DOCK_SCAN_MS = 250;

    function log() {
        try {
            var args = Array.prototype.slice.call(arguments);
            args.unshift("[hx-stats]");
            console.log.apply(console, args);
        } catch (e) { /* diagnostics must never break the page */ }
    }

    function dockEl() {
        return document.querySelector("[data-composer-dock]");
    }

    function headerEl() {
        return document.querySelector('header[class*="_header"]') || document.querySelector("header");
    }

    function hasStats(dock) {
        if (!dock) return false;
        var stats = dock.querySelectorAll("[data-composer-stat]");
        for (var i = 0; i < stats.length; i++) {
            var label = stats[i].querySelector("[aria-label]");
            if ((stats[i].textContent || "").trim()) return true;
            if (label && (label.getAttribute("aria-label") || "").trim()) return true;
        }
        return false;
    }

    /* The row's *text* changes on every token ("N tok/s", "N tok"), but its height
     * does not, and a rect read forces layout. So the dock is watched separately and a
     * change only schedules work when the strip appears or disappears.
     *
     * `characterData` is kept on purpose: React writes that text in place
     * (`textNode.nodeValue = …`), so a strip that mounts empty and is filled a moment
     * later would never produce a `childList` record. The cost is that every token
     * produces a record, hence the scan below is coalesced to one per DOCK_SCAN_MS
     * instead of running per record. */
    function dockCheck() {
        if (state.dockCheck) return;
        state.dockCheck = setTimeout(function () {
            state.dockCheck = null;
            if (hasStats(state.dock) !== state.has) schedule();
        }, DOCK_SCAN_MS);
    }

    function bindDock(dock) {
        if (state.dock === dock) return;
        if (state.dockObserver) {
            try { state.dockObserver.disconnect(); } catch (e) { /* already gone */ }
            state.dockObserver = null;
        }
        if (state.dockResize) {
            try { state.dockResize.disconnect(); } catch (e) { /* already gone */ }
            state.dockResize = null;
        }
        state.dock = dock;
        if (!dock) return;
        try {
            state.dockObserver = new MutationObserver(dockCheck);
            state.dockObserver.observe(dock, {
                childList: true,
                subtree: true,
                characterData: true
            });
        } catch (e) {
            log("dock observer failed:", e && e.message);
        }
        /* A second, independent signal: the strip's height. The dock gains a pill
         * when a background job or a subagent starts, and the row can change height
         * without any childList record we act on (a label that finishes laying out,
         * a font swap). The reserved padding under the strip is keyed off that
         * height, so it has to follow the element, not a one-shot measurement. */
        if (window.ResizeObserver) {
            try {
                state.dockResize = new ResizeObserver(function () {
                    if (hasStats(state.dock) !== state.has) { schedule(); return; }
                    measureDock();
                });
                state.dockResize.observe(dock);
            } catch (e) {
                log("dock ResizeObserver unavailable:", e && e.message);
            }
        }
    }

    /* Publishes the strip height that the message list reserves. Always re-read:
     * while `data-hx-stats` is unset the dock is display:none and has no height. */
    function measureDock() {
        try {
            var dock = state.dock;
            if (!dock) return;
            var height = Math.round(dock.getBoundingClientRect().height);
            if (height > 0 && height !== state.height) {
                document.documentElement.style.setProperty("--hx-stats-h", height + "px");
                state.height = height;
            }
        } catch (e) {
            log("measure failed:", e && e.message);
        }
    }

    function apply() {
        try {
            var html = document.documentElement;
            var dock = dockEl();
            var header = headerEl();
            if (!hasStats(dock) || !header) {
                bindDock(dock || null);
                if (state.has || state.top !== -1) {
                    html.removeAttribute("data-hx-stats");
                    html.style.removeProperty("--hx-stats-top");
                    html.style.removeProperty("--hx-stats-h");
                    state.top = -1;
                    state.height = -1;
                    state.has = false;
                }
                return;
            }
            bindDock(dock);
            var top = Math.round(header.getBoundingClientRect().height);
            if (top !== state.top) {
                html.style.setProperty("--hx-stats-top", top + "px");
                state.top = top;
            }
            /* Shown only now: while display:none the dock has no height to measure. */
            html.setAttribute("data-hx-stats", "top");
            /* Measured on every pass, not once: a background-job pill appearing in the
             * slot makes the row taller, and a stale height left the first message
             * under the strip (and made the numbers look like they jumped). */
            measureDock();
            state.has = true;
        } catch (e) {
            log("apply failed:", e && e.message);
        }
    }

    function schedule() {
        if (state.scheduled) return;
        state.scheduled = true;
        setTimeout(function () {
            state.scheduled = false;
            apply();
        }, 120);
    }

    function bindHeader() {
        var header = headerEl();
        if (header === state.header) return;
        state.header = header;
        if (state.resize) {
            try { state.resize.disconnect(); } catch (e) { /* already gone */ }
            state.resize = null;
        }
        if (header && window.ResizeObserver) {
            try {
                state.resize = new ResizeObserver(schedule);
                state.resize.observe(header);
            } catch (e) {
                log("ResizeObserver unavailable:", e && e.message);
            }
        }
    }

    function start() {
        try {
            apply();
            bindHeader();
            /* Structural changes only: the per-token text churn is handled by the
             * dock observer, so this one must not carry `characterData`. */
            state.observer = new MutationObserver(function () {
                bindHeader();
                schedule();
            });
            state.observer.observe(document.body || document.documentElement, {
                childList: true,
                subtree: true
            });
            window.addEventListener("resize", schedule, { passive: true });
            window.addEventListener("orientationchange", schedule, { passive: true });
            /* Nothing mutates the DOM while the page is hidden, but the *viewport* can
             * change there (the keyboard or the system bar). Re-measure on the way back,
             * otherwise the strip keeps the offsets it had before. */
            document.addEventListener("visibilitychange", function () {
                if (!document.hidden) {
                    bindHeader();
                    schedule();
                }
            });
            log("started");
        } catch (e) {
            log("start failed:", e && e.message);
        }
    }

    window[KEY] = { apply: apply, state: state };

    if (document.body) {
        start();
    } else {
        document.addEventListener("DOMContentLoaded", start, { once: true });
    }
})();
/* ------------------------------------------------- "the answer is ready" ping */

/*
 * One notification the app posts: the agent has finished writing.
 *
 * Android has no idea when a turn ends (the conversation lives inside the harness
 * web app), so the page has to say it. The busy state is visible in the DOM: the
 * streaming markdown tail carries `[data-streaming]`, and the send button's
 * aria-label flips to a stop/abort wording while a turn is running. When both go
 * quiet for longer than a tool-call gap, the turn is over.
 *
 * Debounce matters: turns pause between tool calls and those pauses must not fire
 * a notification. A turn also has to have run for a moment before its end counts.
 */
(function () {
    "use strict";

    var GUARD = "__hxAgentDone";
    if (window[GUARD]) return;
    window[GUARD] = true;

    var IDLE_MS = 1500;     // quiet time that means "finished", longer than a tool gap
    var MIN_BUSY_MS = 700;  // ignore flashes shorter than this
    var POLL_MS = 400;

    var busySince = 0;
    var idleTimer = 0;      // armed when the turn looks over; its callback fires the ping
    var pollTimer = 0;      // the 400 ms interval
    var lastFired = 0;

    function isBusy() {
        if (document.querySelector("[data-streaming]")) return true;
        var seat = document.querySelector("[data-composer-seat], [data-composer-dock]");
        if (!seat) return false;
        var buttons = seat.querySelectorAll("button[aria-label]");
        for (var i = 0; i < buttons.length; i++) {
            var label = (buttons[i].getAttribute("aria-label") || "").toLowerCase();
            if (/stop|abort|останов|прерв|cancel/.test(label)) return true;
        }
        return false;
    }

    function fire() {
        var now = Date.now();
        if (now - lastFired < 4000) return;   // one ping per turn, not per repaint
        lastFired = now;
        // The settings section holds the page token, so it makes the call for us; a
        // DOM event keeps the secret in one closure. Best effort by design.
        try {
            document.dispatchEvent(new CustomEvent("hx-agent-finished", {
                detail: { title: document.title || "" }
            }));
        } catch (e) {
            /* the bridge is best effort: a missing bridge must never break the page */
        }
    }

    function tick() {
        var busy = isBusy();
        if (busy) {
            if (!busySince) busySince = Date.now();
            if (idleTimer) { clearTimeout(idleTimer); idleTimer = 0; }
            /* The poller itself keeps running here: it is the only thing that can
             * notice the turn has ended. (It used to be cleared at this point, which
             * killed the polling loop and with it every ping after the first turn.) */
            return;
        }
        if (!busySince) return;
        if (Date.now() - busySince < MIN_BUSY_MS) { busySince = 0; return; }
        if (idleTimer) return;
        /* While hidden, `setTimeout` may be throttled harder than the interval itself,
         * so once the turn is unambiguously over (both windows passed) the ping is
         * fired from the tick instead of being parked on a timer. */
        if (document.hidden && Date.now() - busySince >= MIN_BUSY_MS + IDLE_MS) {
            busySince = 0;
            fire();
            return;
        }
        idleTimer = setTimeout(function () {
            idleTimer = 0;
            if (isBusy()) return;         // a new turn started during the quiet window
            busySince = 0;
            fire();
        }, IDLE_MS);
    }

    function startPolling() {
        if (pollTimer) return;
        pollTimer = setInterval(tick, POLL_MS);
    }

    /* Deliberately NOT paused while the page is hidden: this ping is what tells the
     * app the turn ended while the user was elsewhere, so the one moment it must work
     * is exactly the moment the page is in the background. A visible page only gets a
     * catch-up tick, so a turn that finished while hidden does not wait for the next
     * interval to be noticed. */
    function onVisibilityChange() {
        if (!document.hidden) tick();
    }

    try {
        document.addEventListener("visibilitychange", onVisibilityChange);
    } catch (e) {
        /* ignore */
    }

    if (document.body) {
        startPolling();
    } else {
        document.addEventListener("DOMContentLoaded", startPolling, { once: true });
    }
})();

/* ------------------------------------------------------------ motion: messages */

/*
 * Marks messages that arrive while the chat is open, so the CSS `hx-enter`
 * animation plays for them and not for the whole session on open.
 *
 * Deliberate limits, because a janky entrance is worse than no entrance:
 *  - a batch of more than three nodes is a session switch, not a live message, and
 *    is left alone (no waterfall of animations on open),
 *  - only the added node itself is marked, never the flow container,
 *  - the class is removed on `animationend`, so it cannot re-trigger on re-render,
 *  - with `prefers-reduced-motion: reduce` the observer is never installed.
 */

(function () {
    "use strict";

    if (window.__hxMotion) return;
    window.__hxMotion = true;

    var ENTER = "hx-enter";
    var MAX_BATCH = 3;
    var reduce = false;
    try {
        reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    } catch (e) {
        reduce = false;
    }
    if (reduce) return;

    function mark(node) {
        if (!node || node.nodeType !== 1) return;
        if (!node.hasAttribute || !node.hasAttribute("data-chat-flow-kind")) return;
        node.classList.add(ENTER);
        node.addEventListener(
            "animationend",
            function () {
                node.classList.remove(ENTER);
            },
            { once: true },
        );
    }

    function onRecords(records) {
        var batch = [];
        for (var i = 0; i < records.length; i++) {
            var added = records[i].addedNodes;
            for (var j = 0; j < added.length; j++) {
                var node = added[j];
                if (node && node.nodeType === 1 && node.hasAttribute && node.hasAttribute("data-chat-flow-kind")) {
                    batch.push(node);
                }
            }
        }
        if (batch.length === 0 || batch.length > MAX_BATCH) return;
        for (var k = 0; k < batch.length; k++) mark(batch[k]);
    }

    var observer = new MutationObserver(onRecords);

    function start() {
        var flow = document.querySelector("[data-chat-flow]");
        if (!flow) {
            setTimeout(start, 600);
            return;
        }
        observer.observe(flow, { childList: true, subtree: true });
    }

    if (document.body) start();
    else
        document.addEventListener("DOMContentLoaded", start, { once: true });
})();


/* -------------------------------------------------- motion: micro-interactions */

/*
 * The CSS animations need three facts the stylesheet cannot know:
 *   1. which tab is selected and where it sits (the sliding pill),
 *   2. when the send button became a stop button (the pop), and when a copy
 *      button was pressed (the green confirmation).
 *
 * Everything here is optional: if an anchor is missing, the matching CSS simply
 * never activates and the stock appearance stays. Nothing polls faster than
 * 400 ms and every observer is disconnected with the document.
 */
(function () {
    "use strict";

    var GUARD = "__hxMicroMotion";
    if (window[GUARD]) return;
    window[GUARD] = true;

    var reduce = false;
    try {
        reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    } catch (e) {
        reduce = false;
    }
    if (reduce) return;

    /* ------------------------------------------------------- 1. tab indicator */

    var tabs = {
        host: null,
        observer: null,
        resize: null,
    };

    function syncTabs() {
        var host = tabs.host;
        if (!host || !host.isConnected) return;
        var active = null;
        try {
            active = host.querySelector('[aria-selected="true"],[aria-current="true"],[data-active="true"]');
        } catch (e) {
            active = null;
        }
        if (!active) {
            host.removeAttribute("data-hx-tabs-ready");
            return;
        }
        var hostBox = host.getBoundingClientRect();
        var tabBox = active.getBoundingClientRect();
        if (hostBox.width < 1 || tabBox.width < 1 || tabBox.height < 1) {
            host.removeAttribute("data-hx-tabs-ready");
            return;
        }
        host.style.setProperty("--hx-tab-x", tabBox.left - hostBox.left + "px");
        host.style.setProperty("--hx-tab-y", tabBox.top - hostBox.top + "px");
        host.style.setProperty("--hx-tab-w", tabBox.width + "px");
        host.style.setProperty("--hx-tab-h", tabBox.height + "px");
        host.setAttribute("data-hx-tabs-ready", "");
    }

    function bindTabs() {
        var host = document.querySelector("[data-conversation-tabs]");
        if (!host) return false;
        if (tabs.host === host && host.isConnected) {
            syncTabs();
            return true;
        }
        if (tabs.observer) tabs.observer.disconnect();
        tabs.host = host;
        syncTabs();
        try {
            tabs.observer = new MutationObserver(function () {
                syncTabs();
            });
            tabs.observer.observe(host, {
                attributes: true,
                childList: true,
                subtree: true,
                attributeFilter: ["aria-selected", "aria-current", "class", "style"],
            });
            if (window.ResizeObserver) {
                tabs.resize = new ResizeObserver(function () {
                    syncTabs();
                });
                tabs.resize.observe(host);
            }
            window.addEventListener("resize", syncTabs);
        } catch (e) {
            /* observers are an optimisation, the initial sync already ran */
        }
        return true;
    }


    /* --------------------------------------------------- 2. send <-> stop swap */

    var lastComposer = "";
    var composerTimer = 0;

    function composerSignature() {
        var seat = document.querySelector("[data-composer-seat],[data-composer-dock]");
        if (!seat) return "";
        var button = seat.querySelector("button[aria-label]");
        if (!button) return "";
        return (button.getAttribute("aria-label") || "") + "|" + (button.textContent || "").trim();
    }

    function syncComposer() {
        var signature = composerSignature();
        if (!signature || signature === lastComposer) {
            lastComposer = signature;
            return;
        }
        lastComposer = signature;
        var seat = document.querySelector("[data-composer-seat],[data-composer-dock]");
        if (!seat) return;
        var button = seat.querySelector("button[aria-label]");
        if (!button) return;
        button.classList.remove("hx-pop");
        /* Force a restart: two swaps in a row must both animate. */
        void button.offsetWidth;
        button.classList.add("hx-pop");
        window.setTimeout(function () {
            button.classList.remove("hx-pop");
        }, 400);
    }

    /* ------------------------------------------------------ 3. copy feedback */

    document.addEventListener(
        "click",
        function (event) {
            var node = event.target;
            var button = null;
            try {
                button = node && node.closest ? node.closest('button,[role="button"]') : null;
            } catch (e) {
                button = null;
            }
            if (!button) return;
            var label = ((button.getAttribute("aria-label") || "") + " " + (button.textContent || "")).toLowerCase();
            if (!/copy|копир|скопир/.test(label)) return;
            if (reduce) return;
            button.classList.remove("hx-copied");
            void button.offsetWidth;
            button.classList.add("hx-copied");
            window.setTimeout(function () {
                button.classList.remove("hx-copied");
            }, 1300);
        },
        true,
    );

    /* ------------------------------------------------------------- scheduler */

    var tickTimer = 0;

    function tick() {
        try {
            if (!bindTabs()) {
                /* The tablist appears when a conversation opens. */
            }
            syncComposer();
        } catch (e) {
            /* never let an animation break the page */
        }
    }

    /* This loop only syncs UI that is measured from the DOM (the sliding tab pill and
     * the send/stop pop), so it is worthless while the page is hidden — the rects read
     * 0 there — and it is exactly where a phone burns battery in the background. */
    function start() {
        if (tickTimer) return;
        tick();
        tickTimer = window.setInterval(tick, 400);
    }

    function stop() {
        if (!tickTimer) return;
        window.clearInterval(tickTimer);
        tickTimer = 0;
    }

    /* On the way back the first tick is the important one: the conversation may have
     * finished, the tab may have changed or the keyboard may have resized the shell
     * while we were hidden, and the pill/button have to be re-synced immediately, not
     * 400 ms later. */
    function syncVisibility() {
        if (document.hidden) stop();
        else start();
    }

    try {
        document.addEventListener("visibilitychange", syncVisibility);
    } catch (e) {
        /* ignore */
    }

    if (document.body) syncVisibility();
    else document.addEventListener("DOMContentLoaded", syncVisibility, { once: true });
})();

/* ---------------------------------------------------- Enter = newline, not send */

/*
 * On a phone the on-screen keyboard's Enter is the only "big" key, and the
 * harness sends the message on it. The owner wants Enter to behave like
 * Shift+Enter (new line) and sending to stay on the button.
 *
 * The composer is NOT a textarea: it is a Lexical contenteditable
 * (`div[data-composer-input][role=textbox]`), so there is no DOM value to edit
 * and no native newline to rely on. The shell also registers Enter as a fixed
 * shortcut on `window` (send) next to Shift+Enter (newline), and Lexical itself
 * owns the paragraph model.
 *
 * Therefore this module does not insert anything by hand. It swallows the plain
 * Enter (capture phase on window and document, before the shortcut dispatcher's
 * bubble listener) and re-dispatches the same press as a Shift+Enter at the
 * editor. Lexical then performs its own line break, the editor state stays
 * consistent, and the "send" shortcut cannot match a press it never sees.
 *
 * Details that matter:
 *  - the replayed event is non-cancelable, so the shortcut layer cannot mark it
 *    `defaultPrevented` before Lexical looks at it;
 *  - a replayed event carries `__hxReplay`, otherwise this listener would eat
 *    its own event and loop forever;
 *  - Shift/Ctrl/Alt/Meta+Enter, IME composition and every field outside the
 *    composer are passed through untouched;
 *  - if a future frontend drops Lexical, the textarea/contenteditable fallbacks
 *    keep the same behaviour instead of doing nothing (which is what a swallowed
 *    Enter looked like in the first attempt).
 */
(function () {
    "use strict";

    var GUARD = "__hxEnterNewline";
    if (window[GUARD]) return;
    window[GUARD] = true;

    var SCOPE = "[data-composer-input],[data-composer-card],[data-composer-dock],[data-composer-seat]";

    function log(message) {
        try {
            console.log("[skin] enter: " + message);
        } catch (e) {
            /* console is best effort */
        }
    }

    function inComposer(node) {
        try {
            return !!(node && node.closest && node.closest(SCOPE));
        } catch (e) {
            return false;
        }
    }

    function isTextEntry(node) {
        if (!node) return false;
        var tag = (node.tagName || "").toLowerCase();
        if (tag === "textarea") return true;
        if (tag === "input") {
            var type = (node.getAttribute("type") || "text").toLowerCase();
            return type === "text" || type === "search" || type === "url" || type === "";
        }
        return node.isContentEditable === true || node.getAttribute("role") === "textbox";
    }

    /* innerHTML, not textContent: a soft line break can be a <br>, which adds no
     * text at all, and comparing text would then look like "nothing happened"
     * and trigger the fallback on top of a successful replay. */
    function contentSize(node) {
        try {
            var value = node.value;
            if (typeof value === "string") return value.length;
            return (node.innerHTML || "").length;
        } catch (e) {
            return 0;
        }
    }

    /* Replaying the press is the whole point: Lexical, the shortcut layer and the
     * draft store all react to the real event path, and we do not have to guess
     * how the editor models a paragraph. */
    function replayAsShiftEnter(node) {
        try {
            var event = new KeyboardEvent("keydown", {
                key: "Enter",
                code: "Enter",
                shiftKey: true,
                bubbles: true,
                cancelable: false,
                composed: true,
            });
            Object.defineProperty(event, "__hxReplay", { value: true });
            node.dispatchEvent(event);
            return true;
        } catch (e) {
            log("replay failed: " + (e && e.message));
            return false;
        }
    }

    function insertFallback(node) {
        try {
            node.focus();
            if (document.execCommand && document.execCommand("insertLineBreak")) return true;
        } catch (e) {
            /* ignore */
        }
        try {
            if (typeof node.value === "string" && typeof node.selectionStart === "number") {
                node.setRangeText("\n", node.selectionStart, node.selectionEnd, "end");
                node.dispatchEvent(new Event("input", { bubbles: true }));
                return true;
            }
        } catch (e) {
            /* ignore */
        }
        try {
            var selection = window.getSelection();
            if (!selection || selection.rangeCount === 0) return false;
            var range = selection.getRangeAt(0);
            range.deleteContents();
            var br = document.createElement("br");
            range.insertNode(br);
            range.setStartAfter(br);
            range.collapse(true);
            selection.removeAllRanges();
            selection.addRange(range);
            return true;
        } catch (e) {
            return false;
        }
    }

    function handle(node) {
        var before = contentSize(node);
        var replayed = replayAsShiftEnter(node);
        /* Lexical applies the break synchronously, but a frame of slack costs
         * nothing and covers the undo-group batching path. */
        window.setTimeout(function () {
            if (contentSize(node) !== before) return;
            if (insertFallback(node)) {
                log(replayed ? "replay ignored, fallback inserted" : "fallback inserted");
            } else {
                log("could not insert a line break");
            }
        }, 32);
    }

    function onKeydown(event) {
        if (event.__hxReplay === true) return;
        if (event.key !== "Enter" && event.keyCode !== 13) return;
        if (event.isComposing || event.keyCode === 229) return;
        if (event.shiftKey || event.ctrlKey || event.altKey || event.metaKey) return;
        var target = event.target;
        if (!inComposer(target) || !isTextEntry(target)) return;
        event.stopPropagation();
        event.preventDefault();
        handle(target);
    }

    /* Window capture runs before the shell's own bubble listener on window and
     * before Lexical's listener on the editor root; the document listener covers
     * the case where the shell binds earlier on window than we do. */
    window.addEventListener("keydown", onKeydown, true);
    document.addEventListener("keydown", onKeydown, true);

    log("installed");
})();
/* ------------------------------------------------------- code & image viewer */

/*
 * "Посмотреть код или картинку, не выходя из приложения."
 *
 * The harness expands a tool call into its own body, and on a phone that body is
 * often empty: the desktop layout puts a preview into a side pane, and a narrow
 * layout has no pane at all — the arrow turns, nothing appears. This module does
 * not try to re-implement the harness's tool views. It wraps what is already in
 * the DOM (every image, every code block) in one full-screen overlay that belongs
 * to the app: pinch is off in this WebView, so zoom is done with buttons, and the
 * text gets a real monospace scroll area instead of a 200px window.
 *
 * Contents go in through textContent / src only — never innerHTML.
 */
(function () {
    "use strict";

    var KEY = "__hxViewer";
    if (window[KEY]) return;
    window[KEY] = true;

    var MAX_TEXT = 400000;
    var MAX_ZOOM = 8;
    var MIN_ZOOM = 0.25;

    var root = null;
    var titleEl = null;
    var bodyEl = null;
    var preEl = null;
    var imgEl = null;
    var copiedEl = null;
    var zoom = 1;

    function log() {
        try {
            var args = Array.prototype.slice.call(arguments);
            args.unshift("[hx-viewer]");
            console.log.apply(console, args);
        } catch (e) { /* diagnostics must never break the page */ }
    }

    function button(label, title, fn, extra) {
        var b = document.createElement("button");
        b.type = "button";
        b.className = "hx-viewer__btn" + (extra ? " " + extra : "");
        b.textContent = label;
        b.title = title;
        b.setAttribute("aria-label", title);
        b.addEventListener("click", function (event) {
            event.preventDefault();
            event.stopPropagation();
            fn();
        });
        return b;
    }

    function build() {
        if (root) return;
        root = document.createElement("div");
        root.className = "hx-viewer";
        root.hidden = true;
        root.setAttribute("role", "dialog");
        root.setAttribute("aria-modal", "true");
        root.setAttribute("aria-label", "Просмотр");

        var bar = document.createElement("div");
        bar.className = "hx-viewer__bar";

        titleEl = document.createElement("span");
        titleEl.className = "hx-viewer__title";
        bar.appendChild(titleEl);

        var tools = document.createElement("div");
        tools.className = "hx-viewer__tools";
        tools.appendChild(button("\u2212", "Уменьшить", function () { setZoom(zoom / 1.5); }, "hx-viewer__zoom"));
        tools.appendChild(button("+", "Увеличить", function () { setZoom(zoom * 1.5); }, "hx-viewer__zoom"));
        tools.appendChild(button("1:1", "Сбросить масштаб", function () { setZoom(1); }, "hx-viewer__zoom"));
        tools.appendChild(button("copy", "Скопировать текст", copy, "hx-viewer__copy"));
        tools.appendChild(button("\u2715", "Закрыть", close));
        bar.appendChild(tools);

        bodyEl = document.createElement("div");
        bodyEl.className = "hx-viewer__body";

        preEl = document.createElement("pre");
        preEl.className = "hx-viewer__code";
        imgEl = document.createElement("img");
        imgEl.className = "hx-viewer__image";
        imgEl.alt = "";

        bodyEl.appendChild(preEl);
        bodyEl.appendChild(imgEl);

        root.appendChild(bar);
        root.appendChild(bodyEl);
        /* Tapping the empty area around the content closes, like a photo viewer. */
        root.addEventListener("click", function (event) {
            if (event.target === root || event.target === bodyEl) close();
        });

        copiedEl = document.createTextNode("");
        bar.appendChild(copiedEl);

        document.body.appendChild(root);
    }

    function setZoom(value) {
        zoom = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, value));
        if (imgEl) imgEl.style.transform = "scale(" + zoom + ")";
    }

    function flash(text) {
        if (!copiedEl) return;
        copiedEl.nodeValue = text;
        setTimeout(function () { if (copiedEl) copiedEl.nodeValue = ""; }, 1200);
    }

    function copy() {
        var text = preEl && !preEl.hidden ? (preEl.textContent || "") : "";
        if (!text) return;
        var done = function () { flash("  скопировано"); };
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                navigator.clipboard.writeText(text).then(done, fallback);
                return;
            }
        } catch (e) { /* fall through */ }
        fallback();

        function fallback() {
            /* WebView has no clipboard API on every build; a selection + the old
             * command is the only path left, and it is best effort by design. */
            try {
                var range = document.createRange();
                range.selectNodeContents(preEl);
                var sel = window.getSelection();
                sel.removeAllRanges();
                sel.addRange(range);
                document.execCommand("copy");
                sel.removeAllRanges();
                done();
            } catch (e) {
                flash("  не удалось");
            }
        }
    }

    function open(kind, title) {
        build();
        root.dataset.kind = kind;
        titleEl.textContent = title || "";
        preEl.hidden = kind !== "code";
        imgEl.hidden = kind !== "image";
        zoom = 1;
        if (imgEl) imgEl.style.transform = "none";
        root.hidden = false;
        document.documentElement.setAttribute("data-hx-viewer", "1");
        bodyEl.scrollTop = 0;
        bodyEl.scrollLeft = 0;
    }

    function openCode(text, title) {
        var value = (text || "").replace(/\s+$/, "");
        if (!value) return false;
        if (value.length > MAX_TEXT) {
            value = value.slice(0, MAX_TEXT) + "\n… (обрезано: " + text.length + " символов)";
        }
        open("code", title || "код");
        preEl.textContent = value;
        return true;
    }

    function openImage(src, title) {
        if (!src) return false;
        open("image", title || "картинка");
        imgEl.src = src;
        return true;
    }

    function close() {
        if (!root || root.hidden) return;
        root.hidden = true;
        preEl.textContent = "";
        imgEl.removeAttribute("src");
        document.documentElement.removeAttribute("data-hx-viewer");
    }

    function fileName(text) {
        var first = (text || "").split("\n", 1)[0] || "";
        first = first.trim();
        return first.length > 0 && first.length <= 80 ? first : "код";
    }

    function onClick(event) {
        var target = event.target;
        if (!target || !target.closest) return;
        if (target.closest(".hx-viewer")) return;
        var flow = document.querySelector("[data-chat-flow]");
        if (!flow || !flow.contains(target)) return;

        var img = target.closest("img");
        if (img && img.src) {
            /* Icons and avatars live in the same flow: only a real picture earns the
             * overlay, otherwise every emoji-sized glyph would open a blank screen. */
            var w = img.naturalWidth || img.clientWidth || 0;
            var h = img.naturalHeight || img.clientHeight || 0;
            var cls = (img.getAttribute("class") || "").toLowerCase();
            if (w >= 48 && h >= 48 && cls.indexOf("avatar") < 0 && cls.indexOf("icon") < 0) {
                event.preventDefault();
                event.stopPropagation();
                openImage(img.currentSrc || img.src, img.getAttribute("alt") || "картинка");
            }
            return;
        }

        /* A button inside the block owns the tap (copy / expand); leave it alone. */
        if (target.closest("button, [role=\"button\"]")) return;

        var block = target.closest(".md-code-block, pre");
        if (block) {
            var text = block.querySelector("code") ? block.innerText : block.innerText;
            if (text && text.trim()) {
                event.preventDefault();
                event.stopPropagation();
                openCode(text, fileName(text));
            }
        }
    }

    function onKey(event) {
        if (event.key === "Escape" || event.key === "Esc") close();
    }

    try {
        document.addEventListener("click", onClick, true);
        document.addEventListener("keydown", onKey, true);
        log("installed");
    } catch (e) {
        log("install failed:", e && e.message);
    }
})();