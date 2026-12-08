// Local workspace UI. No protocol or remote input changes.
export function matchesWorkspaceQuery(text, query) {
  const terms = String(query ?? '').trim().toLocaleLowerCase().split(/\s+/).filter(Boolean);
  const normalized = String(text ?? '').toLocaleLowerCase();
  return terms.every(term => normalized.includes(term));
}
export function nextDirectionalIndex(rects, current, direction) {
  if (!rects.length) return -1;
  if (current < 0 || current >= rects.length) return 0;
  const origin = rects[current];
  let best = current, score = Infinity;
  for (let i = 0; i < rects.length; i++) {
    if (i === current) continue;
    const dx = rects[i].x - origin.x, dy = rects[i].y - origin.y;
    const forward = direction === 'left' ? -dx : direction === 'right' ? dx : direction === 'up' ? -dy : dy;
    if (forward <= 1) continue;
    const across = direction === 'left' || direction === 'right' ? Math.abs(dy) : Math.abs(dx);
    const cost = forward + 2 * across;
    if (cost < score) { best = i; score = cost; }
  }
  return best;
}
let activeWorkspace = null;
export function verifiedWorkspaceFingerprint(value) {
  const fingerprint = String(value || '').trim().replace(/:/g, '').toLowerCase();
  return /^[a-f0-9]{64}$/.test(fingerprint) ? fingerprint : '';
}
export function workspaceRouteKey(transport, host, port = 19878, serial = '') {
  return transport === 'usb' ? 'usb:' + serial : String(host).trim() + ':' + port;
}
export function captureDeviceFocus(list) {
  const focused = list.contains(document.activeElement) ? document.activeElement : null;
  const row = focused?.closest('[data-workspace-route]');
  return row ? { route: row.dataset.workspaceRoute, action: focused.dataset.workspaceAction } : null;
}
export function restoreDeviceFocus(list, state) {
  if (!state || document.activeElement !== document.body) return;
  const row = [...list.querySelectorAll('[data-workspace-route]')].find(el => el.dataset.workspaceRoute === state.route);
  const target = row && [...row.querySelectorAll('[data-workspace-action]')].find(el => el.dataset.workspaceAction === state.action && !el.disabled);
  (target || document.getElementById('workspaceDeviceSearch'))?.focus({preventScroll:true});
}
function availableRouteRows() {
  return [...document.querySelectorAll('#workspaceHome [data-workspace-route]')].filter(row => {
    for (let node = row; node && node.id !== 'workspaceHome'; node = node.parentElement) if (node.hidden) return false;
    return true;
  });
}
function matchesSelection(row, selection) {
  if (selection.fingerprint) return row.dataset.workspaceFingerprint === selection.fingerprint;
  return row.dataset.workspaceRoute === selection.route && row.closest('[id]')?.id === selection.listId;
}
function currentRoute(selection) {
  return availableRouteRows().find(row => row.dataset.workspaceRoute === selection.route &&
    row.closest('[id]')?.id === selection.listId && matchesSelection(row, selection)) || null;
}
function deviceRoutes(selection) {
  const rows = availableRouteRows().filter(row => matchesSelection(row, selection));
  // Two different discovery sources may report the same endpoint. Prefer the selected live source.
  const preferred = currentRoute(selection);
  const routes = new Map();
  if (preferred) routes.set(preferred.dataset.workspaceRoute, preferred);
  for (const row of rows) if (!routes.has(row.dataset.workspaceRoute)) routes.set(row.dataset.workspaceRoute, row);
  return [...routes.values()];
}
function showWorkspace(selection, focus = false) {
  activeWorkspace = selection;
  const page = document.getElementById('workspaceDevicePage');
  const home = document.getElementById('workspaceHome');
  if (!page || !home) return;
  const rows = deviceRoutes(selection);
  const row = currentRoute(selection) || rows[0];
  home.hidden = true;
  page.hidden = false;
  document.getElementById('workspaceDeviceTitle').textContent = selection.title;
  document.getElementById('workspaceDeviceSubtitle').textContent = row?.dataset.workspaceSubtitle || selection.subtitle;
  const actionsEl = document.getElementById('workspaceDeviceActions');
  const status = document.getElementById('workspaceDeviceUnavailable');
  status.hidden = rows.some(routeRow => routeRow.closest('[id]')?.id !== 'recentDevicesList');
  status.textContent = rows.length ? (document.documentElement.lang?.startsWith('zh') ? '已保存连接地址，在线状态未确认。' : 'Saved endpoint; online status unconfirmed.') : (document.documentElement.lang?.startsWith('zh') ? '设备暂不可用，请重新搜索。' : 'Device unavailable; rescan to reconnect.');
  const focusedAction = actionsEl.contains(document.activeElement) ? document.activeElement.dataset.workspaceAction : null;
  const sources = rows.flatMap(routeRow => [...routeRow.querySelectorAll('[data-workspace-action]:not([data-workspace-action="details"])')].map(source => ({source, routeRow})));
  const busy = !!document.getElementById('connectCastBtn')?.disabled;
  const signature = JSON.stringify(sources.map(({source, routeRow}) => [routeRow.dataset.workspaceRoute, routeRow.closest('[id]')?.id, source.dataset.workspaceAction, source.textContent, source.disabled, busy]));
  if (actionsEl.dataset.signature !== signature || actionsEl.dataset.route !== selection.route || actionsEl.dataset.list !== selection.listId) {
  actionsEl.dataset.signature = signature;
  actionsEl.dataset.route = selection.route;
  actionsEl.dataset.list = selection.listId;
  actionsEl.replaceChildren();
  for (const {source, routeRow} of sources) {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = source.className;
    const route = routeRow.dataset.workspaceRoute;
    const listId = routeRow.closest('[id]')?.id;
    const action = source.dataset.workspaceAction;
    button.dataset.workspaceAction = listId + ':' + route + ':' + action;
    button.textContent = source.textContent + (rows.length > 1 ? ' · ' + route : '');
    button.disabled = source.disabled || busy;
    button.addEventListener('click', () => {
      const live = currentRoute({...selection, route, listId});
      const target = live && [...live.querySelectorAll('[data-workspace-action]')].find(el => el.dataset.workspaceAction === action);
      if (target && !target.disabled && !document.getElementById('connectCastBtn')?.disabled) target.click();
      else refreshWorkspaceSelection();
    });
    actionsEl.append(button);
  }
  if (focusedAction) ([...actionsEl.children].find(el => el.dataset.workspaceAction === focusedAction && !el.disabled) || document.getElementById('workspaceDeviceBack'))?.focus({preventScroll:true});
  }
  const history = document.getElementById('standaloneHistorySection');
  const historySlot = document.getElementById('workspaceDeviceHistory');
  if (history && historySlot && history.parentElement !== historySlot) historySlot.append(history);
  filterWorkspaceHistory();
  if (focus) document.getElementById('workspaceDeviceBack')?.focus();

}
export function historyMatchesDevice(entry, target) {
  if (!target) return false;
  const left = verifiedWorkspaceFingerprint(entry.certFingerprint);
  const right = verifiedWorkspaceFingerprint(target.certFingerprint || target.fingerprint);
  if (left && right) return left === right;
  return Boolean(entry.deviceKey && entry.deviceKey === (target.deviceKey || target.route));
}
export function resolveWorkspaceHistoryTarget(entry) {
  if (typeof document === 'undefined' || entry.transport === 'usb') return {};
  const fingerprint = verifiedWorkspaceFingerprint(entry.certFingerprint);
  if (!fingerprint) return {};
  const matches = availableRouteRows().filter(row => row.dataset.workspaceFingerprint === fingerprint && !row.dataset.workspaceRoute.startsWith('usb:'));
  const row = matches.find(row => row.closest('[id]')?.id !== 'recentDevicesList') || matches[0];
  if (!row) return {};
  const route = row.dataset.workspaceRoute;
  const end = route.lastIndexOf(':');
  const port = Number(route.slice(end + 1));
  if (end < 1 || !Number.isInteger(port) || port < 1 || port > 65535) return {};
  return {host: route.slice(0, end), port, certFingerprint: fingerprint};
}
export function captureWorkspaceFocus() {
  if (typeof document === 'undefined') return null;
  const focused = document.activeElement;
  const row = focused?.closest('[data-workspace-focus-key]');
  const parent = row?.closest('[id]');
  if (!row || !parent) return null;
  const controls = row.matches('button') ? [row] : [...row.querySelectorAll('button,input,select,a[href]')];
  return {rootId: parent.id, key: row.dataset.workspaceFocusKey, index: controls.indexOf(focused)};
}
export function restoreWorkspaceFocus(state) {
  if (!state || typeof document === 'undefined' || document.activeElement !== document.body) return;
  const root = document.getElementById(state.rootId);
  const row = [...(root?.querySelectorAll('[data-workspace-focus-key]') || [])].find(el => el.dataset.workspaceFocusKey === state.key && !el.closest('[hidden],.workspace-filtered'));
  const controls = row?.matches('button') ? [row] : [...(row?.querySelectorAll('button,input,select,a[href]') || [])];
  const target = controls[state.index];
  if (target && !target.disabled && target.getClientRects().length) target.focus({preventScroll:true});
  else root?.closest('.stage-overlay')?.querySelector('button:not([disabled])')?.focus({preventScroll:true});
}
function filterWorkspaceHistory() {
  const history = document.getElementById('standaloneHistoryList');
  if (!history) return;
  for (const card of history.querySelectorAll('[data-history-device]')) {
    const matches = !activeWorkspace || historyMatchesDevice({deviceKey:card.dataset.historyDevice,certFingerprint:card.dataset.historyFingerprint},activeWorkspace);
    card.classList.toggle('workspace-filtered', !matches);
  }
  const empty = document.getElementById('workspaceHistoryEmpty');
  if (empty) empty.hidden = !activeWorkspace || !!history.querySelector('[data-history-device]:not(.workspace-filtered)');
  document.getElementById('standaloneHistorySection')?.classList.toggle('workspace-scoped-history', Boolean(activeWorkspace));
}
export function refreshWorkspaceSelection() {
  if (activeWorkspace) showWorkspace(activeWorkspace);
}
export function attachDeviceWorkspace(row, title, subtitle, actions, label, route, listId, fingerprint = '') {
  if (!route || !listId || row.dataset.workspaceRoute) return;
  row.dataset.workspaceRoute = route;
  row.dataset.workspaceFingerprint = verifiedWorkspaceFingerprint(fingerprint);
  row.dataset.workspaceSubtitle = subtitle;
  actions.forEach((action, index) => { action.dataset.workspaceAction = String(index); });
  const detail = document.createElement('button');
  detail.type = 'button';
  detail.className = 'mini-btn workspace-detail-btn';
  detail.textContent = label;
  detail.dataset.workspaceAction = 'details';
  detail.addEventListener('click', () => showWorkspace({route, listId, title, subtitle, fingerprint: row.dataset.workspaceFingerprint}, true));
  row.append(detail);
}
function install() {
  const $ = id => document.getElementById(id);
  const lobby = $('lobbyView'), stage = $('stageView');
  if (!lobby || !stage) return;
  const deviceSearch = $('workspaceDeviceSearch'), settingsSearch = $('workspaceSettingsSearch');
  const feedback = $('workspaceConnectionFeedback');
  for (const id of ['castTrustBox', 'castErrorBox']) { const box = $(id); if (box && feedback) feedback.append(box); }
  const connectBtn = $('connectCastBtn');
  if (connectBtn) new MutationObserver(() => refreshWorkspaceSelection()).observe(connectBtn, {attributes:true,attributeFilter:['disabled']});
  const closeWorkspace = () => {
    const old = activeWorkspace;
    activeWorkspace = null;
    $('workspaceDevicePage').hidden = true;
    $('workspaceHome').hidden = false;
    const history = $('standaloneHistorySection');
    const slot = $('workspaceHistoryHome');
    if (history && slot) slot.append(history);
    filterWorkspaceHistory();
    filterDevices();
    const row = old && currentRoute(old);
    (row?.querySelector('[data-workspace-action="details"]') || deviceSearch)?.focus();
  };
  $('workspaceDeviceBack')?.addEventListener('click', closeWorkspace);
  const historyList = $('standaloneHistoryList');
  if (historyList) new MutationObserver(filterWorkspaceHistory).observe(historyList, {childList:true});
  const layout = $('workspaceLayoutSelect');
  try { layout.value = localStorage.getItem('opalcast.workspace.layout') || 'grid'; } catch {}
  const applyLayout = () => {
    const mode = ['list','grid','large'].includes(layout.value) ? layout.value : 'grid';
    $('workspaceHome').dataset.layout = mode;
    try { localStorage.setItem('opalcast.workspace.layout', mode); } catch {}
  };
  layout?.addEventListener('change', applyLayout);
  if (layout) applyLayout();
  const settingsPanel = $('workspaceSettingsPanel'), settingsButton = $('workspaceSettingsBtn');
  const deviceLists = ['desktopMdnsList', 'desktopAdbList', 'usbTetherList', 'desktopUsbTetherList', 'recentDevicesList', 'bleNearbyList']
    .map($).filter(Boolean);
  const filterDevices = () => {
    let matches = 0;
    for (const list of deviceLists) for (const row of list.children) {
      if (!row.matches('button') && !row.querySelector('button')) continue;
      const matched = matchesWorkspaceQuery(row.textContent, deviceSearch.value);
      row.classList.toggle('workspace-filtered', !matched);
      if (matched && !list.closest('[hidden]')) matches++;
    }
    $('workspaceSearchEmpty').hidden = !deviceSearch.value.trim() || matches > 0;
  };
  deviceSearch?.addEventListener('input', filterDevices);
  for (const id of ['modeWifiBtn','modeUsbBtn']) $(id)?.addEventListener('click', () => queueMicrotask(filterDevices));
  const observer = new MutationObserver(() => {
    if (!activeWorkspace) filterDevices();
    else refreshWorkspaceSelection();
  });
  for (const list of deviceLists) observer.observe(list, {childList:true, subtree:true, characterData:true, attributes:true, attributeFilter:['hidden']});
  for (const id of ['desktopMdnsSection','desktopUsbSection','recentDevicesWrap','paneCast']) if ($(id)) observer.observe($(id), {attributes:true,attributeFilter:['hidden']});
  const settingsSlot = $('workspaceSettingsSlot');
  if (settingsSlot && settingsPanel) {
    settingsSlot.append(settingsPanel);
    settingsPanel.hidden = false;
  }
  settingsButton?.addEventListener('click', () => {
    $('tabSettingsBtn')?.click();
    settingsSearch?.focus();
  });
  const tray = $('hideToTrayRow'), desktopHeading = $('workspaceDesktopSettingsHeading');
  if (tray && desktopHeading) {
    const sync = () => { desktopHeading.hidden = tray.hidden; };
    new MutationObserver(sync).observe(tray, {attributes:true,attributeFilter:['hidden']});
    sync();
  }
  settingsSearch?.addEventListener('input', () => {
    let matches = 0;
    for (const heading of settingsPanel.querySelectorAll('.workspace-setting-heading')) {
      let visible = 0;
      const content = heading.nextElementSibling;
      const rows = content?.matches('.form-grid') ? [...content.querySelectorAll(':scope > .field')] : content ? [content] : [];
      for (const row of rows) {
        const matched = matchesWorkspaceQuery(heading.textContent + ' ' + row.textContent, settingsSearch.value);
        row.classList.toggle('workspace-filtered', !matched);
        if (matched && !row.hidden) visible++;
      }
      heading.classList.toggle('workspace-filtered', !visible);
      matches += visible;
    }
    $('workspaceSettingsEmpty').hidden = !settingsSearch.value.trim() || matches > 0;
  });
  const toolbar = $('stageToolbar'), more = $('tbMoreControlsBtn'), toolbarActions = toolbar?.querySelector('.tb-actions');
  const secondary = ['tbPinBtn','tbStandalonePrefsGroup','tbBlackoutBtn','tbFilesBtn','tbDialerBtn','tbScreenshotBtn','tbRecordBtn','tbStatsBtn','tbMicBtn','tbCameraBtn'].map($).filter(Boolean);
  for (const control of secondary) { control.classList.add('workspace-secondary-control'); toolbarActions?.append(control); }
  const setMore = expanded => {
    toolbar?.classList.toggle('workspace-controls-expanded', expanded);
    more?.setAttribute('aria-expanded', String(expanded));
    if (!expanded && secondary.some(control => control.contains(document.activeElement))) more?.focus();
  };
  more?.addEventListener('click', () => {
    setMore(more.getAttribute('aria-expanded') !== 'true');
    toolbarActions?.scrollIntoView({block:'nearest', inline:'nearest'});
  });
  new MutationObserver(() => { if (stage.hidden) setMore(false); }).observe(stage, {attributes:true,attributeFilter:['hidden']});
  const stats = $('workspaceStatsHud'), statsText = $('workspaceStatsText'), statsButton = $('tbStatsBtn');
  statsButton?.addEventListener('click', () => {
    stats.hidden = !stats.hidden;
    statsButton.setAttribute('aria-pressed', String(!stats.hidden));
    statsText.textContent = $('stageTelemetry').textContent;
  });
  new MutationObserver(() => {
    if (stage.hidden) { stats.hidden = true; statsButton.setAttribute('aria-pressed', 'false'); }
    else { statsText.textContent = ''; }
  }).observe(stage, {attributes:true, attributeFilter:['hidden']});
  const modalClose = new Map([['tofuModalOverlay','tofuRejectBtn'],['lobbyAppsModalOverlay','closeLobbyAppsModalBtn'],['reloadStandaloneModalOverlay','reloadCancelBtn'],['feedbackModalOverlay','fbCancelBtn'],['fileManagerOverlay','closeFileManagerBtn'],['dialerModalOverlay','closeDialerModalBtn']]);
  const modalStack = [];
  const visible = el => !!el && !el.closest('[hidden],.workspace-filtered') && el.getClientRects().length > 0;
  const candidatesIn = root => [...root.querySelectorAll('button,input,textarea,select,a[href],summary')].filter(el => !el.disabled && visible(el));
  const activeModal = () => modalStack.at(-1)?.element || null;
  const candidates = () => candidatesIn(activeModal() || lobby);
  const syncModalStack = () => {
    for (let i = modalStack.length - 1; i >= 0; i--) {
      const item = modalStack[i];
      if (visible(item.element)) continue;
      const wasTop = i === modalStack.length - 1;
      modalStack.splice(i, 1);
      if (wasTop && visible(item.previous)) item.previous.focus({preventScroll:true});
    }
    for (const id of modalClose.keys()) {
      const element = $(id);
      if (visible(element) && !modalStack.some(item => item.element === element)) {
        modalStack.push({element, previous:document.activeElement});
        element.setAttribute('role','dialog');
        element.setAttribute('aria-modal','true');
        ($(modalClose.get(id)) || candidatesIn(element)[0])?.focus({preventScroll:true});
      }
    }
    const top = activeModal();
    if (top && !top.contains(document.activeElement)) candidatesIn(top)[0]?.focus({preventScroll:true});
  };
  const modalObserver = new MutationObserver(syncModalStack);
  for (const id of modalClose.keys()) if ($(id)) modalObserver.observe($(id),{attributes:true,attributeFilter:['hidden']});
  const goBack = () => {
    const modal = activeModal();
    if (modal) { $(modalClose.get(modal.id))?.click(); return true; }
    if (activeWorkspace && visible($('workspaceDevicePage'))) { closeWorkspace(); return true; }
    return false;
  };
  function move(direction) {
    const list = candidates();
    const rects = list.map(el => {const r = el.getBoundingClientRect(); return {x:r.x+r.width/2,y:r.y+r.height/2};});
    const next = nextDirectionalIndex(rects, list.indexOf(document.activeElement), direction);
    if (next >= 0) list[next].focus({preventScroll:false});
  }
  document.addEventListener('keydown', event => {
    const modal = activeModal();
    if (lobby.hidden && !modal) return;
    if (event.key === 'Escape' && goBack()) { event.preventDefault(); event.stopImmediatePropagation(); return; }
    if (event.key === 'Tab' && modal) {
      const list = candidates();
      const index = list.indexOf(document.activeElement);
      if (list.length && (index < 0 || (event.shiftKey ? index === 0 : index === list.length - 1))) {
        event.preventDefault(); (event.shiftKey ? list.at(-1) : list[0]).focus();
      }
      return;
    }
    if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey ||
      event.target.matches('input,textarea,select,[contenteditable]')) return;
    const direction = {ArrowLeft:'left',ArrowRight:'right',ArrowUp:'up',ArrowDown:'down'}[event.key];
    if (direction) { event.preventDefault(); event.stopImmediatePropagation(); move(direction); }
  }, true);
  // Poll only while a controller is connected, the lobby is visible and the document has focus.
  let frame = 0, previous = new Set(), armed = false;
  const stop = () => { if (frame) cancelAnimationFrame(frame); frame = 0; previous.clear(); armed = false; };
  function poll() {
    frame = 0;
    if (lobby.hidden || document.hidden || !document.hasFocus()) { previous.clear(); return; }
    const pad = Array.from(navigator.getGamepads?.() || []).find(p => p?.mapping === 'standard');
    if (!pad) { previous.clear(); return; }
    const pressed = new Set([0,1,12,13,14,15].filter(i => pad.buttons[i]?.pressed));
    if (!pressed.size) armed = true;
    for (const index of pressed) if (armed && !previous.has(index)) {
      if (index === 0) {
        const target = document.activeElement;
        if (target instanceof HTMLElement && candidates().includes(target)) {
          if (target.matches('button,a[href],summary,input[type=checkbox],input[type=radio]')) target.click();
        }
      } else if (index === 1) {
        goBack();
      } else move({12:'up',13:'down',14:'left',15:'right'}[index]);
    }
    previous = pressed;
    if (!lobby.hidden) frame = requestAnimationFrame(poll);
  }
  const start = () => { if (!frame && !lobby.hidden && !document.hidden && document.hasFocus() && Array.from(navigator.getGamepads?.() || []).some(p=>p?.mapping==='standard')) frame = requestAnimationFrame(poll); };
  window.addEventListener('gamepadconnected', start);
  window.addEventListener('gamepaddisconnected', () => {stop(); start();});
  window.addEventListener('focus', start);
  window.addEventListener('blur', stop);
  document.addEventListener('visibilitychange', () => {stop(); start();});
  new MutationObserver(() => {stop(); start();}).observe(lobby,{attributes:true,attributeFilter:['hidden']});
  start();
}
if (typeof document !== 'undefined') {
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', install, {once:true});
  else install();
}
