/*! TanStack Hotkeys 1.0.0 (MIT). See TanStack-Hotkeys-LICENSE.txt. */
var AvaNevisHotkeys = (() => {
  var __defProp = Object.defineProperty;
  var __getOwnPropDesc = Object.getOwnPropertyDescriptor;
  var __getOwnPropNames = Object.getOwnPropertyNames;
  var __hasOwnProp = Object.prototype.hasOwnProperty;
  var __export = (target, all) => {
    for (var name in all)
      __defProp(target, name, { get: all[name], enumerable: true });
  };
  var __copyProps = (to, from, except, desc) => {
    if (from && typeof from === "object" || typeof from === "function") {
      for (let key of __getOwnPropNames(from))
        if (!__hasOwnProp.call(to, key) && key !== except)
          __defProp(to, key, { get: () => from[key], enumerable: !(desc = __getOwnPropDesc(from, key)) || desc.enumerable });
    }
    return to;
  };
  var __toCommonJS = (mod) => __copyProps(__defProp({}, "__esModule", { value: true }), mod);

  // tanstack-hotkeys-entry.js
  var tanstack_hotkeys_entry_exports = {};
  __export(tanstack_hotkeys_entry_exports, {
    getHotkeyManager: () => getHotkeyManager
  });

  // package/dist/constants.js
  var MODIFIER_ORDER = [
    "Control",
    "Alt",
    "Shift",
    "Meta"
  ];
  var MODIFIER_ALIASES = {
    Control: "Control",
    Ctrl: "Control",
    control: "Control",
    ctrl: "Control",
    Shift: "Shift",
    shift: "Shift",
    Alt: "Alt",
    Option: "Alt",
    alt: "Alt",
    option: "Alt",
    Command: "Meta",
    Cmd: "Meta",
    Meta: "Meta",
    command: "Meta",
    cmd: "Meta",
    meta: "Meta",
    OS: "Meta",
    os: "Meta",
    Win: "Meta",
    win: "Meta",
    CommandOrControl: "Mod",
    Mod: "Mod",
    commandorcontrol: "Mod",
    mod: "Mod"
  };
  var PUNCTUATION_CODE_MAP = {
    Backquote: "`",
    Backslash: "\\",
    BracketLeft: "[",
    BracketRight: "]",
    Comma: ",",
    Equal: "=",
    Minus: "-",
    Period: ".",
    Quote: "'",
    Semicolon: ";",
    Slash: "/"
  };
  function isSingleLetterKey(key) {
    return new RegExp("^\\p{Letter}$", "u").test(key);
  }
  function normalizeKeyName(key) {
    if (!key) return "";
    if (isSingleLetterKey(key)) {
      if (key === "\u0131" || key === "\u017F") return key;
      const upper = key.toUpperCase();
      return [...upper].length === 1 ? upper : key;
    }
    return key === " " ? "Space" : key;
  }
  var DEFAULT_SEQUENCE_TIMEOUT = 1e3;

  // package/dist/_constants.js
  var GLOBAL_SCOPE = "global";
  var defaultHotkeyOptions = {
    capture: false,
    preventDefault: true,
    stopPropagation: true,
    eventType: "keydown",
    enabled: true,
    ignoreInputs: "auto",
    conflictBehavior: "warn",
    scope: GLOBAL_SCOPE
  };
  var NAMED_CODE_KEYS = {
    NumpadAdd: "+",
    NumpadSubtract: "-",
    NumpadMultiply: "*",
    NumpadDivide: "/",
    NumpadDecimal: ".",
    NumpadEnter: "Enter",
    Space: "Space"
  };
  var NUMPAD_KEY_VALUES = {
    NumpadBackspace: "Backspace",
    NumpadClear: "Clear",
    NumpadComma: ",",
    NumpadEqual: "=",
    NumpadHash: "#",
    NumpadParenLeft: "(",
    NumpadParenRight: ")",
    NumpadStar: "*"
  };
  var US_SHIFTED = '~_+{}|:"<>?';
  var US_UNSHIFTED = "`-=[]\\;',./";
  var NON_TYPING_KEY = /^(F([1-9]|1\d|2[0-4])$|Audio|Browser|Launch|Media)/;
  var FOLLOW_EVENTS = [
    "focus",
    "focusin",
    "keydown",
    "keyup"
  ];
  var VERTICAL_KEYS = ["ArrowUp", "ArrowDown"];
  var HORIZONTAL_KEYS = ["ArrowLeft", "ArrowRight"];
  var ENTER_KEYS = ["Enter"];
  var SPACE_KEYS = ["Space"];
  var ACTIVATION_KEYS = ["Enter", "Space"];
  var TYPEAHEAD = "typeahead";
  var MENU_KEYS = [
    "ArrowUp",
    "ArrowDown",
    "ArrowLeft",
    "ArrowRight",
    "Home",
    "End",
    "Enter",
    "Space",
    TYPEAHEAD
  ];
  var COMBOBOX_KEYS = [
    "ArrowUp",
    "ArrowDown",
    "Home",
    "End",
    "Enter",
    "Space",
    TYPEAHEAD
  ];
  var GRID_KEYS = [
    "ArrowUp",
    "ArrowDown",
    "ArrowLeft",
    "ArrowRight",
    "Home",
    "End",
    "PageUp",
    "PageDown",
    "Enter",
    "Space"
  ];
  var RADIO_KEYS = [
    "ArrowUp",
    "ArrowDown",
    "ArrowLeft",
    "ArrowRight",
    "Space"
  ];
  var NAVIGATION_KEYS = [
    "ArrowUp",
    "ArrowDown",
    "ArrowLeft",
    "ArrowRight",
    "Home",
    "End",
    "PageUp",
    "PageDown"
  ];
  var SPIN_KEYS = [
    "ArrowUp",
    "ArrowDown",
    "Home",
    "End",
    "PageUp",
    "PageDown"
  ];
  var CARET_KEYS = [
    "ArrowLeft",
    "ArrowRight",
    "Home",
    "End"
  ];
  var INPUT_KEYS = {
    button: ACTIVATION_KEYS,
    submit: ACTIVATION_KEYS,
    reset: ACTIVATION_KEYS,
    image: ACTIVATION_KEYS,
    color: ACTIVATION_KEYS,
    file: ACTIVATION_KEYS,
    checkbox: SPACE_KEYS,
    radio: RADIO_KEYS,
    range: NAVIGATION_KEYS
  };
  var SERVER_AGENT = /^(?:Node\.js\/|Deno\/|Bun\/|Cloudflare-Workers)/;

  // package/dist/_dev.js
  var canWarn = false;
  try {
    canWarn = true;
  } catch {
  }

  // package/dist/_server.js
  function isServerRuntime() {
    return typeof navigator === "undefined" || SERVER_AGENT.test(String(navigator.userAgent));
  }

  // package/dist/platform.js
  function detectPlatform(userAgent) {
    let platform = "";
    let agent = userAgent;
    if (agent == null) {
      if (isServerRuntime()) return "linux";
      platform = navigator.platform?.toLowerCase() ?? "";
      agent = navigator.userAgent ?? "";
    }
    agent = agent.toLowerCase();
    if (platform.includes("mac") || agent.includes("mac")) return "mac";
    if (platform.includes("win") || agent.includes("win")) return "windows";
    return "linux";
  }
  function resolveModifier(modifier, platform = detectPlatform()) {
    if (modifier === "Mod") return platform === "mac" ? "Meta" : "Control";
    return modifier;
  }
  function resolvePlatformHotkey(hotkey, platform) {
    if (!isPlatformHotkeys(hotkey)) return hotkey ?? null;
    const entry = hotkey[platform ?? detectPlatform()];
    return (entry === void 0 ? hotkey.default : entry) ?? null;
  }
  function isPlatformHotkeys(hotkey) {
    return typeof hotkey === "object" && !!hotkey && !Array.isArray(hotkey) && !("key" in hotkey || "code" in hotkey) && ("default" in hotkey || "mac" in hotkey || "windows" in hotkey || "linux" in hotkey || "alternates" in hotkey);
  }

  // package/dist/_keys.js
  function ownValue(table, name) {
    return table && Object.hasOwn(table, name) ? table[name] : void 0;
  }
  function isPrintableKey(key) {
    return key !== "" && Array.from(key).length === 1;
  }
  function isAsciiLetter(key) {
    return /^[A-Za-z]$/.test(key);
  }
  function isLatinLetter(key) {
    return new RegExp("^\\p{Script_Extensions=Latin}$", "u").test(key);
  }
  function fold(key) {
    return key.normalize("NFC").toLowerCase();
  }
  function keysEqual(left, right) {
    if (left === right) return true;
    return isSingleLetterKey(left) && isSingleLetterKey(right) && fold(left) === fold(right);
  }

  // package/dist/_chord.js
  function modifierAlias(token) {
    return ownValue(MODIFIER_ALIASES, token.toLowerCase());
  }
  function splitChordParts(hotkey) {
    if (hotkey === "+") return ["+"];
    if (!hotkey.endsWith("++")) return hotkey.split("+");
    const parts = hotkey.slice(0, -2).split("+");
    parts.push("+");
    return parts;
  }
  function physicalCodeOf(token) {
    return token.startsWith("[") && token.endsWith("]") && isCodeName(token.slice(1, -1)) ? token.slice(1, -1) : void 0;
  }
  function isCodeName(code) {
    return /^[A-Za-z][A-Za-z0-9]*$/.test(code);
  }
  function isModifierCode(code) {
    return /^(Control|Shift|Alt|Meta)(Left|Right)$/.test(code);
  }
  function assertLogicalKey(key) {
    if (/^\[.*\]$/s.test(key.trim())) throw new Error(`[hotkeys] Put '${key}' in the code field, not key`);
  }
  function isKeyNameShape(key) {
    return /^(?:.|F(?:[1-9]|1\d|2[0-4])|[A-Z][a-z][A-Za-z\d]*)$/su.test(key);
  }
  function chordHasKey(chord) {
    return chord.code !== void 0 ? !!chord.code && !isModifierCode(chord.code) : !!chord.key && !modifierAlias(chord.key);
  }
  function parsedChordsEqual(a, b) {
    return a.ctrl === b.ctrl && a.alt === b.alt && a.shift === b.shift && a.meta === b.meta && (a.code !== void 0 || b.code !== void 0 ? a.code === b.code : keysEqual(a.key, b.key));
  }
  function parsedStepsEqual(a, b) {
    return a.length === b.length && a.every((step, index) => parsedChordsEqual(step, b[index]));
  }
  function hotkeySteps(hotkey) {
    return Array.isArray(hotkey) ? hotkey : [hotkey];
  }

  // package/dist/_keyboard-event.js
  function macKeycapLetter(event) {
    return event.keyCode > 64 && event.keyCode < 91 ? String.fromCharCode(event.keyCode) : void 0;
  }
  function normalizeKeyboardEvent(event, platform) {
    let altGraph = false;
    try {
      altGraph = platform !== "mac" && typeof event.getModifierState === "function" && event.getModifierState("AltGraph");
    } catch {
    }
    const key = (event.key || "").normalize("NFC");
    const normalizedKey = normalizeKeyName(key);
    const controlAlt = platform === "windows" && altGraph && !altGraphTypedCharacter({
      key: normalizedKey,
      altGraph
    });
    return {
      key: normalizedKey,
      code: event.code || "",
      ctrl: controlAlt || Boolean(event.ctrlKey),
      shift: Boolean(event.shiftKey),
      alt: controlAlt || Boolean(event.altKey),
      meta: Boolean(event.metaKey),
      altGraph: altGraph && !controlAlt,
      location: event.location,
      isComposing: isComposingEvent(event)
    };
  }
  function isComposingEvent(event) {
    return Boolean(event.isComposing) || event.keyCode === 229 || event.key === "Process" || event.key === "Unidentified" && (!event.code || event.code === "Unidentified" || isModifierCode(event.code));
  }
  function isModifierPress(event) {
    return event.key === "AltGraph" || modifierAlias(event.key || "") !== void 0;
  }
  function isSequenceStep(event) {
    return !!event.key && !(event.type === "keydown" && event.repeat) && !isComposingEvent(event) && !isModifierPress(event);
  }
  function keepsSequenceProgress(event) {
    return /^(CapsLock|NumLock|ScrollLock|Fn|FnLock|Dead)$/.test(event.key);
  }
  function codeToLogicalKey(code) {
    if (/^Key[A-Z]$/i.test(code)) return code.slice(3).toUpperCase();
    if (/^Digit[0-9]$/i.test(code)) return code.slice(5);
    if (/^Numpad[0-9]$/i.test(code)) return code.slice(6);
    const punctuation = ownValue(PUNCTUATION_CODE_MAP, code);
    if (punctuation !== void 0) return punctuation;
    return ownValue(NAMED_CODE_KEYS, code);
  }
  function isTypedText(key) {
    return key !== "" && !/^[A-Z][A-Za-z0-9]+$/.test(key);
  }
  function altGraphTypedCharacter(event) {
    if (!event.altGraph) return false;
    if (event.key === "Dead") return true;
    return isTypedText(event.key) && !/^[A-Za-z0-9]$/.test(event.key);
  }

  // package/dist/parse.js
  function toParsedChord(identity2, ctrl, shift, alt, meta) {
    const held = {
      Control: ctrl,
      Alt: alt,
      Shift: shift,
      Meta: meta
    };
    return {
      ...identity2,
      ctrl,
      shift,
      alt,
      meta,
      modifiers: MODIFIER_ORDER.filter((modifier) => held[modifier])
    };
  }
  function isHotkeySequence(hotkey) {
    return Array.isArray(hotkey);
  }
  function simplifyHotkey(hotkey) {
    return isHotkeySequence(hotkey) && hotkey.length === 1 ? hotkey[0] : hotkey;
  }
  function parseChordString(chord, platform) {
    const parts = splitChordParts(chord).map((part) => part.trim());
    const key = normalizeKeyName(parts.pop());
    const modifiers = /* @__PURE__ */ new Set();
    for (const part of parts) {
      const alias = modifierAlias(part);
      if (!alias) return toParsedChord({ key: "" }, false, false, false, false);
      modifiers.add(resolveModifier(alias, platform));
    }
    const code = physicalCodeOf(key);
    return toParsedChord(code !== void 0 ? { code } : { key }, modifiers.has("Control"), modifiers.has("Shift"), modifiers.has("Alt"), modifiers.has("Meta"));
  }
  function parseChordObject(chord, platform) {
    if (chord.code === void 0) assertLogicalKey(chord.key);
    let ctrl = chord.ctrl ?? false;
    const shift = chord.shift ?? false;
    const alt = chord.alt ?? false;
    let meta = chord.meta ?? false;
    if (chord.mod) {
      if (resolveModifier("Mod", platform) === "Control") ctrl = true;
      else meta = true;
    }
    return toParsedChord(chord.code !== void 0 ? { code: chord.code } : { key: normalizeKeyName(chord.key) }, ctrl, shift, alt, meta);
  }
  function parseChord(chord, platform) {
    return typeof chord === "string" ? parseChordString(chord, platform) : parseChordObject(chord, platform);
  }
  function normalizeParsedChord(parsed, platform) {
    if (parsed.code === void 0) assertLogicalKey(parsed.key);
    const canUseMod = platform === "mac" ? parsed.meta && !parsed.ctrl : parsed.ctrl && !parsed.meta;
    const parts = [];
    if (canUseMod) {
      parts.push("Mod");
      if (parsed.alt) parts.push("Alt");
      if (parsed.shift) parts.push("Shift");
    } else for (const modifier of MODIFIER_ORDER) if (parsed.modifiers.includes(modifier)) parts.push(modifier);
    parts.push(parsed.code !== void 0 ? `[${parsed.code}]` : normalizeKeyName(parsed.key));
    return parts.join("+");
  }
  function parseHotkey(hotkey, platform = detectPlatform()) {
    return Array.isArray(hotkey) ? hotkey.map((step) => parseChord(step, platform)) : parseChord(hotkey, platform);
  }
  function normalizeHotkey(hotkey, platform = detectPlatform()) {
    if (Array.isArray(hotkey)) {
      const steps = hotkey.map((step) => normalizeParsedChord(parseChord(step, platform), platform));
      return steps.length === 1 ? steps[0] : steps;
    }
    return normalizeParsedChord(parseChord(hotkey, platform), platform);
  }

  // package/dist/_alternates.js
  function resolveHotkeys(hotkey, platform) {
    const parse = (entry) => hotkeySteps(entry).map((step) => parseHotkey(step, platform));
    const resolved = [];
    const alternates = isPlatformHotkeys(hotkey) ? hotkey.alternates ?? [] : [];
    for (const candidate of [hotkey, ...alternates]) {
      const entry = resolvePlatformHotkey(candidate, platform);
      if (entry !== null && entry.length !== 0 && (typeof entry !== "object" || Array.isArray(entry) || !!(entry.key || entry.code)) && !resolved.some((other) => parsedStepsEqual(parse(other), parse(entry)))) resolved.push(entry);
    }
    return resolved;
  }

  // package/dist/_match.js
  function matchKeyboardEvent(event, parsed, platform = detectPlatform(), reads = {}) {
    const normalized = reads[platform] ??= normalizeKeyboardEvent(event, platform);
    const noMatch = {
      matched: false,
      score: 0
    };
    if (normalized.isComposing) return noMatch;
    const { altGraph } = normalized;
    if ((altGraph ? false : normalized.ctrl) !== parsed.ctrl || (altGraph ? false : normalized.alt) !== parsed.alt || normalized.meta !== parsed.meta) return noMatch;
    const shiftMatches = normalized.shift === parsed.shift;
    if (altGraph && !altGraphTypedCharacter(normalized)) return noMatch;
    if (parsed.code !== void 0) return !altGraph && shiftMatches && normalized.code === parsed.code ? matched(3, normalized) : noMatch;
    const shiftTypedNothing = platform === "mac" && normalized.meta && normalized.shift && !normalized.alt && !/^(Digit|Numpad)/.test(normalized.code) && codeToLogicalKey(normalized.code) === normalized.key;
    if (shiftTypedNothing && !parsed.shift && !"<>".includes(parsed.key) && '~_+{}|:"<>?'["`-=[]\\;',./".indexOf(normalized.key)] === parsed.key) return matched(2, normalized);
    if (keysEqual(normalized.key, parsed.key)) {
      const implicitShift = isPrintableKey(normalized.key) && !isSingleLetterKey(normalized.key) && !parsed.shift && !shiftTypedNothing;
      if (shiftMatches || implicitShift && normalized.shift) return matched(implicitShift ? 2 : 3, normalized);
    }
    if (altGraph || !shiftMatches) return noMatch;
    if (normalized.key === "\u0131" && parsed.key === "I" && !normalized.alt) return matched(2, normalized);
    const optionLetter = platform === "mac" && normalized.alt && (normalized.key === "Dead" || isTypedText(normalized.key) && !isAsciiLetter(normalized.key)) ? macKeycapLetter(event) : void 0;
    const shiftedIndex = normalized.shift && !normalized.alt && normalized.key.length === 1 && !/^(Digit|Numpad)/.test(normalized.code) ? US_SHIFTED.indexOf(normalized.key) : -1;
    const usKey = shiftedIndex < 0 || namesLetter(normalized, event.keyCode) ? void 0 : US_UNSHIFTED[shiftedIndex];
    if (optionLetter === void 0 && usKey === void 0 && !positionStandsIn(normalized, platform, event.keyCode)) return noMatch;
    const fallbackKey = optionLetter ?? usKey ?? codeToLogicalKey(normalized.code) ?? (normalized.key === "Unidentified" ? normalized.code : void 0);
    return fallbackKey !== void 0 && keysEqual(fallbackKey, parsed.key) ? matched(1, normalized) : noMatch;
  }
  function matched(score, { key, code }) {
    return {
      matched: true,
      score,
      identity: {
        key,
        code
      }
    };
  }
  function positionStandsIn({ key, code, ctrl, meta, shift, alt }, platform, keyCode) {
    if (key === "Unidentified") return !/^(Key|Numpad)/.test(code);
    if (code.startsWith("Digit")) {
      if (new RegExp("\\p{Cf}", "u").test(key)) return false;
      return !(!shift && !alt && (platform === "mac" ? meta && !ctrl : ctrl && !meta)) || !/^[-+=]$/.test(key);
    }
    if (key === "Dead") return ctrl || meta || alt || /^(Quote|Backquote|Key)/.test(code);
    if (!isTypedText(key)) return false;
    if (isAsciiLetter(key)) return false;
    const letterKey = code.startsWith("Key");
    if (/^[!-~]$/.test(key)) {
      if (letterKey) return namesLetter({
        code,
        shift,
        alt
      }, keyCode) || alt && platform === "mac";
      return shift;
    }
    if (!isLatinLetter(Array.from(key)[0])) return true;
    if (alt && !(letterKey && ctrl && platform === "windows")) return true;
    return (ctrl || meta) && !letterKey;
  }
  function namesLetter({ code, shift, alt }, keyCode) {
    return (!alt || shift) && /^Key[A-Z]$/.test(code) && keyCode === code.charCodeAt(3);
  }

  // package/dist/match.js
  function areHotkeysEqual(left, right, platform = detectPlatform()) {
    const a = hotkeySteps(left);
    const b = hotkeySteps(right);
    return a.length === b.length && a.every((step, index) => parsedChordsEqual(parseHotkey(step, platform), parseHotkey(b[index], platform)));
  }

  // package/dist/_event-target.js
  function isElement(node) {
    return node?.nodeType === 1;
  }
  function isDocumentLevel(target) {
    return "document" in target || target.nodeType === 9;
  }
  function getTargetDocument(target) {
    return "document" in target ? target.document : target.ownerDocument ?? target;
  }
  function getDeepActiveElement(doc) {
    let active = doc.activeElement;
    while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
    return active;
  }
  function composedParent(node) {
    return node.assignedSlot ?? node.parentNode ?? (node.host || null);
  }
  function isInside(node, ancestor) {
    for (; node; node = composedParent(node)) if (node === ancestor) return true;
    return false;
  }
  function targetHasFocus(target) {
    return isDocumentLevel(target) || isInside(getDeepActiveElement(target.ownerDocument), target);
  }
  function getRole(element) {
    return element.getAttribute("role")?.trim().split(/\s+/)[0];
  }
  function isInputElement(element) {
    if (!isElement(element)) return false;
    switch (element.localName) {
      case "input": {
        const input = element;
        return !INPUT_KEYS[input.type] && !input.readOnly;
      }
      case "textarea":
        return !element.readOnly;
      case "select":
        return true;
    }
    const role = getRole(element);
    return role === "textbox" || role === "searchbox" || element.isContentEditable;
  }
  function isHiddenTextField(element) {
    if (!element.localName.includes("-")) return false;
    return element.constructor.formAssociated === true ? !element.hasAttribute("role") : !element.hasAttribute("tabindex");
  }
  function getOwnedKeys(element) {
    const orientation = element.getAttribute("aria-orientation");
    switch (getRole(element)) {
      case "button":
      case "tab":
      case "option":
      case "treeitem":
      case "menuitem":
      case "menuitemcheckbox":
      case "menuitemradio":
        return ACTIVATION_KEYS;
      case "link":
        return ENTER_KEYS;
      case "checkbox":
      case "switch":
      case "radio":
        return SPACE_KEYS;
      case "menu":
      case "menubar":
      case "tree":
        return MENU_KEYS;
      case "listbox":
        return [
          ...orientation === "horizontal" ? HORIZONTAL_KEYS : VERTICAL_KEYS,
          "Home",
          "End",
          "Enter",
          "Space",
          TYPEAHEAD
        ];
      case "combobox":
        return COMBOBOX_KEYS;
      case "tablist":
        return [
          ...orientation === "vertical" ? VERTICAL_KEYS : HORIZONTAL_KEYS,
          "Home",
          "End",
          "Enter",
          "Space"
        ];
      case "toolbar":
        return [
          ...orientation === "vertical" ? VERTICAL_KEYS : HORIZONTAL_KEYS,
          "Home",
          "End"
        ];
      case "grid":
      case "treegrid":
        return GRID_KEYS;
      case "radiogroup":
        return RADIO_KEYS;
      case "slider":
        return NAVIGATION_KEYS;
      case "spinbutton":
        return SPIN_KEYS;
    }
    switch (element.localName) {
      case "button":
      case "summary":
        return ACTIVATION_KEYS;
      case "input":
        return INPUT_KEYS[element.type] ?? CARET_KEYS;
      case "textarea":
        return NAVIGATION_KEYS;
      case "a":
      case "area":
        return element.hasAttribute("href") ? ENTER_KEYS : [];
    }
    return [];
  }
  function ownsKey(element, event, key, produced) {
    if (event.ctrlKey || event.metaKey || event.altKey) return false;
    const owned = getOwnedKeys(element);
    if (key === "Enter" || key === "Space") return !event.shiftKey && owned.includes(key);
    return owned.includes(key) || owned.includes("typeahead") && /^.$/u.test(produced);
  }
  function findBlocker(event, doc, test) {
    const focused = getDeepActiveElement(doc);
    let elements = [];
    for (let node = focused; node; node = composedParent(node)) if (isElement(node)) elements.push(node);
    const origin = event.composedPath()[0];
    if (isElement(origin) && !elements.includes(origin)) elements = event.composedPath().filter(isElement);
    const index = elements.findIndex((element) => test(element) || element === focused && isHiddenTextField(element));
    return {
      elements,
      index
    };
  }
  function blocks({ elements, index }, target) {
    return index >= 0 && (isDocumentLevel(target) || index < elements.indexOf(target));
  }
  var layerCache = /* @__PURE__ */ new WeakMap();
  function closesNatively(dialog) {
    const closedBy = dialog.closedBy;
    if (closedBy) return closedBy !== "none";
    try {
      return dialog.matches(":modal");
    } catch {
      return false;
    }
  }
  function closesOnEscape(element, focused) {
    if (element.localName === "dialog") return false;
    const role = getRole(element);
    if (role === "dialog" || role === "alertdialog" || role === "menu") return true;
    if (element.getAttribute("aria-expanded") !== "true") return false;
    const popup = element.getAttribute("aria-haspopup");
    return role === "combobox" || element === focused && popup !== null && popup !== "false";
  }
  function getEscapeLayers(event, doc) {
    let layers = layerCache.get(event);
    if (layers) return layers;
    const focused = getDeepActiveElement(doc);
    const roots = [doc, ...event.composedPath().filter((node) => node.nodeType === 11)];
    const query = (selector) => {
      try {
        return roots.flatMap((root) => [...root.querySelectorAll(selector)]);
      } catch {
        return [];
      }
    };
    const dialogs = query("dialog[open]").filter(closesNatively);
    const holding = dialogs.filter((dialog) => isInside(focused, dialog));
    let aria = null;
    for (let node = focused; node && !aria; ) {
      if (isElement(node) && closesOnEscape(node, focused)) aria = node;
      node = composedParent(node);
    }
    layers = {
      native: [...holding.length ? holding : dialogs, ...query(":popover-open").filter((layer) => layer.popover !== "manual")],
      aria
    };
    layerCache.set(event, layers);
    return layers;
  }
  function yieldsEscape(event, target, scoped) {
    if (event.type !== "keydown" || event.key !== "Escape") return false;
    const { native, aria } = getEscapeLayers(event, getTargetDocument(target));
    const outside = (layer) => isDocumentLevel(target) || !isInside(target, layer);
    const role = aria && getRole(aria);
    const owned = scoped && (role === "dialog" || role === "alertdialog");
    return native.some(outside) || !!aria && !owned && outside(aria);
  }
  var ignoreCache = /* @__PURE__ */ new WeakMap();
  function shouldIgnoreInputEvent(event, target) {
    let blocker = ignoreCache.get(event);
    if (!blocker) {
      const produced = event.key === "Unidentified" ? codeToLogicalKey(event.code) ?? event.code : event.key;
      const key = normalizeKeyName(produced);
      blocker = findBlocker(event, getTargetDocument(target), (element) => isInputElement(element) || ownsKey(element, event, key, produced));
      ignoreCache.set(event, blocker);
    }
    return blocks(blocker, target);
  }

  // package/dist/_store.js
  var queue = /* @__PURE__ */ new Set();
  function notify(listeners) {
    for (const listener of listeners) queue.add(listener);
    for (const listener of queue) {
      queue.delete(listener);
      listener();
    }
  }
  function createStore(initialState) {
    let state = initialState;
    const listeners = /* @__PURE__ */ new Set();
    return {
      get state() {
        return state;
      },
      get: () => state,
      setState(updater) {
        const next = updater(state);
        if (Object.is(state, next)) return;
        state = next;
        notify(listeners);
      },
      subscribe(observerOrFn) {
        const listener = () => {
          if (typeof observerOrFn === "function") observerOrFn(state);
          else observerOrFn.next?.(state);
        };
        listeners.add(listener);
        return { unsubscribe() {
          listeners.delete(listener);
          queue.delete(listener);
        } };
      }
    };
  }

  // package/dist/_setting.js
  function createSetting(initial) {
    const store = createStore(initial);
    const writes = /* @__PURE__ */ new Map();
    const listeners = /* @__PURE__ */ new Set();
    const write = (owner, value) => {
      writes.delete(owner);
      if (value !== void 0) writes.set(owner, value);
      store.setState(() => [...writes.values()].pop() ?? initial);
    };
    return {
      store,
      set(value) {
        const previous = store.state;
        const next = typeof value === "function" ? value(previous) : value;
        write(writes, next);
        if (next !== previous) for (const listener of [...listeners]) listener(next);
      },
      hold: write,
      onSet(listener) {
        const entry = (value) => listener(value);
        listeners.add(entry);
        return () => {
          listeners.delete(entry);
        };
      }
    };
  }

  // package/dist/_getter.js
  function resolveMaybeGetter(value) {
    return typeof value === "function" ? value() : value;
  }

  // package/dist/_listen.js
  function listen(target, type, listener, capture) {
    (target[`${globalThis.__Zone_symbol_prefix ?? "__zone_symbol__"}addEventListener`] ?? target.addEventListener).call(target, type, listener, capture);
  }

  // package/dist/_manager-ref.js
  var managerRef = { current: null };

  // package/dist/_recording-guard.js
  var sessions = /* @__PURE__ */ new Set();
  var captured = /* @__PURE__ */ new WeakSet();
  var pending = /* @__PURE__ */ new Map();
  var stopped = /* @__PURE__ */ new Set();
  var recordingStarted;
  function onRecordingStart(handler) {
    recordingStarted = handler;
  }
  var identity = (event) => event.code || `key:${event.key}`;
  function isRecordingEvent(event) {
    const id = identity(event);
    return sessions.size > 0 || captured.has(event) || pending.has(id) || !!event.repeat && stopped.has(id);
  }

  // package/dist/_registration.js
  function definedOptions(...layers) {
    const result = {};
    for (const layer of layers) {
      if (!layer) continue;
      for (const key of Object.keys(layer)) {
        const value = layer[key];
        if (value !== void 0) result[key] = value;
      }
    }
    return result;
  }
  function getDefaultIgnoreInputs(parsedChord) {
    if (parsedChord.ctrl || parsedChord.meta) return false;
    const key = parsedChord.key ?? parsedChord.code;
    if (key === "Escape") return false;
    if (NON_TYPING_KEY.test(key)) return false;
    return true;
  }
  function typesCharacter(chord) {
    if (chord.code?.startsWith("Intl")) return true;
    const key = chord.code === void 0 ? chord.key : codeToLogicalKey(chord.code) ?? ownValue(NUMPAD_KEY_VALUES, chord.code);
    return key === "Space" || key !== void 0 && isTypedText(key);
  }
  function isCharacterKeyShortcut(steps) {
    return steps.every((chord) => !chord.ctrl && !chord.alt && !chord.meta && typesCharacter(chord));
  }
  function handleConflict(keyDisplay, conflictBehavior) {
    if (conflictBehavior === "warn") {
      if (canWarn && true) console.warn(`[hotkeys] '${keyDisplay}' is already registered`);
      return;
    }
    if (conflictBehavior === "error") throw new Error(`[hotkeys] '${keyDisplay}' is already registered`);
  }
  function optionsEqual(left, right) {
    return recordsEqual(left, right, (key, a, b) => key === "meta" && isReference(a) && isReference(b) ? recordsEqual(a, b, (_, x, y) => Object.is(x, y) || sameKind(x, y)) : Object.is(a, b) || key === "enabled" && typeof a === "function" && typeof b === "function");
  }
  function recordsEqual(a, b, equal) {
    const keys = Object.keys(a);
    return keys.length === Object.keys(b).length && keys.every((key) => Object.hasOwn(b, key) && equal(key, a[key], b[key]));
  }
  function isReference(value) {
    return typeof value === "object" && value !== null || typeof value === "function";
  }
  function sameKind(a, b) {
    return isReference(a) && isReference(b) && typeof a === typeof b && Array.isArray(a) === Array.isArray(b);
  }

  // package/dist/_target-listeners.js
  var TargetListeners = class {
    dispatch;
    startPress;
    #targets = /* @__PURE__ */ new Map();
    /** Listener groups per window, and its Escape listener while any exist. */
    #windows = /* @__PURE__ */ new Map();
    /** Per event, the registrations each listener group it reached has processed. */
    #processed = /* @__PURE__ */ new WeakMap();
    constructor(dispatch, startPress) {
      this.dispatch = dispatch;
      this.startPress = startPress;
    }
    /**
    * Adds a registration to the target's shared listener. With `last`, an
    * existing listener moves after listeners added since it, such as one a
    * framework attached later to delegate key events.
    */
    add(target, capture, id, last = false) {
      if (typeof document === "undefined") return;
      const phases = this.#targets.get(target) ?? /* @__PURE__ */ new Map();
      let group = phases.get(capture);
      if (group && last) for (const type of ["keydown", "keyup"]) {
        target.removeEventListener(type, group[type], capture);
        listen(target, type, group[type], capture);
      }
      if (!group) {
        const ids = /* @__PURE__ */ new Set();
        const listener = (eventType) => (rawEvent) => {
          const event = rawEvent;
          const earlier = this.#processed.get(event);
          const first = !earlier || earlier.has(ids);
          const processed = first ? /* @__PURE__ */ new Map() : earlier;
          this.#processed.set(event, processed);
          const pending2 = new Set(ids);
          for (const seen of processed.values()) for (const registrationId of pending2) if (seen.has(registrationId)) pending2.delete(registrationId);
          processed.set(ids, pending2);
          this.dispatch(event, target, eventType, capture, pending2, first);
        };
        group = {
          ids,
          keydown: listener("keydown"),
          keyup: listener("keyup"),
          view: getTargetDocument(target).defaultView
        };
        this.#countWindow(group.view, 1);
        try {
          listen(target, "keydown", group.keydown, capture);
          listen(target, "keyup", group.keyup, capture);
        } catch (error) {
          target.removeEventListener("keydown", group.keydown, capture);
          this.#countWindow(group.view, -1);
          throw error;
        }
        phases.set(capture, group);
        this.#targets.set(target, phases);
      }
      group.ids.add(id);
    }
    remove(target, capture, id) {
      const phases = this.#targets.get(target);
      const group = phases?.get(capture);
      if (!group) return;
      group.ids.delete(id);
      if (group.ids.size === 0) {
        target.removeEventListener("keydown", group.keydown, capture);
        target.removeEventListener("keyup", group.keyup, capture);
        this.#countWindow(group.view, -1);
        phases.delete(capture);
        if (phases.size === 0) this.#targets.delete(target);
      }
    }
    destroy() {
      for (const [target, phases] of this.#targets) for (const [capture, group] of phases) {
        target.removeEventListener("keydown", group.keydown, capture);
        target.removeEventListener("keyup", group.keyup, capture);
      }
      this.#targets.clear();
      for (const [view, { listener }] of this.#windows) view.removeEventListener("keydown", listener, true);
      this.#windows.clear();
      this.#processed = /* @__PURE__ */ new WeakMap();
    }
    /** Moves a target's groups to the window it is in now. */
    recount(target) {
      const view = getTargetDocument(target).defaultView;
      for (const group of this.#targets.get(target)?.values() ?? []) {
        if (group.view === view) continue;
        this.#countWindow(view, 1);
        this.#countWindow(group.view, -1);
        group.view = view;
      }
    }
    /**
    * Counts a group added to or removed from a window. While the window has
    * groups, a capture listener there reads what an Escape press closes before
    * listeners on the document and its elements run. So a library that closes
    * its dialog first, such as from a document capture listener, doesn't hide
    * the dialog from the hotkeys after it.
    */
    #countWindow(view, change) {
      if (!view) return;
      let entry = this.#windows.get(view);
      if (!entry) {
        const listener = (event) => {
          this.startPress(event);
          if (event.key === "Escape") getEscapeLayers(event, view.document);
        };
        view.addEventListener("keydown", listener, true);
        entry = {
          count: 0,
          listener
        };
        this.#windows.set(view, entry);
      }
      entry.count += change;
      if (entry.count === 0) {
        view.removeEventListener("keydown", entry.listener, true);
        this.#windows.delete(view);
      }
    }
  };

  // package/dist/hotkey-manager.js
  function listensPageWide(target) {
    if (isDocumentLevel(target)) return true;
    const doc = target.ownerDocument;
    return target === doc.body || target === doc.documentElement;
  }
  function getRegistrationStatus(registration, manager) {
    const { options } = registration;
    if (!isEnabled(options)) return "disabled";
    return manager && (!manager.isScopeActive(options.scope) || manager.scopes.state.characterKeysSuspended && listensPageWide(registration.target) && isCharacterKeyShortcut(resolvedSteps(registration))) ? "suspended" : "active";
  }
  function isEnabled(options) {
    try {
      return resolveMaybeGetter(options.enabled ?? true) !== false;
    } catch (error) {
      reportError(error);
      return false;
    }
  }
  function reportError(error) {
    queueMicrotask(() => {
      throw error;
    });
  }
  var registrationIdCounter = 0;
  function chordString(chord, platform) {
    return typeof chord === "string" ? chord : normalizeHotkey(chord, platform);
  }
  function generateId() {
    return `hotkey_${++registrationIdCounter}`;
  }
  function syntheticEvent(registration) {
    const parsed = registration.kind === "chord" ? registration.parsedChord : registration.parsedSequence[registration.parsedSequence.length - 1];
    return new KeyboardEvent(registration.options.eventType ?? "keydown", {
      ...parsed.code !== void 0 ? { code: parsed.code } : { key: parsed.key },
      ctrlKey: parsed.ctrl,
      shiftKey: parsed.shift,
      altKey: parsed.alt,
      metaKey: parsed.meta,
      bubbles: true,
      cancelable: true
    });
  }
  function inactiveHandle(callback) {
    let currentCallback = callback;
    return {
      id: generateId(),
      unregister: () => {
      },
      get callback() {
        return currentCallback;
      },
      set callback(newCallback) {
        currentCallback = newCallback;
      },
      setOptions: () => {
      },
      trigger: () => false,
      get isActive() {
        return false;
      }
    };
  }
  function joinHandles(handles) {
    const first = handles[0];
    return {
      get id() {
        return first.id;
      },
      unregister: () => {
        for (const handle of handles) handle.unregister();
      },
      get callback() {
        return first.callback;
      },
      set callback(newCallback) {
        for (const handle of handles) handle.callback = newCallback;
      },
      setOptions: (options) => {
        for (const handle of handles) handle.setOptions(options);
      },
      trigger: (event) => first.trigger(event),
      get isActive() {
        return handles.some((handle) => handle.isActive);
      }
    };
  }
  function registrationDefaults(kind) {
    return {
      ...defaultHotkeyOptions,
      ...kind === "sequence" ? { timeout: DEFAULT_SEQUENCE_TIMEOUT } : { requireReset: false }
    };
  }
  function optionsForKind(kind, options) {
    if (kind === "chord") {
      const { timeout: _timeout, ...rest2 } = options;
      return rest2;
    }
    const { requireReset: _requireReset, ...rest } = options;
    return rest;
  }
  function listenerTarget({ target, options }) {
    if (!options.afterDelegatedHandlers || options.capture || isDocumentLevel(target)) return target;
    return rootOf(target);
  }
  function rootOf(target) {
    let root = target.getRootNode();
    while ("host" in root && root.mode === "open") root = root.host.getRootNode();
    return root;
  }
  function movesAfterDelegatedHandlers(options) {
    return !!options.afterDelegatedHandlers && !options.capture;
  }
  function followsRoot({ target, options }) {
    return movesAfterDelegatedHandlers(options) && !isDocumentLevel(target);
  }
  function resolvedSteps(registration) {
    return registration.kind === "chord" ? [registration.parsedChord] : registration.parsedSequence;
  }
  function ignoresInputs(registration) {
    const { ignoreInputs = "auto" } = registration.options;
    return ignoreInputs === "auto" ? getDefaultIgnoreInputs(resolvedSteps(registration)[0]) : ignoreInputs;
  }
  function ignoredInInput(registration, event, target) {
    return ignoresInputs(registration) && shouldIgnoreInputEvent(event, target);
  }
  function sameHotkey(registration, hotkey) {
    const { platform } = registration.options;
    return resolveHotkeys(hotkey, platform).some((resolved) => areHotkeysEqual(registration.hotkey, resolved, platform));
  }
  function sequenceTimeout(registration) {
    return registration.options.timeout ?? 1e3;
  }
  function formatForMessage(hotkey) {
    return isHotkeySequence(hotkey) ? hotkey.join(" ") : hotkey;
  }
  var warnedOnMac;
  var HotkeyManager = class HotkeyManager2 {
    /**
    * The TanStack Store containing all hotkey registrations, chords and sequences.
    * Use this to subscribe to registration changes or access current registrations.
    *
    * @example
    * ```ts
    * const manager = HotkeyManager.getInstance()
    *
    * // Subscribe to registration changes
    * const unsubscribe = manager.registrations.subscribe(() => {
    *   console.log('Registrations changed:', manager.registrations.state.size)
    * })
    *
    * // Access current registrations
    * for (const [id, reg] of manager.registrations.state) {
    *   console.log(reg.hotkey, reg.options.enabled)
    * }
    * ```
    */
    registrations = createStore(/* @__PURE__ */ new Map());
    /**
    * The app hotkeys store published by a framework provider, so tools such as
    * devtools can list declared hotkeys that are not registered.
    */
    appHotkeys = createStore(null);
    /** Active scopes. Subscribe to show which hotkeys are suspended. */
    scopes = createStore({
      active: [],
      exclusive: null,
      allowed: [],
      suspended: [],
      characterKeysSuspended: false
    });
    /** The setting behind `setSuspendCharacterKeys`, for framework adapters and providers. */
    characterKeySetting = createSetting(false);
    #platform;
    #scopeActivations = /* @__PURE__ */ new Set();
    #scopeActivationCount = 0;
    /** Active scopes, lowest precedence first, derived from activations. */
    #scopeOrder = [];
    /** Scopes that can fire while a scope is exclusive, or `null` when none is. */
    #liveScopes = null;
    #listeners = new TargetListeners((...args) => this.#processTargetEvent(...args), (event) => {
      this.#keydown = event;
      if (!event.repeat) {
        this.#liveDuring.clear();
        this.#scopeLiveDuring.clear();
      }
      for (const registration of this.registrations.state.values()) if (typeof registration.options.enabled === "function" && !(registration.kind === "chord" && registration.options.eventType === "keyup") && !isEnabled(registration.options)) this.#liveDuring.set(registration.id, event);
    });
    /** The last keydown a window listener saw, which may still be dispatching. */
    #keydown;
    /**
    * The key event being dispatched when a registration went live, or when a
    * scope was activated, such as the Enter that opened a dialog. Those
    * registrations don't fire on that event. Cleared at the next keydown.
    */
    #liveDuring = /* @__PURE__ */ new Map();
    #scopeLiveDuring = /* @__PURE__ */ new Map();
    /** Where each registration listens, kept so cleanup finds a target that moved documents. */
    #listenerTargets = /* @__PURE__ */ new Map();
    /**
    * Capture listeners on element targets that listen on their root. An
    * element can move to another document or shadow root without registering
    * again, as when a portal moves into a Picture-in-Picture window. Focus and
    * key events reach it before its root, so its registrations move their
    * listener to the new root first.
    */
    #followers = /* @__PURE__ */ new Map();
    /** Events that continue a sequence in progress, decided before any listener runs. */
    #sequenceOwned = /* @__PURE__ */ new WeakMap();
    /**
    * Keyup chords whose keydown matched. Releasing one of the chord's
    * modifiers fires them, because the key's own keyup may come after the
    * modifier's or, on macOS while Command is held, not at all. A press that
    * another key cancelled, or that `ignoreDefaultPrevented` skipped, has no
    * entry, so its release doesn't fire.
    */
    #pendingReleases = /* @__PURE__ */ new Map();
    /** The keyup chords' presses each release ended, by registration id. */
    #endedPresses = /* @__PURE__ */ new WeakMap();
    /** Events this manager prevented, so its own prevention never skips a hotkey. */
    #prevented = /* @__PURE__ */ new WeakSet();
    /** Physical keys whose keydown a sequence owned, so their repeats and keyup are owned too. */
    #sequenceOwnedKeys = /* @__PURE__ */ new Set();
    /** Timers that clear a sequence's progress once its timeout passes. */
    #sequenceResetTimers = /* @__PURE__ */ new Map();
    /** Invalid hotkeys already warned about, in development only. */
    #warnedInvalid;
    constructor() {
      this.#platform = detectPlatform();
      this.characterKeySetting.store.subscribe(() => this.#updateCharacterKeys());
      onRecordingStart(() => {
        let changed = false;
        for (const registration of this.registrations.state.values()) if (registration.kind === "sequence" && registration.currentIndex > 0) {
          this.#endAttempt(registration);
          changed = true;
        }
        if (changed) this.#notify();
      });
    }
    /**
    * Gets the singleton instance of HotkeyManager.
    */
    static getInstance() {
      return managerRef.current ??= new HotkeyManager2();
    }
    /**
    * Resets the singleton instance. Useful for testing.
    */
    static resetInstance() {
      managerRef.current?.destroy();
      managerRef.current = null;
    }
    /**
    * Activates a scope until the returned function is called. Activations are
    * counted, so a scope stays active until every activation is released.
    * Framework providers call this while mounted.
    *
    * When active scopes share a hotkey, a nested scope takes precedence over
    * its ancestors, and otherwise the most recently activated scope wins. The
    * same order picks the exclusive scope when several are active, and only
    * that scope's `allow` list applies.
    *
    * @example
    * ```ts
    * const release = manager.activateScope('dialog', { exclusive: true })
    * // Only hotkeys with scope 'dialog', or scopes nested in it, fire now.
    * release()
    *
    * manager.activateScope('dialog', { exclusive: { allow: ['global'] } })
    * // Hotkeys with scope 'global' fire too.
    * ```
    */
    activateScope(scope, options = {}) {
      if (scope === "global") return () => {
      };
      const event = this.#currentEvent();
      if (event) this.#scopeLiveDuring.set(scope, event);
      const { exclusive } = options;
      const allow = exclusive ? exclusive === true ? [] : exclusive.allow : null;
      if (canWarn && true && allow && [...this.#scopeActivations].some((other) => other.allow && other.scope === scope)) console.warn(`[hotkeys] Exclusive scope '${scope}' is already active`);
      const activation = {
        scope,
        parent: options.parent ?? "global",
        allow,
        order: ++this.#scopeActivationCount
      };
      this.#scopeActivations.add(activation);
      this.#updateScopes();
      return () => {
        if (this.#scopeActivations.delete(activation)) this.#updateScopes();
      };
    }
    /**
    * Whether hotkeys in a scope can fire: the scope is `'global'` or
    * activated, and either no scope is exclusive or this scope is the
    * exclusive one, nested in it, or allowed by it.
    */
    isScopeActive(scope = GLOBAL_SCOPE) {
      if (this.#liveScopes) return this.#liveScopes.has(scope);
      return scope === "global" || this.#scopeOrder.includes(scope);
    }
    /**
    * Suspends or resumes document-level character key shortcuts, so apps can
    * let users turn off single-key shortcuts for WCAG 2.1.4 (Character Key
    * Shortcuts). A character key shortcut is a hotkey whose every step types a
    * character, alone or with `Shift`, such as `K`, `?`, `Shift+K`, `Space`, or
    * `['G', 'H']`. Hotkeys with `Control`, `Alt`, or `Meta`, non-character keys
    * such as `Escape` or `F1`, and hotkeys targeted at an element other than
    * the body or the root element keep working. Enabled hotkeys that are
    * suspended report the status `'suspended'`.
    *
    * Pass a boolean, or a function that returns the next value from the current
    * one. The last write wins, including writes from a provider's
    * `suspendCharacterKeys`. Read the current value from
    * `scopes.state.characterKeysSuspended`.
    *
    * @example
    * ```ts
    * manager.setSuspendCharacterKeys(true)
    * // `K` and `['G', 'H']` don't fire; `Mod+K` and `Escape` do.
    * manager.setSuspendCharacterKeys(false)
    * ```
    */
    setSuspendCharacterKeys(suspended) {
      this.characterKeySetting.set(suspended);
    }
    /** Applies a change to character key suspension. */
    #updateCharacterKeys() {
      const suspended = [...this.registrations.state.values()].filter((registration) => !this.#isLive(registration));
      this.#updateScopes();
      for (const registration of suspended) if (this.#isLive(registration) && !(registration.kind === "chord" && registration.options.eventType === "keyup")) this.#markLive(registration.id);
    }
    /** Higher for scopes with higher precedence; `'global'` is 0. */
    #scopeRank(scope = GLOBAL_SCOPE) {
      return this.#scopeOrder.indexOf(scope) + 1;
    }
    /** Recomputes scope precedence and publishes it. */
    #updateScopes() {
      const parents = /* @__PURE__ */ new Map();
      const latest = /* @__PURE__ */ new Map();
      for (const activation of this.#scopeActivations) {
        if (activation.parent !== activation.scope) parents.set(activation.scope, activation.parent);
        latest.set(activation.scope, Math.max(latest.get(activation.scope) ?? 0, activation.order));
      }
      const depth = (scope) => {
        let result = 0;
        const seen = /* @__PURE__ */ new Set();
        for (let current = parents.get(scope); current !== void 0 && !seen.has(current); current = parents.get(current)) {
          seen.add(current);
          result++;
        }
        return result;
      };
      const since = /* @__PURE__ */ new Map();
      for (const [scope, order] of latest) {
        const seen = /* @__PURE__ */ new Set();
        for (let current = scope; current !== void 0 && !seen.has(current); current = parents.get(current)) {
          seen.add(current);
          const own = latest.get(current);
          if (own !== void 0) since.set(current, Math.min(since.get(current) ?? own, order));
        }
      }
      const compare = (a, b) => since.get(a) - since.get(b) || depth(a) - depth(b) || latest.get(a) - latest.get(b);
      this.#scopeOrder = [...latest.keys()].sort(compare);
      const exclusive = [...this.#scopeActivations].filter((activation) => activation.allow).sort((a, b) => compare(a.scope, b.scope) || a.order - b.order).pop();
      const activated = [GLOBAL_SCOPE, ...this.#scopeOrder];
      let allowed = [];
      this.#liveScopes = null;
      if (exclusive?.allow) {
        const { allow } = exclusive;
        const isNested = (scope) => {
          const seen = /* @__PURE__ */ new Set();
          for (let current = scope; current !== void 0 && !seen.has(current); current = parents.get(current)) {
            if (current === exclusive.scope) return true;
            seen.add(current);
          }
          return false;
        };
        allowed = activated.filter((scope) => !isNested(scope) && allow.includes(scope));
        this.#liveScopes = /* @__PURE__ */ new Set([...activated.filter(isNested), ...allowed]);
      }
      const live = this.#liveScopes;
      this.scopes.setState(() => ({
        active: this.#scopeOrder,
        exclusive: exclusive?.scope ?? null,
        allowed,
        suspended: live ? activated.filter((scope) => !live.has(scope)) : [],
        characterKeysSuspended: this.characterKeySetting.store.state
      }));
      this.#notify();
    }
    /** Whether a registration can fire now: enabled, in an active scope. */
    #isLive(registration) {
      return getRegistrationStatus(registration, this) === "active";
    }
    /**
    * Whether a hotkey that can fire would handle this key on any listener the
    * event reaches, including other targets and phases. A sequence counts when
    * the key matches its next step or its first step.
    */
    #handledByLiveHotkey(event, eventType) {
      const path = event.composedPath();
      return [...this.registrations.state.values()].some((registration) => this.#isLive(registration) && registration.options.eventType === eventType && !this.#skips(registration, event) && path.includes(registration.target) && !ignoredInInput(registration, event, registration.target) && (registration.kind === "chord" ? [registration.parsedChord] : [registration.parsedSequence[registration.currentIndex], registration.parsedSequence[0]]).some((step) => matchKeyboardEvent(event, step, registration.options.platform).matched));
    }
    /** Notifies subscribers after in-place updates such as counts and sequence progress. */
    #notify() {
      this.registrations.setState((prev) => new Map(prev));
    }
    register(input, callback, options = {}) {
      const platform = options.platform ?? this.#platform;
      const source = isPlatformHotkeys(input) ? input : void 0;
      const hotkeys = source?.alternates ? resolveHotkeys(input, platform) : [resolvePlatformHotkey(input, platform)];
      const handles = [];
      try {
        for (const hotkey of hotkeys) {
          const handle = this.#registerOne(hotkey, source, handles[0]?.id, callback, options);
          if (handle.isActive) handles.push(handle);
        }
      } catch (error) {
        for (const handle of handles) handle.unregister();
        throw error;
      }
      return handles.length > 1 ? joinHandles(handles) : handles[0] ?? inactiveHandle(callback);
    }
    /** Registers one chord or sequence. */
    #registerOne(resolved, source, alternateOf, callback, options) {
      const platform = options.platform ?? this.#platform;
      const hotkey = resolved && simplifyHotkey(resolved);
      if (hotkey === null || isHotkeySequence(hotkey) && hotkey.length === 0 || options.target === null || typeof document === "undefined" && !options.target) return inactiveHandle(callback);
      const id = generateId();
      const target = options.target ?? document;
      const sequence = isHotkeySequence(hotkey);
      const kind = sequence ? "sequence" : "chord";
      const common = {
        id,
        callback,
        options: {
          ...registrationDefaults(kind),
          ...optionsForKind(kind, definedOptions(options)),
          platform
        },
        target,
        triggerCount: 0,
        hasFired: false,
        platformHotkeys: source,
        ...alternateOf && { alternateOf }
      };
      let registration;
      if (sequence) {
        const parsedSequence = parseHotkey(hotkey, platform);
        registration = {
          ...common,
          kind: "sequence",
          hotkey: hotkey.map((step) => chordString(step, platform)),
          parsedSequence,
          currentIndex: 0,
          lastKeyTime: 0
        };
      } else {
        const parsedChord = parseHotkey(hotkey, platform);
        registration = {
          ...common,
          kind: "chord",
          hotkey: chordString(hotkey, platform),
          parsedChord
        };
      }
      const steps = resolvedSteps(registration);
      if (!steps.every(chordHasKey)) {
        if (canWarn && true && hotkey !== "") {
          const text = JSON.stringify(hotkey);
          if (!(this.#warnedInvalid ??= /* @__PURE__ */ new Set()).has(text)) {
            this.#warnedInvalid.add(text);
            console.warn(`[hotkeys] Invalid hotkey ${text} was not registered`);
          }
        }
        return inactiveHandle(callback);
      }
      if (canWarn && true) for (const { key, meta, alt } of steps) {
        if (key !== void 0 && !isKeyNameShape(key)) console.warn(`[hotkeys] Unknown key '${key}' in '${formatForMessage(registration.hotkey)}' (names are case-sensitive)`);
        const index = key ? "!@#$%^&*()<>".indexOf(key) : -1;
        const text = formatForMessage(registration.hotkey);
        if (platform === "mac" && meta && !alt && index >= 0 && !(warnedOnMac ??= /* @__PURE__ */ new Set()).has(text)) {
          warnedOnMac.add(text);
          const usKey = "1234567890,."[index];
          console.warn(`[hotkeys] '${text}' does not fire on a US Mac keyboard, where Command+Shift+${usKey} reports '${usKey}'. Register it with Shift and ${index < 10 ? "that key" : index === 10 ? "[Comma]" : "[Period]"} too.`);
        }
      }
      if (this.#findConflictingRegistration(registration)) handleConflict(formatForMessage(registration.hotkey), options.conflictBehavior ?? "warn");
      const listenOn = listenerTarget(registration);
      this.#listeners.add(listenOn, !!registration.options.capture, id, movesAfterDelegatedHandlers(registration.options));
      this.#listenerTargets.set(id, listenOn);
      if (followsRoot(registration)) this.#follow(registration.target, id);
      this.#markLive(id);
      this.registrations.setState((prev) => new Map(prev).set(id, registration));
      const manager = this;
      return {
        get id() {
          return id;
        },
        unregister: () => {
          manager.#unregister(id);
        },
        trigger: (event) => manager.trigger(id, event),
        get callback() {
          return manager.registrations.state.get(id)?.callback ?? callback;
        },
        set callback(newCallback) {
          const reg = manager.registrations.state.get(id);
          if (reg) reg.callback = newCallback;
        },
        setOptions: (newOptions) => {
          manager.registrations.setState((prev) => {
            const reg = prev.get(id);
            if (!reg) return prev;
            const defaults = {
              ...registrationDefaults(reg.kind),
              platform: reg.options.platform
            };
            const options2 = { ...reg.options };
            const entries = Object.entries(optionsForKind(reg.kind, newOptions));
            for (const [key, value] of entries) {
              if (key === "platform" && reg.platformHotkeys) continue;
              if (value !== void 0) options2[key] = value;
              else if (key in defaults) options2[key] = defaults[key];
              else delete options2[key];
            }
            if (optionsEqual(reg.options, options2)) {
              if ("meta" in options2) reg.options.meta = options2.meta;
              if (typeof options2.enabled === "function") {
                const changed = isEnabled(reg.options) !== isEnabled(options2);
                reg.options.enabled = options2.enabled;
                if (changed) return new Map(prev);
              }
              return prev;
            }
            const capture = !!reg.options.capture;
            const from = manager.#listenerTargets.get(id) ?? reg.target;
            const to = listenerTarget({
              target: reg.target,
              options: options2
            });
            if (capture !== !!options2.capture || from !== to) {
              manager.#listeners.remove(from, capture, id);
              manager.#listeners.add(to, !!options2.capture, id, movesAfterDelegatedHandlers(options2));
              manager.#listenerTargets.set(id, to);
            } else if (movesAfterDelegatedHandlers(options2) && !movesAfterDelegatedHandlers(reg.options)) manager.#listeners.add(to, capture, id, true);
            const follows = followsRoot({
              target: reg.target,
              options: options2
            });
            if (follows !== followsRoot(reg)) {
              if (follows) manager.#follow(reg.target, id);
              else manager.#unfollow(reg.target, id);
            }
            if (getRegistrationStatus(reg, manager) !== "active" && getRegistrationStatus({
              ...reg,
              options: options2
            }, manager) === "active" && !(reg.kind === "chord" && options2.eventType === "keyup")) manager.#markLive(id);
            return new Map(prev).set(id, {
              ...reg,
              options: options2
            });
          });
        },
        get isActive() {
          return manager.registrations.state.has(id);
        }
      };
    }
    /**
    * Unregisters a hotkey by its registration ID.
    */
    #unregister(id) {
      const registration = this.registrations.state.get(id);
      if (!registration) return;
      this.#pendingReleases.delete(id);
      this.#liveDuring.delete(id);
      this.registrations.setState((prev) => {
        const next = new Map(prev);
        next.delete(id);
        return next;
      });
      this.#listeners.remove(this.#listenerTargets.get(id) ?? registration.target, !!registration.options.capture, id);
      this.#listenerTargets.delete(id);
      this.#unfollow(registration.target, id);
      this.#clearSequenceReset(id);
    }
    /** Moves a registration's listener to its element's root when it changes. */
    #follow(target, id) {
      let follower = this.#followers.get(target);
      if (!follower) {
        const ids = /* @__PURE__ */ new Set();
        const listener = () => {
          const to = rootOf(target);
          for (const followerId of ids) {
            const from = this.#listenerTargets.get(followerId);
            if (!from || to === from) continue;
            this.#listeners.remove(from, false, followerId);
            this.#listeners.add(to, false, followerId, true);
            this.#listenerTargets.set(followerId, to);
          }
          this.#listeners.recount(to);
        };
        for (const type of FOLLOW_EVENTS) listen(target, type, listener, true);
        follower = {
          ids,
          listener
        };
        this.#followers.set(target, follower);
      }
      follower.ids.add(id);
    }
    #unfollow(target, id) {
      const follower = this.#followers.get(target);
      if (!follower?.ids.delete(id) || follower.ids.size) return;
      for (const type of FOLLOW_EVENTS) target.removeEventListener(type, follower.listener, true);
      this.#followers.delete(target);
    }
    /**
    * Clears a sequence's progress, and notifies subscribers, once its timeout
    * passes without another step. Key presses check the timeout too, so this
    * only keeps views such as `matchedStepCount` current.
    */
    #scheduleSequenceReset(id, delay) {
      this.#clearSequenceReset(id);
      if (delay > 2147483647) return;
      this.#sequenceResetTimers.set(id, setTimeout(() => {
        this.#sequenceResetTimers.delete(id);
        const registration = this.registrations.state.get(id);
        if (registration?.kind !== "sequence" || registration.currentIndex === 0) return;
        const remaining = registration.lastKeyTime + sequenceTimeout(registration) - Date.now();
        if (remaining >= 0) {
          this.#scheduleSequenceReset(id, remaining + 1);
          return;
        }
        registration.currentIndex = 0;
        registration.lastKeyTime = 0;
        this.#notify();
      }, delay));
    }
    /** Ends a sequence's attempt in progress and its reset timer. */
    #endAttempt(registration) {
      registration.currentIndex = 0;
      registration.lastKeyTime = 0;
      this.#clearSequenceReset(registration.id);
    }
    #clearSequenceReset(id) {
      const timer = this.#sequenceResetTimers.get(id);
      if (timer === void 0) return;
      clearTimeout(timer);
      this.#sequenceResetTimers.delete(id);
    }
    /** The sequences among `ids` that listen in the phase, in registration order. */
    #sequencesIn(ids, capture) {
      const result = [];
      for (const id of ids) {
        const registration = this.registrations.state.get(id);
        if (registration?.kind === "sequence" && !!registration.options.capture === capture) result.push(registration);
      }
      return result;
    }
    /** The live registration, unless it was removed or moved to another phase. */
    #currentIn(registration, capture) {
      const current = this.registrations.state.get(registration.id);
      return current && !!current.options.capture === capture ? current : void 0;
    }
    /**
    * Processes keyboard events for a specific target and event type.
    * A key that continues a sequence in progress belongs to that sequence, so
    * chords and other sequences' first steps skip it. Otherwise chords and
    * first steps of sequences may both fire.
    */
    #processTargetEvent(event, target, eventType, capture, ids, first) {
      if (first) {
        this.#sequenceOwned.set(event, this.#isOwnedBySequence(event, eventType));
        this.#endPresses(event, eventType);
      }
      if (capture || !this.#followers.size && !event.cancelBubble) {
        this.#processRound(event, target, eventType, capture, ids);
        return;
      }
      const rounds = /* @__PURE__ */ new Map();
      for (const id of ids) {
        const registration = this.registrations.state.get(id);
        if (!registration) continue;
        const round = rounds.get(registration.target) ?? /* @__PURE__ */ new Set();
        rounds.set(registration.target, round.add(id));
      }
      const path = rounds.size > 1 || !rounds.has(target) ? event.composedPath() : [];
      const order = [...rounds.keys()].filter((other) => other === target || path.includes(other)).sort((a, b) => a === target ? 1 : b === target ? -1 : path.indexOf(a) - path.indexOf(b));
      const arrivedStopped = event.cancelBubble;
      for (const roundTarget of order) {
        const round = /* @__PURE__ */ new Set();
        for (const id of rounds.get(roundTarget)) {
          const delegated = this.registrations.state.get(id)?.options.afterDelegatedHandlers;
          if (!event.cancelBubble || !delegated && arrivedStopped) round.add(id);
        }
        this.#processRound(event, roundTarget, eventType, capture, round);
      }
    }
    #processRound(event, target, eventType, capture, ids) {
      const { state } = this.registrations;
      const chords = [];
      const rest = [];
      for (const id of ids) {
        const registration = state.get(id);
        if (registration?.kind === "chord" && !!registration.options.capture === capture) chords.push(registration);
        else rest.push(id);
      }
      this.#processChords(event, target, eventType, capture, chords);
      this.#processSequences(event, target, eventType, capture, this.#sequencesIn(rest, capture));
    }
    #processChords(event, target, eventType, capture, registrations) {
      if (eventType === "keyup") {
        let cleared = false;
        for (const registration of registrations) if (registration.hasFired && this.#shouldResetRegistration(registration, event)) {
          registration.hasFired = false;
          registration.activeMatch = void 0;
          cleared = true;
        }
        if (cleared) this.#notify();
      }
      if (isRecordingEvent(event) || this.#sequenceOwned.get(event)) return;
      const matches = [];
      let reserved = false;
      const reads = {};
      const ended = this.#endedPresses.get(event);
      for (const registration of registrations) {
        const { parsedChord, id } = registration;
        const { eventType: firesOn, preventDefault, platform } = registration.options;
        const press = eventType === "keydown" && firesOn === "keyup";
        if (firesOn !== eventType && !press || ignoredInInput(registration, event, target)) continue;
        const released = ended?.get(id);
        if (eventType === "keyup" && !released) continue;
        let result = matchKeyboardEvent(event, parsedChord, platform, reads);
        if (!result.matched && !released) continue;
        const live = this.#isLive(registration);
        const skipped = this.#skips(registration, event);
        if (press) {
          if (skipped) this.#pendingReleases.delete(id);
          else {
            if (live && preventDefault) this.#prevent(event);
            else if (!live && preventDefault === "always") reserved = true;
            if (!event.repeat) this.#pendingReleases.set(id, result);
          }
          continue;
        }
        if (!live && preventDefault !== "always" || skipped) continue;
        if (!live) {
          reserved = true;
          continue;
        }
        if (released && !result.matched) result = released;
        matches.push([registration, result]);
      }
      if (reserved && !matches.length && !this.#handledByLiveHotkey(event, eventType)) this.#prevent(event);
      let bestRank = -1;
      let bestScore = 0;
      for (const [registration, { score }] of matches) {
        const rank = this.#scopeRank(registration.options.scope);
        if (rank > bestRank || rank === bestRank && score > bestScore) {
          bestRank = rank;
          bestScore = score;
        }
      }
      const best = matches.filter(([registration, { score }]) => score === bestScore && this.#scopeRank(registration.options.scope) === bestRank);
      const physical = best.some(([{ parsedChord }]) => parsedChord.code);
      for (const [snapshot, match] of best) {
        if (physical && !snapshot.parsedChord.code) continue;
        if (this.#scopeRank(snapshot.options.scope) !== bestRank) continue;
        const registration = this.#currentIn(snapshot, capture);
        if (!registration || !this.#isLive(registration)) continue;
        this.#consume(registration, event);
        if (eventType === "keyup") {
          this.#fire(registration, event);
          continue;
        }
        if (!registration.options.requireReset || !registration.hasFired || !event.repeat) {
          if (registration.options.requireReset) {
            registration.hasFired = true;
            registration.activeMatch = match.identity;
          }
          this.#fire(registration, event);
        }
      }
    }
    /**
    * Whether the event continues or completes a sequence in progress whose
    * target the event reaches. The repeats and keyup of a keydown that a
    * sequence owns belong to the sequence too.
    */
    #isOwnedBySequence(event, eventType) {
      const key = event.code || normalizeKeyName(event.key);
      if (eventType === "keyup") {
        const ownedKeydown = this.#sequenceOwnedKeys.delete(key);
        return this.#continuesSequence(event, eventType) || ownedKeydown;
      }
      if (event.repeat) return this.#sequenceOwnedKeys.has(key);
      const owned = this.#continuesSequence(event, eventType);
      if (owned) this.#sequenceOwnedKeys.add(key);
      else this.#sequenceOwnedKeys.delete(key);
      return owned;
    }
    #continuesSequence(event, eventType) {
      if (isRecordingEvent(event) || !isSequenceStep(event)) return false;
      const path = event.composedPath();
      const now = Date.now();
      for (const registration of this.registrations.state.values()) {
        if (registration.kind !== "sequence" || registration.currentIndex === 0 || !this.#isLive(registration) || registration.options.eventType !== eventType || this.#skips(registration, event) || now - registration.lastKeyTime > sequenceTimeout(registration)) continue;
        const target = registration.target;
        if (path.includes(isDocumentLevel(target) ? getTargetDocument(target) : target) && !ignoredInInput(registration, event, target) && matchKeyboardEvent(event, registration.parsedSequence[registration.currentIndex], registration.options.platform).matched) return true;
      }
      return false;
    }
    #processSequences(event, target, eventType, capture, registrations) {
      if (registrations.length === 0) return;
      if (isRecordingEvent(event)) {
        let changed2 = false;
        for (const registration of registrations) if (registration.currentIndex > 0) {
          this.#endAttempt(registration);
          changed2 = true;
        }
        if (changed2) this.#notify();
        return;
      }
      if (!isSequenceStep(event)) return;
      const now = Date.now();
      let changed = false;
      const reads = {};
      const candidates = /* @__PURE__ */ new Map();
      const bestScores = /* @__PURE__ */ new Map();
      let bestScore = 0;
      for (const registration of registrations) {
        if (!this.#isLive(registration) || ignoredInInput(registration, event, target) || registration.options.eventType !== eventType || this.#skips(registration, event)) continue;
        if (registration.currentIndex > 0 && now - registration.lastKeyTime > sequenceTimeout(registration)) {
          registration.currentIndex = 0;
          changed = true;
        }
        const expected = registration.parsedSequence[registration.currentIndex];
        if (!expected) continue;
        const { platform } = registration.options;
        let match = matchKeyboardEvent(event, expected, platform, reads);
        let nextIndex = registration.currentIndex + 1;
        if (!match.matched && registration.currentIndex > 0) {
          match = matchKeyboardEvent(event, registration.parsedSequence[0], platform, reads);
          nextIndex = 1;
        }
        const score = nextIndex === 1 && this.#sequenceOwned.get(event) ? 0 : match.score;
        const rank = this.#scopeRank(registration.options.scope);
        candidates.set(registration.id, {
          score,
          nextIndex,
          rank
        });
        bestScores.set(rank, Math.max(bestScores.get(rank) ?? 0, score));
        bestScore = Math.max(bestScore, score);
      }
      const completed = [];
      for (const registration of registrations) {
        const candidate = candidates.get(registration.id);
        if (!candidate) continue;
        if (candidate.score > 0 && candidate.score === bestScores.get(candidate.rank)) {
          registration.lastKeyTime = now;
          registration.currentIndex = candidate.nextIndex;
          changed = true;
          if (registration.currentIndex >= registration.parsedSequence.length) {
            registration.currentIndex = 0;
            completed.push(registration);
          } else if (registration.options.preventDefault) this.#prevent(event);
        } else if (registration.currentIndex > 0 && !(bestScore === 0 && keepsSequenceProgress(event))) {
          registration.currentIndex = 0;
          changed = true;
        }
      }
      for (const registration of registrations) {
        if (!candidates.has(registration.id)) continue;
        if (registration.currentIndex > 0) this.#scheduleSequenceReset(registration.id, registration.lastKeyTime + sequenceTimeout(registration) + 1 - now);
        else this.#clearSequenceReset(registration.id);
      }
      if (changed && completed.length === 0) this.#notify();
      const bestRank = Math.max(...completed.map((registration) => this.#scopeRank(registration.options.scope)));
      for (const snapshot of completed) {
        if (this.#scopeRank(snapshot.options.scope) !== bestRank) continue;
        const registration = this.#currentIn(snapshot, capture);
        if (!registration || !this.#isLive(registration)) continue;
        this.#consume(registration, event);
        this.#fire(registration, event);
      }
    }
    /**
    * Ends keyup chords' presses at the first listener an event reaches, so a
    * key that a chord's own listener never receives still counts. A new press
    * cancels every press in progress, and a release of the pressed key or of
    * one of the chord's modifiers ends that press. The chord's own listener
    * then fires it, if the release reaches it.
    */
    #endPresses(event, eventType) {
      if (eventType === "keydown") {
        if (!event.repeat) this.#pendingReleases.clear();
        return;
      }
      const ended = /* @__PURE__ */ new Map();
      const eventKey = normalizeKeyName(event.key);
      for (const [id, press] of this.#pendingReleases) {
        const { parsedChord, options } = this.registrations.state.get(id);
        const pressed = press.identity.code;
        if (matchKeyboardEvent(event, parsedChord, options.platform).matched || pressed !== "" && pressed === event.code || parsedChord.modifiers.includes(eventKey) && !event.getModifierState(eventKey)) {
          ended.set(id, press);
          this.#pendingReleases.delete(id);
        }
      }
      this.#endedPresses.set(event, ended);
    }
    /**
    * The event being dispatched in the target's window. A listener inside a
    * shadow root can't read `window.event`, so the last keydown stands in.
    */
    /**
    * The key event being dispatched now, if any. The keydown a window listener
    * saw wins while it is still dispatching, so a click or focus handler that
    * the keydown triggered still counts as that keydown.
    */
    #currentEvent() {
      const keydown = this.#keydown;
      if (keydown?.eventPhase) return keydown;
      const event = typeof window === "undefined" ? void 0 : window.event;
      return event?.eventPhase && event.type.startsWith("key") ? event : void 0;
    }
    /** Marks a registration that went live during the current key event. */
    #markLive(id) {
      const event = this.#currentEvent();
      if (event) this.#liveDuring.set(id, event);
    }
    #prevent(event) {
      if (!event.defaultPrevented) this.#prevented.add(event);
      event.preventDefault();
    }
    /**
    * Whether the registration skips the event: Escape belongs to a dialog,
    * popover, or menu outside its target, another listener prevented the
    * event and the registration skips such events, or the event was being
    * dispatched when the registration went live.
    */
    #skips(registration, event) {
      return this.#wentLiveDuring(registration, event) || yieldsEscape(event, registration.target, registration.options.scope !== "global") || !!registration.options.ignoreDefaultPrevented && event.defaultPrevented && !this.#prevented.has(event);
    }
    /**
    * Whether the registration, or its scope, went live during this event's
    * dispatch, or, for a sequence, this is the release of the key press it
    * went live during. Keyup chords track their releases themselves.
    */
    #wentLiveDuring(registration, event) {
      return [this.#liveDuring.get(registration.id), this.#scopeLiveDuring.get(registration.options.scope)].some((live) => live === event || !!live && registration.kind === "sequence" && event.type === "keyup" && live.type === "keydown" && (live.code || live.key) === (event.code || event.key));
    }
    /** Applies a matched registration's preventDefault and stopPropagation options. */
    #consume(registration, event) {
      if (registration.options.preventDefault) this.#prevent(event);
      if (registration.options.stopPropagation) event.stopPropagation();
    }
    /** Counts a trigger, notifies subscribers (such as devtools), and runs the callback. */
    #fire(registration, event, context = this.#callbackContext(registration)) {
      registration.triggerCount++;
      if (registration.kind === "sequence") registration.hasFired = true;
      this.#notify();
      const prevented = event.defaultPrevented;
      try {
        registration.callback(event, context);
      } catch (error) {
        reportError(error);
      }
      if (!prevented && event.defaultPrevented) this.#prevented.add(event);
    }
    #callbackContext(registration) {
      return registration.kind === "chord" ? {
        kind: "chord",
        hotkey: registration.hotkey,
        parsedChord: registration.parsedChord
      } : {
        kind: "sequence",
        hotkey: registration.hotkey,
        parsedSequence: registration.parsedSequence
      };
    }
    /**
    * Finds an existing registration on the same target, scope, and event type whose steps
    * resolve to the same identity. Each side keeps its own platform, so `Mod+S` on macOS
    * and `Mod+S` on Windows are different bindings.
    */
    #findConflictingRegistration(candidate) {
      const steps = resolvedSteps(candidate);
      for (const registration of this.registrations.state.values()) if (registration.target === candidate.target && registration.options.scope === candidate.options.scope && registration.options.eventType === candidate.options.eventType && parsedStepsEqual(resolvedSteps(registration), steps)) return registration;
      return null;
    }
    /**
    * Determines if a registration should be reset based on the keyup event.
    */
    #shouldResetRegistration(registration, event) {
      const parsed = registration.parsedChord;
      const releasedKey = normalizeKeyName(event.key);
      const code = registration.activeMatch?.code;
      if (code && event.code === code) return true;
      return (parsed.code !== void 0 ? event.code === parsed.code : keysEqual(releasedKey, parsed.key)) || parsed.modifiers.includes(releasedKey);
    }
    /**
    * Runs a registration's callback without a key press, as for a command
    * palette entry or a devtools button. The callback gets the same context as
    * a key press. Without `event`, it gets a `keydown` (or the registration's
    * `eventType`) for the hotkey, or a sequence's last step, that is never
    * dispatched, so `event.isTrusted` is false.
    *
    * Only `enabled` is checked. Scopes, focus, `ignoreInputs`, and
    * `requireReset` don't apply, since the caller chose to run it, and
    * `preventDefault` and `stopPropagation` aren't applied to `event`. Counts
    * the call in `triggerCount`, ends a sequence's attempt in progress, and
    * notifies subscribers like a key press. An error the callback throws is
    * reported in a microtask, as for a key press, and `trigger` still returns
    * true.
    *
    * @param id - The registration id, such as a view's or a handle's `id`
    * @param event - The event to pass to the callback
    * @returns Whether the callback ran: false when the id isn't registered or
    *   the registration is disabled
    */
    trigger(id, event) {
      const registration = this.registrations.state.get(id);
      if (!registration || !isEnabled(registration.options)) return false;
      if (registration.kind === "sequence") this.#endAttempt(registration);
      this.#fire(registration, event ?? syntheticEvent(registration));
      return true;
    }
    /**
    * Resets the progress of every in-progress sequence.
    */
    resetSequenceProgress() {
      for (const registration of this.registrations.state.values()) if (registration.kind === "sequence") {
        registration.currentIndex = 0;
        registration.lastKeyTime = 0;
      }
      for (const timer of this.#sequenceResetTimers.values()) clearTimeout(timer);
      this.#sequenceResetTimers.clear();
      this.#notify();
    }
    /**
    * Gets the number of registered hotkeys, chords and sequences.
    */
    getRegistrationCount() {
      return this.registrations.state.size;
    }
    /**
    * Checks if a specific hotkey is registered.
    *
    * @param hotkey - The chord, sequence, or hotkey object to check. An object
    *   matches by any of its hotkeys for the registration's platform.
    * @param target - Optional target element to match (if provided, both hotkey and target must match)
    * @returns True if a matching registration exists
    */
    isRegistered(hotkey, target) {
      for (const registration of this.registrations.state.values()) if (sameHotkey(registration, hotkey) && (target === void 0 || registration.target === target)) return true;
      return false;
    }
    /**
    * Checks whether a hotkey can fire now: at least one registration is
    * enabled, in an active scope, and listening where key presses go. A
    * registration on `document` or `window` always is; one on an element is
    * only while focus is inside that element. An app hotkey matches
    * registrations by id, so custom hotkeys apply.
    *
    * @param hotkey - A chord, sequence, hotkey object, or app hotkey. No hotkey
    *   (`undefined`, `null`, or `''`) returns false.
    * @param ofAppHotkey - Count only the registrations of this app hotkey, to
    *   ask whether one of its own registrations has the hotkey
    * @returns True if a registration that can fire exists
    */
    hasActiveRegistration(hotkey, ofAppHotkey) {
      if (!hotkey) return false;
      const id = typeof hotkey === "object" && "~appHotkey" in hotkey ? hotkey.id : void 0;
      for (const registration of this.registrations.state.values()) if (this.#isLive(registration) && targetHasFocus(registration.target) && (id === void 0 ? sameHotkey(registration, hotkey) : registration.options.appHotkeyId === id) && (!ofAppHotkey || registration.options.appHotkeyId === ofAppHotkey.id)) return true;
      return false;
    }
    /**
    * Destroys the manager and removes all listeners.
    */
    destroy() {
      for (const timer of this.#sequenceResetTimers.values()) clearTimeout(timer);
      this.#sequenceResetTimers.clear();
      this.#listeners.destroy();
      this.#listenerTargets.clear();
      for (const [target, { listener }] of this.#followers) for (const type of FOLLOW_EVENTS) target.removeEventListener(type, listener, true);
      this.#followers.clear();
      this.#pendingReleases.clear();
      this.registrations.setState(() => /* @__PURE__ */ new Map());
      this.appHotkeys.setState(() => null);
    }
  };
  function getHotkeyManager() {
    return HotkeyManager.getInstance();
  }
  return __toCommonJS(tanstack_hotkeys_entry_exports);
})();
