'use strict';

const $ = selector => document.querySelector(selector);
const $$ = selector => document.querySelectorAll(selector);
const el = (tag, text, style) => {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (style) node.className = style;
  return node;
};
function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  const use = document.createElementNS(svg.namespaceURI, 'use');
  use.setAttribute('href', '#i-' + name);
  svg.append(use);
  svg.setAttribute('aria-hidden', 'true');
  svg.classList.add(name);
  return svg;
}
function button(label, glyph, handler, style = 'icon-btn') {
  const node = el('button', undefined, style);
  if (glyph) node.append(icon(glyph));
  if (style === 'icon-btn') node.setAttribute('aria-label', label);
  else node.append(label);
  node.title = label;
  node.onclick = handler;
  return node;
}

// The launch secret never goes into the URL sent to the desktop service.
let token = location.hash.slice(1);
if (token) {
  history.replaceState(null, '', location.pathname);
  try { sessionStorage.setItem('sendwich', token); } catch { /* Private browsing. */ }
} else {
  try { token = sessionStorage.getItem('sendwich'); } catch { /* Storage unavailable. */ }
}

let local, listing, busy = false, view = 'share', ended = false;
let macInstalled = false;
let allDrives = false, folderAllowsWrites = true;
let toastTimer, uploadJob, uploadTarget;
let polling = false;
const selfPeers = new Set(), deviceViews = new Map(), unavailable = new Set();
const sessions = () => local?.sessions || [];
const session = id => sessions().find(peer => peer.peerId === id);
let deferredHistory;
let sortBy = 'name', sortOrder = 1;
let visible = [], selected = new Set();
let page = 0;
const pageSize = 200;
const currentPage = () => visible.slice(page * pageSize, (page + 1) * pageSize);
const collator = new Intl.Collator('ko', { numeric: true, sensitivity: 'base' });
const communicationError = '센드위치 앱에 연결할 수 없어요. 앱이 실행 중인지 확인하세요.';
const endpoint = (name, path) => '/api/' + name +
  (path == null ? '' : '?' + new URLSearchParams({path}));

function guardPeer(setHeader, peer = listing || local) {
  if (peer?.address) setHeader('X-Sendwich-Peer', peer.address);
  if (peer?.peerId) setHeader('X-Sendwich-Peer-Id', peer.peerId);
}
async function api(name, params, path, peer) {
  const options = {
    headers: { 'X-Sendwich': token }, cache: 'no-store', redirect: 'error'
  };
  if (['list', 'ticket', 'mkdir', 'disconnect', 'duplex'].includes(name)) {
    guardPeer((header, value) => options.headers[header] = value, peer);
  }
  if (params !== undefined) {
    options.method = 'POST';
    options.body = new URLSearchParams(params);
  }
  let response;
  try { response = await fetch(endpoint(name, path), options); }
  catch { throw new Error(communicationError); }
  const result = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(result.error || '요청을 처리하지 못했어요.');
  return result;
}

function notify(text, error = false) {
  if (ended) return;
  const toast = $('#toast');
  clearTimeout(toastTimer);
  toast.textContent = text;
  toast.classList.toggle('error', error);
  toast.hidden = false;
  toastTimer = setTimeout(() => toast.hidden = true, error ? 6000 : 3000);
}
function lock(state) {
  busy = state;
  for (const control of $$('#choose,#stop,#test,#test-remote,#refresh-local,#refresh-peers,#peers button,#install,#install-quit,#startup,#connect,#address,#password,#disconnect,#mkdir,#upload,#refresh,#get,#create,#crumbs button,#rows button,#duplex,#prepare-share,#offer-action,#open-paired,#retry-peer,#retry-root,#forget-peer,#device-nav button,#devices button')) {
    control.disabled = state;
  }
  $('#start').disabled = state || restricted() || (!allDrives && !local?.folder);
  $('#scope-folder').disabled = $('#scope-drives').disabled =
    $('#port').disabled = $('#write').disabled = state || !!local?.sharing || restricted();
  if (local) autoControls();
  $('main').setAttribute('aria-busy', state);
}
async function run(operation) {
  if (busy || ended) return;
  lock(true);
  try { await operation(); }
  catch (error) { notify(error.message, true); }
  finally {
    lock(false);
    if (deferredHistory !== undefined) {
      const id = deferredHistory;
      deferredHistory = undefined;
      restoreHistory(id);
    }
  }
}
async function copy(text, label) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    // Clipboard access can be denied even for loopback pages.
    const input = el('textarea');
    input.value = text;
    document.body.append(input);
    input.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch { /* Show a manual fallback. */ }
    input.remove();
    if (!ok) { window.prompt(label + ' 복사', text); return; }
  }
  notify(label + ' 복사 완료');
}
function reveal(field, toggle, show) {
  field.type = show ? 'text' : 'password';
  toggle.replaceChildren(icon(show ? 'hidden' : 'eye'));
  toggle.title = show ? '연결 키 숨기기' : '연결 키 보기';
  toggle.setAttribute('aria-label', toggle.title);
}
for (const [input, toggle] of [['#key', '#reveal'], ['#password', '#show-password']]) {
  $(toggle).onclick = () => reveal($(input), $(toggle), $(input).type === 'password');
}

function mutual() {
  return local?.connected && ['incoming', 'outgoing'].includes(local.duplex);
}
function restricted(status = local) {
  return !!(status?.automatic || status?.autoPending);
}
function manualShare() {
  return !!local?.sharing && !restricted();
}
function selfConnection() {
  return local.connected && (selfPeers.has(local.peerId) ||
    local.address === '127.0.0.1:' + local.port || local.address === 'localhost:' + local.port);
}
function scopeText() {
  const name = local.allDrives ? '전체 드라이브(숨김 파일 포함)' : local.folder;
  return name + ' · ' + (local.readOnly ? '읽기 전용' : '업로드 허용');
}
function showChoice() {
  $('#duplex-choice').hidden = !manualShare();
  $('#duplex-later').hidden = local.sharing || restricted();
  $('#duplex-auto').hidden = !restricted();
  $('#duplex-scope').textContent = !manualShare() ? '' : $('#duplex').checked
    ? '상대 기기에서도 내 공유 항목을 볼 수 있어요.\n' + scopeText()
    : '이 연결로는 상대 기기의 공유 항목만 열어요.';
}
function showDuplex() {
  showChoice();
  const active = mutual();
  const partner = local.connected && !selfConnection();
  const name = listing?.device || local.address;
  const paired = $('#paired');
  paired.hidden = !(partner && (manualShare() || active));
  if (!paired.hidden) {
    paired.classList.toggle('connected', active);
    $('#paired-text').textContent = active
      ? name + ' · 양방향으로 연결됐어요.'
      : name + ' · 내 공유 항목도 이 기기에서 열 수 있게 할까요?';
    $('#open-paired').replaceChildren(active ? '원격 탐색' : '양방향 연결', icon('arrow'));
  }
  $('#offer').hidden = !partner || active || restricted();
  if (!$('#offer').hidden) {
    $('#offer-text').textContent = local.sharing
      ? '상대 기기에 공유할 범위 · ' + scopeText()
      : '서로 탐색하려면 이 컴퓨터에서도 공유를 시작하세요.';
    $('#offer-action').textContent = local.sharing ? '양방향 연결' : '내 폴더 공유';
  }
}
$('#duplex').onchange = showChoice;
function navigate(next) {
  view = next;
  const share = next === 'share';
  const active = share ? local?.sharing : sessions().length;
  $('#heading').textContent = share ? '내 폴더 공유' : '원격 탐색';
  $('#status').classList.toggle('active', !!active);
  $('#status').textContent = share ? (local?.autoPending ? '공유 대기' : local?.automatic ? '자동 공유 중' : active ? '공유 중' : '공유 꺼짐') :
    active ? active + '대 연결' : '연결 안 됨';
  for (const id of ['share', 'remote']) {
    const nav = $('#nav-' + id);
    if (next === id) nav.setAttribute('aria-current', 'page');
    else nav.removeAttribute('aria-current');
    $('#' + id).hidden = next !== id || !local;
  }
  $('#nav-share .dot').hidden = !local?.sharing;
  $('#nav-remote .dot').hidden = !sessions().length;
  $('#device-nav').hidden = !local?.connected;
  $('#connect-area').hidden = !!local?.connected;
  $('#waiting-peer').hidden = !local?.connected || !!listing;
  $('#browser').hidden = !listing;
  if (local) showDuplex();
  if (!share) reveal($('#key'), $('#reveal'), false);
  if (share) reveal($('#password'), $('#show-password'), false);
}
function switchView(id) {
  if (ended || !local || busy) return;
  navigate(id);
  window.scrollTo(0, 0);
  if (id === 'remote' && local.connected) {
    trackPeer(local.peerId);
    if (!listing) run(loadPeer);
  }
}
$('#nav-share').onclick = $('#prepare-share').onclick = () => switchView('share');
$('#nav-remote').onclick = () => {
  if (view === 'remote' && local?.connected) return backToDevices();
  switchView('remote');
};

function addressRow(ip, tail) {
  const port = local.sharing ? local.port : $('#port').value;
  const address = ip + ':' + port;
  const row = el('div', undefined, 'data-row');
  const label = el('span', tail ? 'Tailscale' : '내부망', 'label');
  label.prepend(icon(tail ? 'tail' : 'lan'));
  const value = el('div', undefined, 'value');
  value.append(el('span', address, 'mono'));
  value.append(button('주소 복사', 'copy', () => copy(address, '연결 주소')));
  row.append(label, value);
  if (local.sharing) {
    row.append(button('링크 복사', 'link', () => {
      const link = 'sendwich://' + address;
      if (tail) copy(link, 'Tailscale 링크');
      else copy(link + '#' + local.key, '키를 포함한 내부망 링크');
    }, 'btn small'));
  }
  return row;
}
function showAddresses() {
  // Only the desktop service can confirm a Tailscale address.
  const tail = $('#tail-address');
  if (local.tailIp) {
    tail.replaceChildren(addressRow(local.tailIp, true));
  } else {
    const message = el('p', 'Tailscale 연결을 확인할 수 없어요. Tailscale을 켜고 새로고침하세요.', 'no-network');
    message.prepend(icon('tail'));
    tail.replaceChildren(message);
  }
  const box = $('#addresses');
  $('#lan').hidden = restricted();
  if (restricted()) {
    $('#lan').open = false;
    box.replaceChildren();
    $('#network-hint').textContent = '자동 공유는 Tailscale로만 연결해요. 내부망을 사용하려면 자동 공유를 중지한 뒤 직접 공유를 시작하세요.';
    return;
  }
  const lan = local.addresses.filter(ip => ip !== local.tailIp);
  box.replaceChildren(...lan.map(ip => addressRow(ip, false)));
  if (!lan.length) box.append(el('p', '표시할 내부망 주소가 없어요.', 'no-network'));
  $('#lan-hint').hidden = !local.sharing;
  $('#network-hint').textContent = '공유 중에는 같은 Tailscale 계정의 기기에서 키 없이 연결할 수 있어요.' +
    (local.sharing ? ' 탭을 닫아도 공유는 계속됩니다.' : '');
}
function highlightPeer() {
  const host = $('#address').value.trim().split(':')[0];
  for (const item of $$('#peers button')) item.setAttribute('aria-pressed', item.dataset.ip === host);
}
function showPeers() {
  const box = $('#peers');
  const devices = local.tailIp ? [...local.tailPeers] : [];
  devices.sort((a, b) => b.online - a.online || collator.compare(a.name, b.name));
  $('#peers-hint').textContent = !local.tailIp
    ? 'Tailscale을 켜고 새로고침하세요. 같은 계정의 기기를 찾을 수 있어요.'
    : !devices.length ? '다른 기기가 없어요. 같은 계정으로 Tailscale에 로그인했는지 확인하세요.'
    : '기기를 고르면 연결 주소를 입력해 드려요. 이미 연결된 기기는 바로 열려요.';
  box.replaceChildren();
  for (const device of devices) {
    const item = el('button');
    item.type = 'button';
    item.dataset.ip = device.ip;
    const name = el('bdi', device.name || device.ip);
    name.title = name.textContent;
    const info = el('span');
    info.append(name, el('span', device.ip, 'mono'));
    item.append(info, el('span', device.online ? '온라인' : '오프라인', device.online ? 'online' : 'offline'));
    item.onclick = () => {
      const address = device.ip + ':47821';
      const live = sessions().find(peer => peer.address === address && peer.duplex !== 'incoming');
      if (live && !unavailable.has(live.peerId)) return selectDevice(live.peerId);
      $('#address').value = address;
      setConnectionKey('');
      highlightPeer();
      $('#connect').focus();
    };
    box.append(item);
  }
  highlightPeer();
}
const autoSelectors = [$('#auto-device'), $('#auto-extra')];
function chosenDevices() {
  return autoSelectors.map(select => select.value).filter(Boolean);
}
function savedTargets() {
  return (local.startupDevice || '').split(',').filter(Boolean);
}
function autoControls() {
  const ids = chosenDevices();
  const same = [...ids].sort().join() === savedTargets().sort().join();
  const apply = $('#auto-apply');
  apply.textContent = !local.startupDevice ? '자동 공유 켜기' :
    !same ? '공유 기기 변경' : restricted() ? '설정됨' : '다시 시작';
  apply.disabled = busy || !local.startupEnabled || manualShare() || !ids.length ||
    (same && restricted()) || new Set(ids).size !== ids.length ||
    !ids.every(id => local.tailPeers.some(device => device.id === id));
  for (const [index, select] of autoSelectors.entries()) {
    select.disabled = busy || manualShare() || !local.tailPeers.length ||
      (index === 1 && !autoSelectors[0].value && !select.value);
    for (const option of select.options) {
      if (option.value) option.disabled = option.value === autoSelectors[1 - index].value ||
        !local.tailPeers.some(device => device.id === option.value);
    }
  }
  $('#auto-disable').hidden = !local.startupDevice;
  $('#auto-disable').disabled = busy;
}
function startupPlatform() {
  return local.startupPlatform === 'macOS' ? 'macOS' : 'Windows';
}
$('#install').onclick = () => run(async () => {
  if (!local?.macInstallable || macInstalled || startupPlatform() !== 'macOS') return;
  const install = $('#install');
  install.textContent = '설치 중…';
  try {
    const status = await api('install', {});
    macInstalled = true;
    updateStatus(status);
  } finally { install.textContent = 'Mac에 설치'; }
});
$('#install-quit').onclick = () => $('#exit').showModal();
function showStartup(keepDraft = false) {
  const mac = startupPlatform() === 'macOS';
  $('#mac-install').hidden = !mac || (!local.macInstallable && !macInstalled);
  if (mac && macInstalled) {
    $('#mac-install').classList.add('complete');
    $('#mac-install-title').textContent = 'Mac에 센드위치를 설치했어요.';
    $('#mac-install-hint').textContent = '이 앱을 종료한 뒤 Finder에서 ⇧⌘G를 누르고 ~/Applications/Sendwich.app을 입력해 여세요. 설치한 앱의 ‘내 폴더 공유’에서 자동 실행을 설정하세요.';
    $('#install').hidden = true;
    $('#install-quit').hidden = false;
  }
  $('#startup-row').hidden = !local.startupSupported;
  $('#startup-label').textContent = startupPlatform() + ' 로그인 시 자동 실행';
  $('#startup-hint').textContent = mac
    ? '브라우저를 열지 않고 메뉴 막대에서 실행해요.'
    : '브라우저를 열지 않고 작업 표시줄의 알림 영역에서 실행해요.';
  $('#mac-access-hint').hidden = !mac;
  $('#startup').checked = !!local.startupEnabled;
  $('#auto-settings').hidden = !local.startupEnabled;
  if (!local.startupSupported || !local.startupEnabled) return;
  const saved = savedTargets();
  const options = local.tailPeers.filter(peer => peer.id);
  for (const [index, select] of autoSelectors.entries()) {
    const value = keepDraft ? select.value : saved[index] || '';
    const addOption = (id, label) => {
      const option = el('option', label);
      option.value = id;
      select.append(option);
    };
    select.replaceChildren();
    addOption('', index ? '두 번째 기기 없음' : 'Tailscale 기기 선택');
    if (value && !options.some(peer => peer.id === value)) addOption(value, '지정한 기기 · 확인 대기');
    for (const peer of options)
      addOption(peer.id, (peer.name || '내 기기') + ' · ' + peer.ip + (peer.online ? '' : ' · 오프라인'));
    select.value = value;
  }
  const status = $('#auto-status');
  status.classList.toggle('active', !!local.automatic);
  if (manualShare()) status.textContent = '지금 공유를 중지하면 자동 공유 기기를 설정할 수 있어요.';
  else if (restricted()) status.textContent = (local.autoMessage || (local.autoPending ? 'Tailscale 연결을 기다리고 있어요.' : '자동 공유 중입니다.')) +
    ' 지금 중지해도 다음 로그인 때 다시 시작해요.';
  else if (saved.length) status.textContent = '다음 ' + startupPlatform() + ' 로그인 때 자동 공유를 시작해요.';
  else if (!options.length) status.textContent = 'Tailscale에 연결하고 같은 계정의 기기를 등록한 뒤 새로고침하세요.';
  else status.textContent = '현재는 로그인하면 앱만 실행해요.';
  autoControls();
}
for (const select of autoSelectors) select.onchange = autoControls;
function renderScope() {
  $('#scope-folder').checked = !allDrives;
  $('#scope-drives').checked = allDrives;
  $('#scope').hidden = local.sharing || restricted();
  $('#share').classList.toggle('all-drives', allDrives);
  $('#drive-warning').hidden = !allDrives;
  $('#auto-warning').hidden = !restricted();
  $('#manual-warning').hidden = restricted();
  $('#share-summary').textContent = restricted()
    ? startupPlatform() + ' 로그인 시 전체 드라이브를 읽기 전용으로 자동 공유해요.'
    : '다른 기기에서 이 컴퓨터의 파일을 가져오거나 보낼 수 있어요.';
  if (restricted()) {
    const targets = savedTargets().map((id, index) => {
      const target = local.tailPeers.find(peer => peer.id === id);
      return target ? (target.name || '내 기기') + ' (' + target.ip + ')' : '지정한 기기 ' + (index + 1) + ' · 확인 대기';
    });
    $('#folder-name').textContent = '전체 드라이브 · 읽기 전용';
    $('#folder-path').textContent = 'Tailscale · ' +
      targets.join('\n') +
      (local.autoPending ? '\n' + (local.autoMessage || '자동 공유를 준비하고 있어요.') : '');
  } else if (allDrives) {
    $('#folder-name').textContent = $('#write').checked
      ? '전체 드라이브 · 업로드 허용' : '전체 드라이브 · 읽기 전용';
    $('#folder-path').textContent = '이 계정이 접근할 수 있는 모든 로컬 드라이브를 공유합니다. 보호된 항목과 심볼릭 링크는 제외됩니다.';
  } else {
    $('#folder-name').textContent = local.folder
      ? local.folder.split(/[\\/]/).filter(Boolean).pop() || local.folder : '공유할 폴더를 선택하세요';
    $('#folder-path').textContent = local.folder || '선택한 폴더와 하위 폴더를 공유합니다.';
  }
  $('#choose span').textContent = local.folder ? '폴더 변경' : '폴더 선택';
  $('#choose').classList.toggle('primary', !local.folder);
  $('#choose').hidden = local.sharing || restricted() || allDrives;
  $('#start span').textContent = allDrives ? '전체 공유 시작' : '공유 시작';
  $('#start').hidden = local.sharing || restricted();
  $('#start').disabled = busy || restricted() || (!allDrives && !local.folder);
}
$('#scope-folder').onchange = $('#scope-drives').onchange = () => {
  if (!local || busy || local.sharing || restricted()) return;
  allDrives = $('#scope-drives').checked;
  // Upload permission for a selected folder never carries over to the whole machine.
  $('#write').checked = !allDrives && folderAllowsWrites;
  renderScope();
};
$('#write').onchange = () => {
  if (!allDrives) folderAllowsWrites = $('#write').checked;
  renderScope();
};
function samePeer(a, b) {
  return a?.address === b?.address && a?.peerId === b?.peerId;
}

// The service remembers the last device opened. Each browser tab keeps its
// own selection and addresses every operation to that exact session.
function tabStatus(status, id = local?.peerId ?? status.peerId) {
  const target = status.sessions.find(peer => peer.peerId === id);
  return {...status, connected: !!target, peerId: target?.peerId || '',
    address: target?.address || '', duplex: target?.duplex || 'off'};
}
function deviceRow(peer) {
  const id = peer.peerId;
  const failed = unavailable.has(id);
  const mutual = ['incoming', 'outgoing'].includes(peer.duplex);
  const name = peer.name || peer.address;
  const row = el('li');
  const open = el('button', undefined, 'device-open');
  open.classList.toggle('live', !!id);
  open.classList.toggle('failed', failed);
  const glyph = el('span', undefined, 'device-icon');
  glyph.append(icon(mutual ? 'duplex' : id ? 'remote' : 'monitor'));
  const description = el('span', undefined, 'device-description');
  description.append(el('bdi', name));
  if (name !== peer.address) description.append(el('span', peer.address, 'mono'));
  const path = deviceViews.get(id)?.path ?? peer.path;
  if (path) description.append(el('span', path, 'last-path'));
  const state = !id ? (peer.keyless ? '다시 연결' : '연결 키 입력') :
    failed ? '다시 시도' : (mutual ? '양방향 연결' : '연결됨') + (peer.readOnly ? ' · 읽기 전용' : '');
  open.append(glyph, description, el('span', state, 'device-state'), icon('next'));
  open.title = name + ' · ' + state;
  open.onclick = () => id ? selectDevice(id) : openSaved(peer);
  const remove = id ? button('연결 해제', null, () => disconnect(peer), 'text-btn') :
    button('등록 삭제', null, () => forgetDevice(peer), 'text-btn');
  remove.setAttribute('aria-label', name + ' ' + remove.title);
  row.append(open, remove);
  return row;
}
function showDevices() {
  const live = sessions();
  const saved = local.savedDevices.filter(device => !live.some(peer =>
    peer.address === device.address && peer.duplex !== 'incoming'));
  $('#devices').hidden = !live.length && !saved.length;
  $('#device-list').replaceChildren(...live.map(deviceRow), ...saved.map(deviceRow));
  $('#device-notice').textContent = saved.some(device => !device.keyless)
    ? '내부망 연결 키는 저장하지 않아요. 다시 연결할 때 입력하세요.'
    : '연결된 기기를 선택하면 마지막으로 열었던 폴더로 돌아가요. 연결을 해제해도 저장한 기기는 남아요.';
  const tabs = $('#device-tabs');
  tabs.replaceChildren();
  if (live.length > 1) for (const peer of live) {
    const tab = el('button', undefined, 'btn small');
    tab.append(el('bdi', peer.name || peer.address));
    tab.title = peer.address;
    if (peer.peerId === local.peerId) tab.setAttribute('aria-current', 'page');
    tab.classList.toggle('failed', unavailable.has(peer.peerId));
    tab.onclick = () => selectDevice(peer.peerId);
    tabs.append(tab);
  }
  const current = tabs.querySelector('[aria-current]');
  if (current) requestAnimationFrame(() => {
    if (view === 'remote' && current.isConnected) tabs.scrollLeft =
      current.offsetLeft - tabs.offsetLeft - (tabs.clientWidth - current.offsetWidth) / 2;
  });
}
function openSaved(peer) {
  $('#address').value = peer.address;
  setConnectionKey('');
  highlightPeer();
  if (peer.keyless) return run(() => connect(peer.address, ''));
  $('#key-entry').open = true;
  $('#password').focus();
  notify('이 기기의 연결 키를 입력하세요.');
}
$('#add-device').onclick = () => {
  $('#address').value = '';
  setConnectionKey('');
  highlightPeer();
  $('#new-device').scrollIntoView({block: 'nearest'});
  $('#address').focus();
};
function forgetDevice(peer) {
  if (!window.confirm((peer.name || peer.address) + ' 기기를 목록에서 삭제할까요? 이 주소에 연결 중이면 연결도 해제돼요.')) return;
  return run(async () => {
    updateStatus(await api('forget', {address: peer.address}));
    if ($('#address').value === peer.address) {
      $('#address').value = '';
      setConnectionKey('');
      highlightPeer();
    }
    notify('기기 등록을 삭제했어요.');
  });
}
// Keep a single history step from a device to the picker. No credentials,
// device names, addresses or folder paths go in the URL or history state.
function trackPeer(id) {
  if (id && !history.state?.sendwichPeer) {
    history.replaceState({sendwichPeer: ''}, '', location.pathname);
    history.pushState({sendwichPeer: id}, '', location.pathname);
  } else {
    history.replaceState({sendwichPeer: id}, '', location.pathname);
  }
}
function selectDevice(id) {
  return run(async () => {
    if (local.peerId !== id) updateStatus(await api('select', {peerId: id}), id);
    if (id) setConnectionKey('');
    navigate('remote');
    trackPeer(local.peerId);
    window.scrollTo(0, 0);
    if (local.connected) await loadPeer();
  });
}
function backToDevices() {
  if (busy || ended) return;
  if (history.state?.sendwichPeer) history.back();
  else return selectDevice('');
}
$('#device-back').onclick = backToDevices;
function restoreHistory(id) {
  if (local && !ended) return selectDevice(session(id) ? id : '');
}
window.addEventListener('popstate', event => {
  const id = event.state?.sendwichPeer || '';
  if (busy) deferredHistory = id;
  else restoreHistory(id);
});
function clearFolder() {
  if (listing) deviceViews.set(listing.peerId, {
    path: listing.path, selected, query: $('#search').value, page, sortBy, sortOrder
  });
  listing = null;
  uploadTarget = null;
  selected = new Set();
  sortBy = 'name';
  sortOrder = 1;
  page = 0;
  visible = [];
  $('#rows').replaceChildren();
  $('#crumbs').replaceChildren();
  $('#peer').textContent = $('#peer-address').textContent = '';
  $('#search').value = '';
  if ($('#new-folder').open) $('#new-folder').close();
  $('#transfer').hidden = true;
}
function updateStatus(result, preferred) {
  const status = tabStatus(result, preferred);
  const keepDraft = local?.startupEnabled === status.startupEnabled && local?.startupDevice === status.startupDevice;
  if (!local) $('#lan').open = !status.tailIp;
  const newSession = !samePeer(local, status) || local?.connected !== status.connected;
  if (newSession) {
    clearFolder();
    $('#waiting-name').textContent = status.sessions.find(peer => peer.peerId === status.peerId)?.name || status.address;
    $('#waiting-detail').textContent = '공유 항목을 불러오는 중…';
    $('#retry-root').hidden = true;
  }
  for (const peer of sessions()) {
    if (status.sessions.some(item => item.peerId === peer.peerId)) continue;
    deviceViews.delete(peer.peerId);
    unavailable.delete(peer.peerId);
    selfPeers.delete(peer.peerId);
  }
  if (local?.key !== status.key) $('#duplex').checked = true;
  if (restricted(status) || restricted()) folderAllowsWrites = false;
  if (!local || status.sharing || local.sharing || restricted(status) || restricted()) {
    $('#port').value = status.port || 47821;
    allDrives = !!status.allDrives || restricted(status);
    if (!allDrives && !local?.allDrives && !restricted()) folderAllowsWrites = !status.readOnly;
    $('#write').checked = !restricted(status) && (status.sharing ? !status.readOnly : !allDrives && folderAllowsWrites);
  }
  local = status;
  $('#device').textContent = local.device;
  renderScope();
  $('#stop').hidden = !local.sharing && !restricted();
  $('#stop span').textContent = local.autoPending ? '대기 취소' : '공유 중지';
  $('#key-row').hidden = $('#test').hidden = $('#test-remote').hidden = !manualShare();
  $('#key').value = manualShare() ? local.key : '';
  reveal($('#key'), $('#reveal'), false);
  showAddresses();
  showPeers();
  showDevices();
  showStartup(keepDraft);
  navigate(view);
}
$('#port').oninput = () => { if ($('#port').validity.valid) showAddresses(); };
$('#lan').ontoggle = () => { if (!$('#lan').open) reveal($('#key'), $('#reveal'), false); };
$('#copy-key').onclick = () => { if (manualShare()) copy(local.key, '연결 키'); };
$('#choose').onclick = () => run(async () => {
  const label = $('#choose span');
  const before = label.textContent;
  label.textContent = '선택 창 열림…';
  try { updateStatus(await api('choose', {})); }
  finally { if (label.textContent === '선택 창 열림…') label.textContent = before; }
});
$('#start').onclick = () => {
  if (restricted() || !$('#port').reportValidity()) return;
  run(async () => {
    updateStatus(await api('start', { port: Number($('#port').value), readOnly: !$('#write').checked, allDrives }));
    notify(allDrives ? '전체 드라이브 공유를 시작했어요.' : '폴더 공유를 시작했어요.');
  });
};
$('#stop').onclick = () => run(async () => {
  const auto = restricted();
  updateStatus(await api('stop', {}));
  notify(auto && local.startupDevice ? '이번 공유를 중지했어요. 다음 로그인 때 다시 시작해요.' : '공유를 중지했어요.');
});
$('#refresh-local').onclick = $('#refresh-peers').onclick = () => run(async () => {
  updateStatus(await api('status?refresh=true'));
  notify('연결 정보를 새로고침했어요.');
});
function setStartup(enabled, device) {
  return run(async () => {
    const hadDevice = !!local.startupDevice;
    try {
      updateStatus(await api('startup', {enabled, device}));
      notify(!local.startupEnabled ? startupPlatform() + ' 자동 실행을 껐어요.' :
        local.automatic ? '전체 드라이브 자동 공유를 시작했어요.' :
        local.startupDevice ? '자동 공유를 설정했어요.' :
        hadDevice ? '자동 공유를 껐어요. 로그인하면 앱만 실행해요.' : startupPlatform() + ' 로그인 시 백그라운드에서 실행해요.');
    } finally { showStartup(); }
  });
}
$('#startup').onchange = () => setStartup($('#startup').checked, '');
$('#auto-apply').onclick = () => {
  if (!$('#auto-apply').disabled) return setStartup(true, chosenDevices().join(','));
};
$('#auto-disable').onclick = () => setStartup(true, '');

// Incoming sessions are announced on the share page. Listing waits for the remote view.
async function loadPeer(root = false) {
  if (!local.connected || listing) return;
  const id = local.peerId;
  const saved = deviceViews.get(id);
  const path = root ? '' : saved?.path ?? session(id)?.path ?? '';
  $('#waiting-detail').textContent = '공유 항목을 불러오는 중…';
  $('#retry-peer').hidden = true;
  $('#retry-root').hidden = true;
  try {
    await list(path, false, saved);
    navigate(view);
  } catch (error) {
    unavailable.add(id);
    showDevices();
    $('#waiting-detail').textContent = error.message;
    $('#retry-root').hidden = !path;
  } finally { $('#retry-peer').hidden = false; }
}
$('#retry-peer').onclick = () => run(loadPeer);
$('#retry-root').onclick = () => run(() => loadPeer(true));
async function poll() {
  if (!local || ended || busy || polling || document.hidden || !$('#offline').hidden) return;
  const previous = local;
  polling = true;
  try {
    const current = tabStatus(await api('status'), previous.peerId);
    // Never apply an old poll on top of a newer click or another connection.
    if (local !== previous || busy || ended) return;
    const changed = JSON.stringify(current.sessions) !== JSON.stringify(previous.sessions) ||
      JSON.stringify(current.savedDevices) !== JSON.stringify(previous.savedDevices);
    const incoming = current.sessions.some(peer => peer.duplex === 'incoming' && !session(peer.peerId));
    if (samePeer(current, previous) && current.duplex === previous.duplex &&
        current.connected === previous.connected && current.sharing === previous.sharing &&
        current.key === previous.key && current.folder === previous.folder &&
        current.automatic === previous.automatic && current.autoPending === previous.autoPending &&
        current.startupDevice === previous.startupDevice && !changed) {
      local = current;
      const peersChanged = current.tailIp !== previous.tailIp || JSON.stringify(current.tailPeers) !== JSON.stringify(previous.tailPeers);
      if (current.startupEnabled !== previous.startupEnabled || current.startupSupported !== previous.startupSupported ||
          current.macInstallable !== previous.macInstallable || current.startupPlatform !== previous.startupPlatform ||
          peersChanged || current.autoMessage !== previous.autoMessage) {
        showStartup(current.startupEnabled === previous.startupEnabled);
        if (restricted()) renderScope();
      }
      if (current.tailIp !== previous.tailIp || JSON.stringify(current.addresses) !== JSON.stringify(previous.addresses)) showAddresses();
      if (peersChanged) showPeers();
      return;
    }
    const lost = mutual() && (current.duplex === 'off' || !current.connected);
    updateStatus(current);
    lock(false);
    if (!local.connected && previous.connected) trackPeer('');
    if (lost) notify(local.connected ? '양방향 연결이 끝났어요. 상대 기기는 계속 탐색할 수 있어요.'
      : '양방향 연결이 끝났어요.');
    if (incoming) notify('새 양방향 연결이 생겼어요. 원격 탐색의 내 기기에서 열어 보세요.');
  } catch {
    // A background check must not interrupt the user's current action.
  } finally { polling = false; }
}
window.addEventListener('focus', poll);
document.addEventListener('visibilitychange', poll);
setInterval(() => { if (local?.sharing || restricted() || mutual()) poll(); }, 2400);
setInterval(() => { if (!local?.sharing && !restricted() && !mutual()) poll(); }, 8000);
function enableDuplex() {
  if (restricted()) return;
  if (!local.sharing) return switchView('share');
  if (!local.connected || mutual() || selfConnection()) return;
  run(async () => {
    updateStatus(await api('duplex', {shareKey: local.key}));
    notify('양방향으로 연결됐어요. 상대 기기에서도 내 공유 항목을 열 수 있어요.');
  });
}
$('#offer-action').onclick = enableDuplex;
$('#open-paired').onclick = () => mutual() ? switchView('remote') : enableDuplex();

function setConnectionKey(key) {
  $('#password').value = key;
  $('#key-entry').open = !!key;
  reveal($('#password'), $('#show-password'), false);
}
$('#key-entry').ontoggle = () => {
  if (!$('#key-entry').open) setConnectionKey('');
};
function needsLanKey() {
  const host = $('#address').value.trim().split(':')[0];
  return /^(?:10\.|192\.168\.|172\.(?:1[6-9]|2\d|3[01])\.|127\.|169\.254\.|localhost$)/i.test(host);
}
function splitLink() {
  const address = $('#address');
  const match = /^(sendwich:\/\/)?([^/#?\s]+)\/?(?:#([^\s]+))?$/i.exec(address.value.trim());
  if (match && (match[1] || match[3])) {
    address.value = match[2];
    setConnectionKey(match[3] || '');
  }
  if (needsLanKey()) $('#key-entry').open = true;
  highlightPeer();
}
$('#address').oninput = () => {
  // Never reuse a previous device's key when the destination changes.
  if ($('#password').value) setConnectionKey('');
  splitLink();
};
$('#address').onchange = splitLink;
async function connect(address, key, duplex = false) {
  const label = $('#connect').firstChild;
  label.textContent = '연결 중…';
  $('#approval-hint').hidden = !!key;
  try {
    const self = manualShare() && local.key === key;
    const params = {address, key, duplex: !!(manualShare() && duplex && !self)};
    if (params.duplex) params.shareKey = local.key;
    const folder = await api('connect', params);
    if (self) selfPeers.add(folder.peerId);
    $('#address').value = address;
    setConnectionKey('');
    updateStatus(await api('status'), folder.peerId);
    openFolder(folder);
    navigate('remote');
    trackPeer(folder.peerId);
    window.scrollTo(0, 0);
    if (folder.warning) notify(folder.warning, true);
  } finally {
    label.textContent = '폴더 연결';
    $('#approval-hint').hidden = true;
  }
}
$('#connect-form').onsubmit = event => {
  event.preventDefault();
  splitLink();
  const key = $('#key-entry').open ? $('#password').value.trim() : '';
  if (!key && needsLanKey()) {
    $('#password').focus();
    notify('내부망 주소로 연결하려면 상대 기기의 연결 키를 입력하세요.', true);
    return;
  }
  run(() => connect($('#address').value.trim(), key, $('#duplex').checked));
};
$('#test').onclick = $('#test-remote').onclick = () => {
  if (!manualShare()) return;
  run(() => connect('127.0.0.1:' + local.port, local.key));
};
function disconnect(peer) {
  if (!peer) return;
  return run(async () => {
    updateStatus(await api('disconnect', {}, undefined, peer));
    if (!local.connected) trackPeer('');
    notify((peer.name || peer.address) + ' 연결을 해제했어요.');
  });
}
$('#disconnect').onclick = $('#forget-peer').onclick = () => disconnect(session(local.peerId));
function child(name) { return listing.path ? listing.path + '/' + name : name; }
function acceptsUploads() { return listing && !listing.virtualRoot && !listing.readOnly; }
async function list(path, preserve = false, saved) {
  openFolder(await api('list', undefined, path), preserve, saved);
}
function openFolder(folder, preserve = false, saved) {
  if (!local.connected || !samePeer(local, folder)) throw new Error('기기 연결이 바뀌었어요. 내 기기에서 다시 선택하세요.');
  if (unavailable.delete(folder.peerId)) showDevices();
  deviceViews.delete(folder.peerId);
  listing = folder;
  $('#peer').textContent = folder.device;
  $('#peer-address').textContent = folder.address;
  $('#read-only').hidden = !folder.readOnly;
  $('#mkdir').hidden = $('#upload').hidden = !acceptsUploads();
  $('.files-panel').classList.toggle('drives-table', !!folder.virtualRoot);
  $('th.actions').setAttribute('aria-label', folder.virtualRoot ? '열기' : '가져오기');
  const searchHint = folder.virtualRoot ? '저장소 검색' : '현재 폴더에서 검색';
  $('#search').placeholder = searchHint;
  $('#search').setAttribute('aria-label', searchHint);
  if (saved && saved.path === folder.path) {
    ({selected, page, sortBy, sortOrder} = saved);
    $('#search').value = saved.query;
  } else if (!preserve) {
    page = 0;
    selected.clear();
    $('#search').value = '';
  }
  const crumbs = $('#crumbs');
  crumbs.replaceChildren(button('공유 루트', 'folder', () => run(() => list('')), 'crumb'));
  let path = '';
  for (const name of folder.path ? folder.path.split('/') : []) {
    path = path ? path + '/' + name : name;
    const target = path;
    crumbs.append(icon('next'), button(name, null, () => run(() => list(target)), 'crumb'));
  }
  requestAnimationFrame(() => crumbs.scrollLeft = crumbs.scrollWidth);
  renderRows();
}
$('#refresh').onclick = () => run(() => list(listing.path, true));
function prettySize(bytes) {
  if (bytes < 0 || bytes == null) return '—';
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
  let i = 0;
  while (bytes >= 1024 && i < units.length - 1) { bytes /= 1024; ++i; }
  return Number(bytes.toFixed(i > 0 && bytes < 100 ? 1 : 0)) + ' ' + units[i];
}
function prettyDate(epoch) {
  if (epoch <= 0) return '—';
  const date = new Date(epoch);
  const pad = n => String(n).padStart(2, '0');
  return date.getFullYear() + '.' + pad(date.getMonth() + 1) + '.' + pad(date.getDate()) +
    ' ' + pad(date.getHours()) + ':' + pad(date.getMinutes());
}
function select(entry, checked) {
  if (checked) selected.add(entry.name);
  else selected.delete(entry.name);
  showSelection();
}
function showSelection() {
  const count = selected.size;
  $('#selection').hidden = !count;
  $('#selection span').textContent = count.toLocaleString() + '개 선택';
  const entries = currentPage();
  const checked = entries.filter(item => selected.has(item.name)).length;
  $('#select-all').disabled = !visible.length;
  $('#select-all').checked = checked !== 0 && checked === entries.length;
  $('#select-all').indeterminate = checked > 0 && checked < entries.length;
  const zip = count > 1 || visible.some(item => item.dir && selected.has(item.name));
  $('#get').replaceChildren(icon('download'), zip ? 'ZIP 가져오기' : '가져오기');
}
function selectAll(on) {
  for (const item of currentPage()) {
    if (on) selected.add(item.name);
    else selected.delete(item.name);
  }
  for (const box of $$('#rows input')) box.checked = on;
  showSelection();
}
$('#select-all').onchange = event => selectAll(event.target.checked);
$('#clear').onclick = () => { selected.clear(); selectAll(false); };
$('#get').onclick = () => download(visible.filter(e => selected.has(e.name)));
function download(entries) {
  if (!entries.length || listing.virtualRoot) return;
  run(async () => {
    const params = new URLSearchParams();
    for (const entry of entries) params.append('path', child(entry.name));
    const zip = entries.length > 1 || entries[0].dir;
    params.set('zip', String(zip));
    const ticket = await api('ticket', params);
    const url = new URL(ticket.url, location.origin);
    if (url.origin !== location.origin) throw new Error('잘못된 다운로드 주소입니다.');
    const anchor = el('a');
    anchor.href = url.href;
    anchor.download = '';
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
    notify((zip ? 'ZIP ' : '') + '다운로드를 요청했어요. 진행 상황은 브라우저에서 확인하세요.');
  });
}
function makeRow(entry) {
  const row = el('tr');
  const check = el('td', undefined, 'check');
  const box = el('input');
  box.type = 'checkbox';
  box.checked = selected.has(entry.name);
  box.setAttribute('aria-label', entry.name + ' 선택');
  box.onchange = () => select(entry, box.checked);
  check.append(box);
  const image = /\.(jpg|png|jpeg|webp|bmp|gif|svg|heic|avif)$/i.test(entry.name);
  const glyph = listing.virtualRoot ? 'drive' : entry.dir ? 'folder' : image ? 'photo' : 'document';
  const name = el('td');
  const action = button(entry.name, glyph, () => {
    if (entry.dir) run(() => list(child(entry.name)));
    else box.click();
  }, 'file-name');
  action.lastChild.replaceWith(el('span', entry.name));
  name.append(action);
  const actions = el('td', undefined, 'actions');
  if (listing.virtualRoot) actions.append(button(entry.name + ' 열기', 'next', action.onclick));
  else actions.append(button(entry.name + (entry.dir ? ' ZIP 가져오기' : ' 가져오기'), 'download', () => download([entry])));
  row.append(check, name, el('td', entry.dir ? '—' : prettySize(entry.size), 'size'),
    el('td', prettyDate(entry.modified), 'date'), actions);
  return row;
}
function renderRows() {
  const query = $('#search').value.trim().normalize().toLowerCase();
  visible = listing.entries.filter(e => !query || e.name.normalize().toLowerCase().includes(query));
  visible.sort((a, b) => {
    if (a.dir !== b.dir) return a.dir ? -1 : 1;
    const value = sortBy === 'name' ? 0 : a[sortBy] - b[sortBy];
    return sortOrder * (value || collator.compare(a.name, b.name));
  });
  selected = listing.virtualRoot ? new Set() : new Set(visible.filter(e => selected.has(e.name)).map(e => e.name));
  for (const control of $$('[data-sort]')) {
    const th = control.parentElement;
    if (sortBy === control.dataset.sort) th.setAttribute('aria-sort', sortOrder === 1 ? 'ascending' : 'descending');
    else th.removeAttribute('aria-sort');
  }
  showPage(page);
  $('#empty').hidden = !!visible.length;
  if (listing.virtualRoot) {
    $('#empty strong').textContent = query ? '검색 결과가 없어요' : '연결된 저장소가 없어요';
    $('#empty p').textContent = query ? '다른 저장소 이름으로 검색해 보세요.' : '공유 기기의 저장소 권한을 확인하세요.';
    $('#summary').textContent = '저장소 ' + visible.length + '개' +
      (visible.length ? '　저장소를 열고 파일을 선택하세요.' : '');
    return;
  }
  $('#empty strong').textContent = query ? '검색 결과가 없어요' : '폴더가 비어 있어요';
  $('#empty p').textContent = query ? '다른 파일 이름으로 검색해 보세요.' :
    listing.readOnly ? '' : '파일을 여기로 끌어다 놓거나 파일 보내기를 누르세요.';
  const dirs = visible.filter(e => e.dir).length;
  $('#summary').textContent = '폴더 ' + dirs + '개 · 파일 ' + (visible.length - dirs) + '개' +
    (visible.length ? '　여러 항목과 폴더는 ZIP으로 가져옵니다.' : '');
}
function showPage(target) {
  const pages = Math.max(1, Math.ceil(visible.length / pageSize));
  page = Math.max(0, Math.min(target, pages - 1));
  const body = document.createDocumentFragment();
  for (const entry of currentPage()) body.append(makeRow(entry));
  $('#rows').replaceChildren(body);
  $('#pages').hidden = pages < 2;
  $('#pages span').textContent = (page + 1) + ' / ' + pages;
  $('#prev-page').disabled = page === 0;
  $('#next-page').disabled = page + 1 === pages;
  showSelection();
}
function changePage(delta) {
  showPage(page + delta);
  $('.files-panel').scrollIntoView({ block: 'start' });
}
$('#prev-page').onclick = () => changePage(-1);
$('#next-page').onclick = () => changePage(1);
$('#search').oninput = () => { page = 0; renderRows(); };
for (const control of $$('[data-sort]')) {
  control.onclick = () => {
    sortOrder = sortBy === control.dataset.sort ? -sortOrder : 1;
    sortBy = control.dataset.sort;
    page = 0;
    renderRows();
  };
}

$('#mkdir').onclick = () => {
  $('#dirname').value = '';
  $('#new-folder .error').textContent = '';
  $('#new-folder').showModal();
  $('#dirname').focus();
};
$('#new-folder form').onsubmit = event => {
  event.preventDefault();
  const name = $('#dirname').value.trim();
  const warning = $('#new-folder .error');
  if (!name || name === '.' || name === '..' || /[\\/]/.test(name)) {
    warning.textContent = '올바른 폴더 이름을 입력하세요.';
    return;
  }
  run(async () => {
    try { await api('mkdir', {}, child(name)); }
    catch (error) { warning.textContent = error.message; return; }
    $('#new-folder').close();
    notify('폴더를 만들었어요.');
    await list(listing.path);
  });
};

function sendFile(job, file, index) {
  return new Promise((resolve, reject) => {
    const xhr = job.xhr = new XMLHttpRequest();
    xhr.open('POST', endpoint('upload', child(file.name)));
    xhr.responseType = 'json';
    xhr.setRequestHeader('X-Sendwich', token);
    guardPeer((header, value) => xhr.setRequestHeader(header, value));
    xhr.upload.onprogress = event => {
      $('#transfer progress').value = index + event.loaded / Math.max(1, file.size);
      $('#transfer-name').textContent = file.name + ' · ' + prettySize(event.loaded) + ' / ' + prettySize(file.size);
    };
    xhr.upload.onload = () => $('#transfer-name').textContent = file.name + ' · 상대 기기에 저장 중…';
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300) resolve();
      else reject(new Error(xhr.response?.error || '전송하지 못했어요.'));
    };
    xhr.onerror = () => reject(new Error(communicationError));
    xhr.onabort = () => reject(new Error('전송을 취소했어요.'));
    xhr.send(file);
  });
}
function sendFiles(files) {
  if (!files.length || busy || !acceptsUploads()) return;
  run(async () => {
    const job = uploadJob = { cancelled: false };
    const title = $('#transfer h2'), name = $('#transfer-name'), errors = $('#transfer ul');
    const progress = $('#transfer progress');
    progress.max = files.length;
    progress.value = 0;
    errors.replaceChildren();
    $('#transfer').hidden = progress.hidden = $('#cancel').hidden = false;
    $('#hide-transfer').hidden = true;
    let sent = 0;
    for (let i = 0; i < files.length && !job.cancelled; i++) {
      const file = files[i];
      title.textContent = '보내는 중 ' + (i + 1) + ' / ' + files.length;
      name.textContent = file.name;
      try { await sendFile(job, file, i); sent++; }
      catch (error) { errors.append(el('li', file.name + ' · ' + error.message)); }
      progress.value = i + 1;
    }
    title.textContent = job.cancelled ? '전송 취소' : errors.childElementCount ? '일부 파일 전송 실패' : '전송 완료';
    name.textContent = files.length + '개 중 ' + sent + '개를 보냈어요.';
    $('#cancel').hidden = progress.hidden = true;
    $('#hide-transfer').hidden = false;
    uploadJob = null;
    await list(listing.path, true);
  });
}
$('#cancel').onclick = () => {
  if (uploadJob) {
    uploadJob.cancelled = true;
    uploadJob.xhr?.abort();
  }
};
$('#hide-transfer').onclick = () => $('#transfer').hidden = true;
$('#upload').onclick = () => {
  if (!acceptsUploads() || busy) return;
  uploadTarget = listing;
  $('#files').click();
};
$('#files').onchange = event => {
  const files = Array.from(event.target.files);
  event.target.value = '';
  // A peer may have disconnected while the system picker was open.
  if (!uploadTarget || uploadTarget !== listing) {
    notify('보낼 위치가 바뀌었어요. 기기와 폴더를 확인하고 파일을 다시 선택하세요.', true);
    return;
  }
  uploadTarget = null;
  sendFiles(files);
};
function acceptsDrop() {
  return view === 'remote' && acceptsUploads() && !busy && !ended && !$('dialog[open]');
}
document.addEventListener('dragover', event => {
  if (!Array.from(event.dataTransfer.types).includes('Files')) return;
  event.preventDefault();
  event.dataTransfer.dropEffect = acceptsDrop() ? 'copy' : 'none';
  $('.drop').hidden = !acceptsDrop();
});
document.addEventListener('dragleave', event => { if (!event.relatedTarget) $('.drop').hidden = true; });
document.addEventListener('drop', event => {
  if (!Array.from(event.dataTransfer.types).includes('Files')) return;
  event.preventDefault();
  $('.drop').hidden = true;
  if (!acceptsDrop()) return;
  if (Array.from(event.dataTransfer.items).some(item => item.webkitGetAsEntry?.()?.isDirectory)) {
    notify('폴더를 보내려면 먼저 압축하거나 안에 있는 파일만 선택하세요.', true);
    return;
  }
  sendFiles(Array.from(event.dataTransfer.files));
});

for (const close of $$('.close')) close.onclick = () => close.closest('dialog').close();
$('#help').onclick = () => $('#guide').showModal();
$('#quit').onclick = () => $('#exit').showModal();
$('#confirm-quit').onclick = async () => {
  $('#exit').close();
  try {
    await api('quit', {});
    ended = true;
    token = '';
    try { sessionStorage.removeItem('sendwich'); } catch { /* Storage unavailable. */ }
    for (const node of $$('#share,#remote,#status,#toast,#transfer,#offline,#help,.dot')) node.hidden = true;
    for (const node of $$('.sidebar button')) node.disabled = true;
    $('#key').value = $('#password').value = '';
    $('#heading').textContent = '앱 종료';
    $('#closed').hidden = false;
  } catch (error) { notify(error.message, true); }
};
async function boot() {
  $('#offline').hidden = true;
  $('#retry').disabled = true;
  try {
    if (!token) throw new Error('실행 정보가 없어요. 센드위치 앱에서 이 화면을 다시 열어 주세요.');
    const previous = history.state?.sendwichPeer;
    updateStatus(await api('status'), previous);
    if (previous !== undefined || (local.connected && local.duplex !== 'incoming')) {
      navigate('remote');
      trackPeer(local.peerId);
      await loadPeer();
    }
  } catch (error) {
    $('#offline span').textContent = error.message;
    $('#offline').hidden = false;
    $('#status').textContent = '연결 끊김';
  } finally { $('#retry').disabled = false; }
}
$('#retry').onclick = () => run(boot);
run(boot);
