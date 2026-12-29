"use strict";

const byId = (id) => document.getElementById(id);
const audio = byId("audio");
const playerCanvas = document.querySelector(".canvas");
const sessionKey = "pipo.listen-together.guest";
const roomSessionPrefix = sessionKey + ".room.";
const roomClaimPrefix = sessionKey + ".claim.";
const activeRoomKey = sessionKey + ".active";
const sessionLife = 24 * 60 * 60 * 1000;
const sessionRenewalWindow = 60 * 60 * 1000;
const claimLife = 15 * 60 * 1000;
const safeRoomId = /^[A-Za-z0-9_-]{1,64}$/;
const safeId = /^[A-Za-z0-9_-]{1,160}$/;
const safeClaimId = /^[0-9a-f-]{36}$/i;
const silentWav = "data:audio/wav;base64,UklGRnQAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YVAAAACAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgA==";
const pollInterval = 1150;
const liveSessionInterval = 5000;
const liveUnavailableAfter = 15000;
const fileStallAfter = 12000;
const supportsLiveAudio = ["application/vnd.apple.mpegurl", "application/x-mpegURL"].some((type) => {
  const support = audio.canPlayType(type);
  return support === "maybe" || support === "probably";
});
const hostStaleAfter = 16000;
const commandTimeout = 14000;
const searchTimeout = 22000;
const reduceMotion = matchMedia("(prefers-reduced-motion: reduce)");
const widePlayer = matchMedia("(orientation: landscape)");
const lyricGraphemes = typeof Intl.Segmenter === "function" ? new Intl.Segmenter() : null;
const shelfLandscape = matchMedia("(orientation: landscape)");

let invitation = readInvitation();
let session = location.hash ? readSession(invitation || roomFromHash()) : readSession();
let invitationClaim = "";
let snapshot = null;
let receivedAt = 0;
let clockPosition = 0;
let mediaClockPosition = 0;
let online = false;
let hostStale = false;
let pollTimer;
let pollController;
let pollAgain = false;
let liveSessionController;
let nextLiveSessionAt = 0;
let livePlaylist = "";
let liveUnavailableSince = 0;
let liveFailed = false;
let visualRevision = null;
window.listenQueueEnabled = null;
let failures = 0;
let joined = false;
let joining = false;
let entryError = "";
let control = null;
let queuedTransport = null;
let search = null;
let searchMessage = "";
let pendingRoomQueue = null;
let roomBrowseOpener = null;
let roomSearchReturnsToQueue = false;
let roomSongTrack = null;
let commandMessage = "";
let commandError = false;
let renderedTrack = null;
let renderedId = "";
let renderedQueue = null;
let renderedSearch = null;
let renderedLyrics = null;
let roomVisual = null;
let roomVisualRequest = null;
let requestedVisualRev = null;
let visualRetryAt = 0;
let drawnPalette = null;
let immersiveLyrics = false;
let lyricOpener = null;
let lyricGesture = null;
let lyricAnimations = [];
let showLyricTranslation = false;
let lyricWords = [];
let lyricBands = new WeakMap();
let lyricCues = [];
let lyricStarts = [];
let lyricEnds = [];
let lyricRows = [];
let lyricFocus = -1;
let lyricSinging = -1;
let lyricScrollTarget = -1;
let lyricPendingRow = null;
let lyricScrollFrame = 0;
let lyricScrollVelocity = 0;
let lyricStaggers = [];
let lyricPaintFrame = 0;
let lyricPaintAt = 0;
let lyricHoldUntil = 0;
let lyricBrowsing = false;
let lyricTouch = null;
let lyricInterludes = new Map();
let activeLyricInterlude = null;
let scrubValue = null;
let scrubGesture = null;
let scrubCancelled = false;
let shelfIndex = 0;
let shelfPosition = 0;
let shelfExpanded = -1;
let shelfOpening = 0;
let shelfFrame = 0;
let shelfDragFrame = 0;
let shelfCentering = -1;
let shelfAfterOpen = null;
let shelfFlight = null;
let shelfPreview = null;
let shelfPresentation = null;
let shelfRadius = 11;
let shelfWindowCenter = -1;
let shelfCaseSize = 0;
let shelfCards = new Map();
let shelfDrag = null;
let mediaSource = "";
let mediaLive = false;
let measuredEdge = -1;
let edgeDistanceSeconds = null;
let mediaTrack = "";
let mediaEpoch = null;
let mediaLoadedWindowMs = 0;
let mediaOriginReadAt = -Infinity;
let mediaError = "";
let mediaLoading = false;
let mediaRetryAt = 0;
let mediaRetried = false;
let mediaSeekAt = -Infinity;
let filePositionPending = false;
let fileResumePosition = null;
let mediaWaitingAt = 0;
let mediaWaitPosition = 0;
let mediaMetadataTrack = null;
let mediaActionsKey = "";
let mediaPositionKey = "";
let audioPermission = false;
let audioInterrupted = false;
let localPaused = false;
let audioWanted = false;
let playAttempt = null;

function serverRoom() {
  return session?.version === 2;
}

function roomStorageId(room) {
  return (room.version === 2 ? "v2." : "") + room.id;
}

function readSession(requested) {
  if (requested === null) return null;
  try {
    const active = requested ? roomStorageId(requested) : localStorage.getItem(activeRoomKey);
    const version = active?.startsWith("v2.") ? 2 : 1;
    const id = version === 2 ? active.slice(3) : active;
    if (typeof id === "string" && safeRoomId.test(id)) {
      const key = roomSessionPrefix + active;
      const stored = readStoredRecord(localStorage, key);
      if (validSession(stored) && roomStorageId(stored) === active && unexpired(stored)) return stored;
      localStorage.removeItem(key);
      if (localStorage.getItem(activeRoomKey) === active) localStorage.removeItem(activeRoomKey);
    }
  } catch {
    // Safari can restrict persistent storage.
  }
  try {
    const stored = readStoredRecord(sessionStorage, sessionKey);
    if (stored && (!validSession(stored) || (stored.expiresAt != null && !unexpired(stored)))) {
      sessionStorage.removeItem(sessionKey);
    } else if (stored && (!requested || roomStorageId(stored) === roomStorageId(requested))) {
      return stored;
    }
  } catch {
    // The old per-tab store may be unavailable.
  }
  return null;
}

function readStoredRecord(storage, key) {
  try {
    return JSON.parse(storage.getItem(key));
  } catch {
    storage.removeItem(key);
    return null;
  }
}

function unexpired(value) {
  return Number.isFinite(value?.expiresAt) && value.expiresAt > Date.now();
}

function validSession(value) {
  return typeof value?.id === "string" && safeRoomId.test(value.id) &&
    typeof value.token === "string" && safeId.test(value.token);
}

function saveSession() {
  if (session.expiresAt > Date.now() + sessionRenewalWindow) return;
  session.expiresAt = Date.now() + sessionLife;
  const value = JSON.stringify(session);
  try {
    sessionStorage.setItem(sessionKey, value);
  } catch {
    // Continue with the in-memory session.
  }
  try {
    for (let index = localStorage.length - 1; index >= 0; index--) {
      const key = localStorage.key(index);
      if (!key?.startsWith(roomSessionPrefix) && !key?.startsWith(roomClaimPrefix)) continue;
      if (!unexpired(readStoredRecord(localStorage, key))) localStorage.removeItem(key);
    }
    const active = roomStorageId(session);
    localStorage.setItem(roomSessionPrefix + active, value);
    localStorage.setItem(activeRoomKey, active);
  } catch {
    // The current tab can still keep the connection.
  }
}

function forgetSession(room) {
  const active = roomStorageId(room);
  try {
    const stored = readStoredRecord(sessionStorage, sessionKey);
    if (stored && roomStorageId(stored) === active) sessionStorage.removeItem(sessionKey);
  } catch {
    // Storage is optional.
  }
  try {
    localStorage.removeItem(roomSessionPrefix + active);
    if (localStorage.getItem(activeRoomKey) === active) localStorage.removeItem(activeRoomKey);
  } catch {
    // Storage is optional.
  }
}

function readInvitation(hash = location.hash) {
  const params = new URLSearchParams(hash.slice(1));
  const version = params.has("join2") ? 2 : 1;
  const value = params.get(version === 2 ? "join2" : "join");
  if (!value) return null;
  const [id, invite, extra] = value.split(".");
  return extra === undefined && safeRoomId.test(id) && typeof invite === "string" && safeId.test(invite)
    ? { id, invite, version } : null;
}

function roomFromHash() {
  const params = new URLSearchParams(location.hash.slice(1));
  if (params.has("join") || params.has("join2")) return null;
  const version = params.has("room2") ? 2 : 1;
  const id = params.get(version === 2 ? "room2" : "room");
  return typeof id === "string" && safeRoomId.test(id) ? { id, version } : null;
}

function clearInvitation(roomId = "") {
  if (invitation) {
    const key = roomClaimPrefix + roomStorageId(invitation);
    try {
      sessionStorage.removeItem(key);
    } catch {
      // This tab still clears its in-memory claim.
    }
    try {
      localStorage.removeItem(key);
    } catch {
      // The persisted claim expires on its own.
    }
  }
  invitationClaim = "";
  invitation = null;
  const hash = roomId ? (serverRoom() ? "#room2=" : "#room=") + roomId : "";
  if (location.hash !== hash) history.replaceState(null, "", location.pathname + location.search + hash);
}

function claimForRoom(room) {
  if (invitationClaim) return invitationClaim;
  const key = roomClaimPrefix + roomStorageId(room);
  try {
    const claim = sessionStorage.getItem(key);
    if (claim && safeClaimId.test(claim)) invitationClaim = claim;
  } catch {
    // A different tab can still recover the room's pending claim.
  }
  try {
    const stored = readStoredRecord(localStorage, key);
    if (!invitationClaim && unexpired(stored) && typeof stored.id === "string" && safeClaimId.test(stored.id)) {
      invitationClaim = stored.id;
    }
    if (!invitationClaim) invitationClaim = crypto.randomUUID();
    localStorage.setItem(key, JSON.stringify({ id: invitationClaim, expiresAt: Date.now() + claimLife }));
  } catch {
    // This tab can retry the request without persistent storage.
  }
  if (!invitationClaim) invitationClaim = crypto.randomUUID();
  try {
    sessionStorage.setItem(key, invitationClaim);
  } catch {
    // The same claim still applies to retries in this page.
  }
  return invitationClaim;
}

function showEntry() {
  document.documentElement.classList.remove("room-open");
  setBrowserFrameColor("#0a0d14", "#0a0d14");
  byId("entry").hidden = false;
  byId("room").hidden = true;
  byId("connection").hidden = true;
  byId("join").hidden = !invitation;
  const pasteInvite = !invitation && (navigator.standalone === true || matchMedia("(display-mode: standalone)").matches);
  const inviteForm = byId("standalone-invite");
  if (inviteForm) inviteForm.hidden = !pasteInvite;
  byId("join").disabled = joining;
  byId("join").textContent = joining ? "正在加入…" : "加入房间";
  byId("entry-message").textContent = entryError || (invitation
    ? "加入后，两台设备会同步播放。"
    : pasteInvite ? "粘贴房主分享的新邀请，即可在这里全屏收听。" : "用 iPhone 扫描房主分享的二维码，即可加入。");
}

function openRoom() {
  joined = true;
  document.documentElement.classList.add("room-open");
  setBrowserFrameColor("#142130", "#142130");
  byId("entry").hidden = true;
  byId("room").hidden = false;
  byId("connection").hidden = false;
  setPlayerLayout();
  renderStatus();
  refreshControls();
  schedulePoll(0);
}

async function api(id, action, options = {}) {
  const { method = "GET", body, token, query = "", controller = new AbortController(), live = false,
    version = session?.version, timeoutMs = 8000 } = options;
  const headers = { Accept: "application/json" };
  if (token) headers.Authorization = "Bearer " + token;
  if (body) headers["Content-Type"] = "application/json";
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const roomsPrefix = version === 2 ? "/together/v2/rooms/" : live ? "/listen-live/rooms/" : "/api/rooms/";
    const response = await fetch(roomsPrefix + encodeURIComponent(id) + "/" + action + query, {
      method,
      headers,
      body: body ? JSON.stringify(body) : undefined,
      cache: "no-store",
      credentials: "same-origin",
      redirect: "error",
      signal: controller.signal
    });
    if (!response.ok) {
      const error = new Error("Room request failed");
      error.status = response.status;
      if (version === 2 || (live && action.startsWith("queue"))) {
        const payload = await response.json().catch(() => null);
        if (typeof payload?.error === "string") error.userMessage = payload.error;
      }
      throw error;
    }
    return await response.json();
  } finally {
    clearTimeout(timer);
  }
}

async function joinRoom() {
  if (!invitation || joining) return;
  warmAudio();
  joining = true;
  entryError = "";
  showEntry();
  try {
    const { id, invite, version } = invitation;
    session = readSession(invitation);
    if (session) {
      openRoom();
      return;
    }
    const claimId = claimForRoom(invitation);
    const { guestToken } = await api(id, "join", { method: "POST", version, body: { invite, claimId } });
    if (typeof guestToken !== "string" || !safeId.test(guestToken)) throw new Error("Guest identity missing");
    session = { id, token: guestToken, version };
    saveSession();
    clearInvitation(id);
    openRoom();
  } catch (error) {
    if (error.status === 409) {
      session = readSession(invitation);
      if (session) {
        openRoom();
        return;
      }
    }
    if ([400, 401, 403, 404, 409, 410].includes(error.status)) {
      clearInvitation();
      entryError = error.status === 410
        ? "房间已结束。请房主重新分享二维码。"
        : "邀请已使用或失效。请房主重新分享二维码。";
    } else {
      entryError = "暂时无法加入。请检查网络后重试。";
    }
  } finally {
    joining = false;
    if (!joined) showEntry();
  }
}

function closeRoom(status) {
  cancelShelfFlight(true);
  closeRoomBrowse();
  pendingRoomQueue = null;
  dismissImmersive(false);
  byId("room-details").close();
  roomVisualRequest?.abort();
  roomVisual = null;
  requestedVisualRev = null;
  visualRetryAt = 0;
  closeRecordShelf(false);
  joined = false;
  online = false;
  hostStale = false;
  failures = 0;
  pollAgain = false;
  forgetSession(session);
  session = null;
  snapshot = null;
  control = null;
  queuedTransport = null;
  scrubValue = null;
  scrubGesture = null;
  scrubCancelled = false;
  search = null;
  clearTimeout(pollTimer);
  liveSessionController?.abort();
  liveSessionController = null;
  nextLiveSessionAt = 0;
  livePlaylist = "";
  liveUnavailableSince = 0;
  liveFailed = false;
  visualRevision = null;
  window.listenQueueEnabled = null;
  audioInterrupted = false;
  localPaused = false;
  stopAudio();
  updateMediaSession();
  if (status === 404 || status === 410 || !invitation) clearInvitation();
  entryError = status === 404 || status === 410
    ? "房间已结束。请房主重新分享二维码。"
    : "加入身份已失效。请房主重新分享二维码。";
  showEntry();
}

function schedulePoll(delay) {
  if (!joined) return;
  clearTimeout(pollTimer);
  if (pollController) {
    if (delay === 0) pollAgain = true;
    return;
  }
  pollTimer = setTimeout(poll, delay);
}

function resyncRoom() {
  schedulePoll(0);
  pollController?.abort();
  if (joined && snapshot && !serverRoom()) {
    nextLiveSessionAt = 0;
    refreshLiveSession();
  }
}

async function refreshLiveSession() {
  const started = Date.now();
  if (!joined || serverRoom() || liveSessionController || started < nextLiveSessionAt) return;
  const room = session;
  const controller = new AbortController();
  liveSessionController = controller;
  nextLiveSessionAt = started + liveSessionInterval;
  try {
    const result = await api(room.id, "session", { method: "POST", token: room.token, controller, live: true });
    if (!joined || session !== room) return;
    if (typeof result.queueEnabled === "boolean" && window.listenQueueEnabled !== result.queueEnabled) {
      window.listenQueueEnabled = result.queueEnabled;
      refreshControls();
    }
    if (Number.isFinite(result.visualRev) && visualRevision !== result.visualRev) {
      visualRevision = result.visualRev;
      window.dispatchEvent(new CustomEvent("listen-visual-revision", { detail: visualRevision }));
    }
    const playlist = supportsLiveAudio && result.ready === true ? trustedLivePlaylist(room.id, result.playlist) : "";
    if (playlist) {
      if (playlist !== livePlaylist || liveUnavailableSince) {
        if (mediaLive && liveFailed && mediaError && audioWanted && !audioInterrupted && !systemAudioInterrupted()) reloadAudio();
        liveFailed = false;
      }
      livePlaylist = playlist;
      liveUnavailableSince = 0;
    } else if (!liveUnavailableSince) {
      liveUnavailableSince = Date.now();
    }
  } catch {
    if (!joined || session !== room) return;
    if (!liveUnavailableSince) liveUnavailableSince = Date.now();
    if (window.listenQueueEnabled !== null) {
      window.listenQueueEnabled = null;
      refreshControls();
    }
  } finally {
    if (liveSessionController === controller) liveSessionController = null;
  }
  if (joined && session === room && snapshot && online) reconcileAudio();
}

async function poll() {
  if (!joined || pollController) return;
  const controller = new AbortController();
  pollController = controller;
  const started = performance.now();
  try {
    if (snapshot) refreshLiveSession();
    const v2 = serverRoom();
    const rev = v2 ? snapshot?.revision : snapshot?.catalogRev;
    const query = rev == null ? "" : "?known=" + encodeURIComponent(rev);
    const result = await api(session.id, "state", { token: session.token, query, controller });
    if (!joined) return;
    if (v2 && (result.mode !== "server" || !Number.isSafeInteger(result.revision))) throw new Error("Room state missing");
    const previous = snapshot;
    const projectedPosition = online && !hostStale && performance.now() - receivedAt < pollInterval * 4
      ? roomPosition() : null;
    const projectedMedia = v2 && projectedPosition !== null ? (supportsLiveAudio ? roomMediaPosition() : projectedPosition) : null;
    saveSession();
    if (invitation || !location.hash) clearInvitation(session.id);
    receivedAt = performance.now();
    online = true;
    failures = 0;
    if (snapshot) {
      // A changed catalog version includes all heavy fields, even if only one changed.
      for (const field of ["track", "queue", "lyrics", "searchResults"]) {
        if (field in result && JSON.stringify(snapshot[field]) === JSON.stringify(result[field])) {
          result[field] = snapshot[field];
        }
      }
    }
    snapshot = { ...snapshot, ...result };
    const age = Number(snapshot.serverTime) - Number(snapshot.updatedAt);
    hostStale = !v2 && Number(snapshot.updatedAt) > 0 && age >= hostStaleAfter;
    clockPosition = positiveNumber(snapshot.positionMs);
    const adjustedTravel = roomClockRunning() ? Math.min(receivedAt - started, pollInterval) / 2 : 0;
    clockPosition += adjustedTravel;
    if (v2) {
      mediaClockPosition = positiveNumber(snapshot.mediaAbsolutePositionMs ?? snapshot.mediaPositionMs) + adjustedTravel;
      const alignedPosition = supportsLiveAudio ? mediaClockPosition : clockPosition;
      if (snapshot.status === "ready" && (projectedMedia === null || previous?.status !== "ready" ||
          previous?.mediaEpoch !== snapshot.mediaEpoch || previous?.playing !== snapshot.playing ||
          (previous?.revision !== snapshot.revision && Math.abs(projectedMedia - alignedPosition) >= 700))) {
        requestFilePosition();
      }
    } else if (projectedPosition !== null && previous?.track?.id && previous.track.id === snapshot.track?.id &&
        !hostStale && previous.playing === snapshot.playing && snapshot.updatedAt > previous.updatedAt &&
        Math.abs(projectedPosition - clockPosition) >= 3200) requestFilePosition();
    confirmCommands();
    if (!document.hidden) renderRoom();
    reconcileAudio();
    refreshLiveSession();
  } catch (error) {
    if (!joined) return;
    if (error.name === "AbortError" && pollAgain) return;
    if ([401, 403, 404, 410].includes(error.status)) {
      closeRoom(error.status);
      return;
    }
    failures++;
    if (!snapshot || failures >= 2) markDisconnected();
  } finally {
    pollController = null;
    if (joined) {
      const delay = pollAgain ? 0 : online ? pollInterval : Math.min(5000, pollInterval * (failures + 1));
      pollAgain = false;
      schedulePoll(delay);
    }
  }
}

function markDisconnected() {
  cancelShelfFlight(true);
  if (online) {
    clockPosition = roomPosition();
    if (serverRoom()) mediaClockPosition = roomMediaPosition();
    receivedAt = performance.now();
  }
  online = false;
  if (serverRoom()) {
    pauseAudio();
    updateMediaSession();
  }
  confirmCommands();
  renderStatus();
  refreshControls();
}

function positiveNumber(number) {
  return Number.isFinite(number) ? Math.max(0, number) : 0;
}

function roomPosition() {
  const duration = positiveNumber(snapshot?.durationMs);
  const position = clockPosition + roomClockElapsed();
  return duration ? Math.min(duration, position) : position;
}

function roomClockRunning() {
  return online && !hostStale && snapshot?.playing && (!serverRoom() || snapshot.status === "ready");
}

function roomWantsPlayback() {
  return Boolean(serverRoom() ? snapshot?.playRequested ?? snapshot?.playing : snapshot?.playing);
}

function roomClockElapsed() {
  return roomClockRunning() ? performance.now() - receivedAt : 0;
}

function roomMediaPosition() {
  return mediaClockPosition + roomClockElapsed();
}

function renderStatus() {
  let indicator = "连接中";
  let tone = "idle";
  let message = "";
  if (!online && (snapshot || failures > 0 || navigator.onLine === false)) {
    indicator = "重连中";
    tone = "warn";
    message = "房间连接中断，正在重连。";
  } else if (hostStale) {
    indicator = "等待房主";
    tone = "warn";
    message = "房主暂未同步，等待恢复。";
  } else if (online) {
    indicator = "房间已连接";
    tone = "live";
    if (serverRoom() && snapshot?.status === "buffering") message = snapshot.mediaError || "正在准备房间音频…";
    else if (snapshot?.playing && localPaused) message = "本机已暂停收听。";
    else if (snapshot?.playing && systemAudioInterrupted()) message = "声音被系统打断，结束后可继续。";
    else if (snapshot?.playing && mediaError) message = mediaError;
    else if (snapshot?.playing && audioInterrupted) {
      message = audioPermission ? "声音已暂停，点按继续。" : "点按「播放声音」开始收听。";
    } else if (snapshot?.track && !snapshot.mediaPath && !mediaLive) {
      message = snapshot.playing && !serverRoom() ? "等待房主共享这首歌的音源。" : "这首歌暂时没有可同步的音源。";
    } else if (mediaLoading && audioWanted) {
      message = "正在缓冲音频…";
    } else {
      const delay = observedLiveDelay();
      if (delay !== null && delay >= .75) indicator += " · 距直播边缘约 " + Math.round(delay) + " 秒";
    }
  }
  if (byId("connection-text").textContent !== indicator) byId("connection-text").textContent = indicator;
  byId("connection").dataset.tone = tone;
  byId("room-notice").hidden = !message;
  if (byId("notice-text").textContent !== message) byId("notice-text").textContent = message;
  byId("retry-connect").hidden = online || !message;
  byId("retry-audio").hidden = !(roomClockRunning() && mediaSource &&
    !systemAudioInterrupted() && (mediaError || audioInterrupted || localPaused));
  byId("retry-audio").textContent = localPaused ? "继续听" : mediaError ? "重试听音" : "播放声音";
}

function commandAllowed() {
  return joined && online && !hostStale && Boolean(snapshot);
}

const commandNames = { select: "选歌", play: "播放", pause: "暂停", seek: "跳转", previous: "上一首", next: "下一首" };

async function postServerCommand(room, command) {
  const body = { ...command, requestId: crypto.randomUUID() };
  const options = { method: "POST", token: room.token, version: 2, timeoutMs: 5000, body };
  try {
    return await api(room.id, "commands", options);
  } catch (error) {
    if (!joined || session !== room || (error.status && error.status < 500)) throw error;
    // The first response can be lost after the server committed this command.
    return api(room.id, "commands", options);
  }
}

async function sendControl(command) {
  if (control) {
    if (serverRoom() && (command.type === "play" || command.type === "pause")) queuedTransport = command.type;
    return;
  }
  if (!commandAllowed()) return;
  if (serverRoom() && (command.type === "play" || command.type === "pause")) queuedTransport = null;
  control = { ...command, trackId: snapshot.track?.id, started: performance.now() };
  const attempt = control;
  commandError = false;
  commandMessage = command.type === "select" ? "" : "正在同步" + commandNames[command.type] + "…";
  refreshControls();
  try {
    const v2 = serverRoom();
    const { seq, revision } = v2 ? await postServerCommand(session, command)
      : await api(session.id, "commands", { method: "POST", token: session.token, body: command });
    if (!joined || control !== attempt) return;
    if (!Number.isSafeInteger(v2 ? revision : seq)) throw new Error("Command confirmation missing");
    if (v2) attempt.revision = revision;
    else attempt.seq = seq;
    confirmCommands();
    schedulePoll(0);
  } catch (error) {
    if (!joined || control !== attempt) return;
    if (serverRoom() && command.type === "seek" && error.status === 409) {
      failControl(error.userMessage || "歌曲或播放状态已变化，请重试。");
      resyncRoom();
      return;
    }
    if (serverRoom() && error.userMessage) failControl(error.userMessage);
    else if (error.status === 429) failControl(serverRoom() ? "房间还有操作正在处理，请稍后重试。" : "房主还有操作正在处理，请稍后重试。");
    else if (error.status === 400 || error.status === 409) failControl("歌曲或播放状态已变化，请重试。");
    else failControl("发送失败，请检查房间连接后重试。");
    schedulePoll(0);
  }
}

function confirmCommands() {
  const now = performance.now();
  const v2 = serverRoom();
  if (control && (v2 ? control.revision != null && snapshot?.revision >= control.revision
      : control.seq != null && snapshot?.ack >= control.seq)) {
    const confirmed = v2 || ((control.type !== "select" || snapshot.track?.id === control.id)
      && (control.type !== "play" || snapshot.playing)
      && (control.type !== "pause" || !snapshot.playing)
      && (control.type !== "seek" || (snapshot.track?.id === control.trackId
        && Math.abs(snapshot.positionMs - control.positionMs) < 3000)));
    if (confirmed) {
      if (control.type === "seek") {
        clearLyricSelection();
        requestFilePosition();
      }
      control = null;
      commandMessage = "";
      refreshControls();
    }
  }
  if (control && now - control.started > commandTimeout) {
    failControl(v2 ? "房间暂未同步操作，请稍后重试。"
      : snapshot?.ack >= control.seq ? "房主未完成操作，请重试。" : "房主暂未响应，请稍后重试。");
  }
  if (search && search.seq != null && snapshot?.searchSeq === search.seq) {
    search = null;
    searchMessage = snapshot.searchResults?.length ? "" : "没有找到相关歌曲，换个关键词试试";
    renderedSearch = null;
    renderSearch();
    refreshControls();
  } else if (search && now - search.started > searchTimeout) {
    search = null;
    searchMessage = "房主暂未返回搜索结果，请重试。";
    refreshControls();
  }
  if (v2 && queuedTransport && !control && commandAllowed()) {
    const type = queuedTransport;
    queuedTransport = null;
    sendControl({ type });
  }
}

function failControl(message) {
  clearShelfPreview();
  if (control?.type === "seek") clearLyricSelection();
  control = null;
  commandError = true;
  commandMessage = message;
  refreshControls();
}

async function sendSearch(query) {
  if (!query || !commandAllowed() || search) return;
  search = { started: performance.now() };
  const attempt = search;
  searchMessage = "正在搜索…";
  refreshControls();
  try {
    if (serverRoom()) {
      const { tracks } = await api(session.id, "search", { token: session.token, query: "?q=" + encodeURIComponent(query) });
      if (!joined || search !== attempt) return;
      if (!Array.isArray(tracks)) throw new Error("Search results missing");
      snapshot = { ...snapshot, searchResults: tracks };
      search = null;
      searchMessage = tracks.length ? "" : "没有找到相关歌曲，换个关键词试试";
      renderSearch();
      refreshControls();
      return;
    }
    const { seq } = await api(session.id, "commands", {
      method: "POST", token: session.token, body: { type: "search", query }
    });
    if (!joined || search !== attempt) return;
    if (!Number.isSafeInteger(seq)) throw new Error("Search sequence missing");
    attempt.seq = seq;
    confirmCommands();
    schedulePoll(0);
  } catch (error) {
    if (!joined || search !== attempt) return;
    search = null;
    searchMessage = error.userMessage || "搜索发送失败，请重试。";
    refreshControls();
    schedulePoll(0);
  }
}

function tracksInQueue() {
  return snapshot?.queue || [];
}

function selectTrack(id) {
  if (!id || !commandAllowed() || control) return;
  if (id === snapshot?.track?.id) {
    if (!roomWantsPlayback()) requestRoomPlay();
    return;
  }
  sendControl({ type: "select", id });
}

function navigateRoomTrack(direction) {
  if (!commandAllowed() || control) return;
  const queue = tracksInQueue();
  const index = queue.findIndex((item) => item.id === snapshot?.track?.id);
  const track = queue[index + direction];
  if (index < 0) return;
  if (serverRoom()) {
    if (direction < 0 || track) sendControl({ type: direction < 0 ? "previous" : "next" });
  } else if (track) selectTrack(track.id);
}

function seekContext() {
  return serverRoom() && snapshot?.track?.id && typeof snapshot.mediaEpoch === "string"
    ? { expectedTrackId: snapshot.track.id, expectedEpoch: snapshot.mediaEpoch } : null;
}

function currentSeekContext(expected) {
  return expected && expected.expectedTrackId === snapshot?.track?.id && expected.expectedEpoch === snapshot.mediaEpoch;
}

function seek(positionMs, expected = seekContext()) {
  if (!commandAllowed() || control) return;
  if (serverRoom() && !currentSeekContext(expected)) {
    if (expected) {
      failControl("歌曲或播放状态已变化，请重试。");
      resyncRoom();
    }
    return;
  }
  const requested = positiveNumber(positionMs);
  const rounded = Math.round(Math.min(positiveNumber(snapshot.durationMs) || requested, requested));
  sendControl({ type: "seek", positionMs: rounded, ...(serverRoom() ? expected : {}) });
}

function coverAddress(source) {
  if (!source) return "";
  try {
    const url = new URL(source);
    if (url.username || url.password) return "";
    if (url.protocol === "http:" && /(?:^|\.)(?:music\.126\.net|music\.163\.com|gtimg\.(?:cn|com)|kgimg\.com|kuwo\.cn)$/i.test(url.hostname)) {
      url.protocol = "https:";
    }
    return url.protocol === "https:" ? url.href : "";
  } catch {
    return "";
  }
}

function visualForTrack() {
  return roomVisual?.trackId === snapshot?.track?.id ? roomVisual : null;
}

async function refreshRoomVisual(revision) {
  if (!joined || !session || serverRoom() || !Number.isSafeInteger(revision) || revision <= 0 ||
      roomVisual?.revision === revision || roomVisualRequest ||
      (requestedVisualRev === revision && performance.now() < visualRetryAt)) return;
  const credentials = session;
  const controller = new AbortController();
  roomVisualRequest = controller;
  requestedVisualRev = revision;
  visualRetryAt = performance.now() + 5000;
  const timeout = setTimeout(() => controller.abort(), 5000);
  try {
    const query = roomVisual ? "?known=" + encodeURIComponent(roomVisual.revision) : "";
    const response = await fetch("/listen-live/rooms/" + encodeURIComponent(credentials.id) + "/visual" + query, {
      credentials: "same-origin",
      cache: "no-store",
      redirect: "error",
      headers: { Accept: "application/json", Authorization: "Bearer " + credentials.token },
      signal: controller.signal
    });
    if (!response.ok || !joined || session !== credentials) return;
    const detail = await response.json();
    if (controller.signal.aborted || session !== credentials || detail.unchanged ||
        !Number.isSafeInteger(detail.revision) || typeof detail.trackId !== "string") return;
    if ("lyrics" in detail && (!Array.isArray(detail.lyrics) ||
        !detail.lyrics.every((line) => typeof line?.text === "string" && Number.isFinite(line.ms)))) {
      delete detail.lyrics;
    }
    detail.lyrics?.sort((left, right) => left.ms - right.ms);
    roomVisual = detail;
    if (visualForTrack() && !document.hidden) renderRoom();
  } catch {
    // One-line lyrics and the live cover are available from the original room service.
  } finally {
    clearTimeout(timeout);
    if (roomVisualRequest === controller) roomVisualRequest = null;
  }
}

function coverColor(value) {
  return typeof value === "string" && /^#[\da-f]{6}$/i.test(value) ? value : "";
}

function coverLuminance(color) {
  const channel = (offset) => {
    const value = Number.parseInt(color.slice(offset, offset + 2), 16) / 255;
    return value < .04045 ? value / 12.92 : ((value + .055) / 1.055) ** 2.4;
  };
  return .2126 * channel(1) + .7152 * channel(3) + .0722 * channel(5);
}

function setBrowserFrameColor(top, bottom) {
  const theme = document.querySelector('meta[name="theme-color"]');
  const root = document.documentElement;
  if (theme.content !== top) theme.content = top;
  if (root.style.getPropertyValue("--room-bottom") !== bottom) root.style.setProperty("--room-bottom", bottom);
}

function refreshRoomPalette() {
  const colors = visualForTrack()?.colors || null;
  const room = byId("room");
  const wash = byId("room-wash");
  const color = (name) => coverColor(colors?.[name]);
  const portrait = color("bottomSurface") || color("ambient") || color("seam") || color("bottom");
  const landscape = color("rightSurface") || color("ambient") || color("right") || color("seam") || portrait;
  const surface = widePlayer.matches ? landscape : portrait;
  setBrowserFrameColor(color("top") || surface || "#142130", surface || "#142130");
  room.dataset.light = String(Boolean(surface && coverLuminance(surface) >= Math.sqrt(.0525) - .05));
  if (drawnPalette === colors) return;
  drawnPalette = colors;
  const previous = wash.querySelector(".cover-palette:last-of-type");
  for (const layer of wash.querySelectorAll(".cover-palette")) {
    if (layer !== previous) layer.remove();
  }
  if (!portrait && !landscape) {
    if (previous) {
      if (reduceMotion.matches) previous.remove();
      else previous.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 1100, easing: "cubic-bezier(.32,.72,0,1)", fill: "forwards" })
        .addEventListener("finish", () => previous.remove(), { once: true });
    }
    room.style.removeProperty("--lyric-accent");
    return;
  }
  const middle = color("bottomMiddle") || color("seam") || color("bottom") || portrait || landscape;
  const right = color("rightMiddle") || color("right") || landscape;
  const palette = document.createElement("div");
  palette.className = "cover-palette";
  for (const [key, value] of Object.entries({
    "portrait-surface": portrait || landscape,
    "portrait-start": color("bottomLeft") || middle,
    "portrait-middle": middle,
    "portrait-end": color("bottomRight") || middle,
    "landscape-surface": landscape || portrait,
    "landscape-start": color("rightUpper") || right || portrait,
    "landscape-middle": right || portrait,
    "landscape-end": color("rightLower") || right || portrait
  })) palette.style.setProperty("--" + key, value);
  wash.append(palette);
  if (reduceMotion.matches) previous?.remove();
  else palette.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 1100, easing: "cubic-bezier(.32,.72,0,1)" })
    .addEventListener("finish", () => previous?.remove(), { once: true });
  const accent = color("accent");
  if (accent) room.style.setProperty("--lyric-accent", accent);
  else room.style.removeProperty("--lyric-accent");
}

function makeCover(element, source, label) {
  if (label) element.setAttribute("aria-label", label);
  const address = coverAddress(source);
  if (element.dataset.cover === address) return;
  element.dataset.cover = address;
  const hero = element.id === "cover";
  const wash = hero ? byId("room-wash") : null;
  if (!address) {
    element.replaceChildren();
    wash?.querySelectorAll(".cover-ambient").forEach((image) => image.remove());
    return;
  }
  const image = new Image();
  image.alt = "";
  image.decoding = "async";
  if (!hero) image.loading = "lazy";
  image.referrerPolicy = "no-referrer";
  image.draggable = false;
  image.addEventListener("error", () => {
    if (element.dataset.cover !== address) return;
    if (hero && shelfPreview?.source === address) clearShelfPreview();
    element.replaceChildren();
    wash?.querySelectorAll(".cover-ambient").forEach((image) => image.remove());
  }, { once: true });
  if (hero) {
    image.addEventListener("load", () => {
      if (element.dataset.cover !== address) return;
      if (shelfPreview?.source === address) clearShelfPreview();
      const previous = element.lastElementChild;
      element.replaceChildren(...(previous ? [previous] : []), image);
      const removePrevious = () => previous?.remove();
      if (reduceMotion.matches) removePrevious();
      else {
        image.classList.add("entering");
        image.addEventListener("animationend", removePrevious, { once: true });
      }
      if (wash) {
        const oldAmbient = wash.querySelector(".cover-ambient:last-of-type");
        for (const layer of wash.querySelectorAll(".cover-ambient")) {
          if (layer !== oldAmbient) layer.remove();
        }
        const ambient = image.cloneNode();
        ambient.className = "cover-ambient";
        wash.insertBefore(ambient, wash.querySelector(".cover-palette"));
        if (reduceMotion.matches) oldAmbient?.remove();
        else ambient.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 1100, easing: "cubic-bezier(.32,.72,0,1)" })
          .addEventListener("finish", () => oldAmbient?.remove(), { once: true });
      }
    }, { once: true });
  } else {
    element.replaceChildren(image);
  }
  image.src = address;
}

function makeSongList(list, tracks, showActions = false) {
  list.replaceChildren(...tracks.map((track) => {
    const item = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.dataset.track = track.id;
    const cover = document.createElement("span");
    cover.className = "cover";
    cover.setAttribute("aria-hidden", "true");
    makeCover(cover, track.cover);
    const copy = document.createElement("span");
    copy.className = "song-copy";
    const title = document.createElement("strong");
    title.textContent = track.title || "未命名歌曲";
    const artist = document.createElement("span");
    artist.textContent = track.artist || "";
    copy.append(title, artist);
    button.append(cover, copy);
    item.append(button);
    if (showActions) {
      const more = document.createElement("button");
      more.type = "button";
      more.className = "room-browse-icon room-song-more";
      more.dataset.songMore = track.id;
      more.setAttribute("aria-haspopup", "dialog");
      more.setAttribute("aria-label", (track.title || "未命名歌曲") + "的歌曲操作");
      const icon = document.createElement("span");
      icon.className = "room-list-more-icon";
      icon.setAttribute("aria-hidden", "true");
      more.append(icon);
      item.append(more);
    }
    return item;
  }));
}

function renderRoom() {
  const track = snapshot.track;
  const id = track?.id || "";
  const previousTrackId = renderedId;
  const changed = previousTrackId !== id;
  if (hostStale) cancelShelfFlight(true);
  else if (shelfFlight && shelfFlight.id !== id && shelfFlight.previousId !== id) cancelShelfFlight();
  if (changed && shelfPreview && (id !== shelfPreview.id || coverAddress(track?.cover) !== shelfPreview.source
      || byId("cover").dataset.cover === shelfPreview.source)) clearShelfPreview();
  if (changed) {
    renderedId = id;
    scrubValue = null;
    lyricHoldUntil = 0;
  }
  if (scrubGesture && !currentSeekContext(scrubGesture.expected)) scrubValue = null;
  const trackDetailsChanged = renderedTrack !== track;
  if (trackDetailsChanged) {
    renderedTrack = track;
    makeCover(byId("cover"), track?.cover);
  }
  const title = track ? track.title || "未命名歌曲" : "等待房主选歌";
  const artist = track?.artist || "";
  const album = visualForTrack()?.album || track?.album || "";
  for (const prefix of ["", "lyric-"]) {
    const heading = byId(prefix + "track-title");
    if (heading.textContent !== title) heading.textContent = title;
    const subtitle = byId(prefix + "track-artist");
    const text = prefix ? artist : [artist, album].filter(Boolean).join(" · ");
    if (subtitle.textContent !== text) subtitle.textContent = text;
    subtitle.hidden = !text;
  }
  refreshRoomPalette();
  refreshRoomVisual(visualRevision);
  const queue = tracksInQueue();
  if (trackDetailsChanged || renderedQueue !== snapshot.queue) renderQueueList(track, queue);
  if (renderedQueue !== snapshot.queue) {
    const previousQueue = renderedQueue || [];
    const focus = previousQueue[shelfIndex]?.id;
    const expanded = previousQueue[shelfExpanded]?.id;
    renderedQueue = snapshot.queue;
    const indicesStable = queue.length >= previousQueue.length && previousQueue.every((item, index) => item.id === queue[index].id);
    if (!indicesStable) {
      const old = queue.findIndex((item) => item.id === focus);
      const active = queue.findIndex((item) => item.id === id);
      stopShelfMotion();
      shelfDrag = null;
      shelfIndex = Math.max(0, old >= 0 ? old : active);
      shelfPosition = shelfIndex;
      shelfExpanded = expanded && queue[shelfIndex]?.id === expanded ? shelfIndex : -1;
      shelfOpening = shelfExpanded < 0 ? 0 : 1;
    }
    for (const [index, card] of shelfCards) {
      const before = previousQueue[index];
      const after = queue[index];
      if (!indicesStable || before?.cover !== after?.cover || before?.title !== after?.title || before?.artist !== after?.artist) {
        card.remove();
        shelfCards.delete(index);
      }
    }
    shelfWindowCenter = -1;
    if (recordShelfOpen()) renderShelf();
  }
  if (changed && recordShelfOpen() && !shelfDrag && !shelfFrame &&
      shelfExpanded < 0 && queue[shelfIndex]?.id === previousTrackId) {
    const active = queue.findIndex((item) => item.id === id);
    if (active >= 0) moveShelf(active);
  }
  const lines = visualForTrack()?.lyrics ?? snapshot.lyrics;
  if (renderedLyrics !== lines || changed) renderLyrics(lines);
  if (changed && previousTrackId && immersiveLyrics && !shelfFlight && !reduceMotion.matches) {
    byId("lyrics").animate([{ opacity: 0 }, { opacity: 1 }], { duration: 360, easing: "ease" });
  }
  byId("lyric-empty").textContent = track
    ? (snapshot.mediaPath ? "这首歌暂无同步歌词。" : "等待房主同步歌词。")
    : "等待房主选歌。";
  renderSearch();
  renderStatus();
  refreshControls();
  updatePosition();
}

function refreshControls() {
  const ready = commandAllowed();
  const playbackReady = ready && !control;
  const track = snapshot?.track;
  const queue = tracksInQueue();
  const current = queue.findIndex((item) => item.id === track?.id);
  const playing = Boolean(track && roomWantsPlayback());
  for (const id of ["toggle", "lyric-toggle"]) {
    byId(id).dataset.action = playing ? "pause" : "play";
    byId(id).setAttribute("aria-label", playing ? "暂停" : "播放");
    byId(id).disabled = !(playbackReady && track);
  }
  byId("previous").disabled = !playbackReady || current < (serverRoom() ? 0 : 1);
  byId("next").disabled = !playbackReady || current < 0 || current >= queue.length - 1;
  byId("lyric-next").disabled = byId("next").disabled;
  byId("open-lyrics").disabled = !renderedLyrics?.length;
  byId("cover").disabled = widePlayer.matches || (!immersiveLyrics && !renderedLyrics?.length);
  byId("progress").disabled = !playbackReady || !track || !positiveNumber(snapshot.durationMs);
  byId("command-status").hidden = !commandMessage;
  byId("command-status").dataset.error = String(commandError);
  if (byId("command-status").textContent !== commandMessage) byId("command-status").textContent = commandMessage;
  refreshRoomQueueControls(ready, playbackReady, track, playing);
  for (const row of lyricRows) row.disabled = !playbackReady;
  refreshShelfPlayback();
  const shelfStatus = byId("shelf-command-status");
  shelfStatus.hidden = !commandMessage;
  shelfStatus.dataset.error = String(commandError);
  if (shelfStatus.textContent !== commandMessage) shelfStatus.textContent = commandMessage;
  byId("search-submit").disabled = !ready || Boolean(search);
  renderSearchStatus();
}

function renderSearch() {
  const tracks = snapshot?.searchResults || [];
  if (renderedSearch === tracks) return;
  // A queue or lyric update also returns the catalogue. Keep an unchanged result
  // row mounted between touch-down and the browser's click event.
  const previous = renderedSearch;
  renderedSearch = tracks;
  const unchanged = previous?.length === tracks.length && tracks.every((item, index) => {
    const old = previous[index];
    return old.id === item.id && old.title === item.title && old.artist === item.artist && old.cover === item.cover;
  });
  if (!unchanged) makeSongList(byId("search-list"), tracks, true);
  renderSearchStatus();
}

function renderSearchStatus() {
  const hasResults = !search && Boolean(renderedSearch?.length);
  const hint = searchMessage;
  byId("search-results-heading").hidden = !hasResults;
  byId("search-status").dataset.illustrated = String(searchMessage === "没有找到相关歌曲，换个关键词试试");
  byId("search-status").hidden = !hint;
  if (byId("search-status").textContent !== hint) byId("search-status").textContent = hint;
  byId("search-list").hidden = Boolean(search);
}

function renderQueueList(track, queue) {
  const current = queue.findIndex((item) => item.id === track?.id);
  const v2 = serverRoom();
  const visibleQueue = v2 ? queue : queue.slice(current + 1);
  byId("queue-order-heading").textContent = v2 ? "房间队列" : "接下来";
  byId("queue-list").setAttribute("aria-label", v2 ? "房间队列" : "接下来播放");
  byId("queue-current").hidden = !track;
  byId("queue-current-empty").hidden = Boolean(track);
  if (track) {
    makeCover(byId("queue-current-cover"), track.cover);
    byId("queue-current-title").textContent = track.title || "未命名歌曲";
    byId("queue-current-artist").textContent = track.artist || "";
  }
  if (!v2 || queue !== renderedQueue) makeSongList(byId("queue-list"), visibleQueue, v2);
  byId("queue-empty").hidden = Boolean(visibleQueue.length);
  byId("queue-empty").dataset.illustrated = String(!track && !queue.length);
}

function setQueueFeedback(id, text = "", error = false) {
  const feedback = byId(id);
  feedback.hidden = !text;
  feedback.dataset.error = String(error);
  if (feedback.textContent !== text) feedback.textContent = text;
}

function refreshRoomQueueControls(ready, playbackReady, track, playing) {
  const toggle = byId("queue-current-toggle");
  toggle.disabled = !(playbackReady && track);
  toggle.dataset.action = playing ? "pause" : "play";
  toggle.setAttribute("aria-label", playing ? "暂停" : "播放");
  setQueueFeedback("room-queue-control", commandMessage, commandError);
  for (const id of ["queue-list", "search-list"]) {
    const isSearch = id === "search-list";
    for (const button of byId(id).querySelectorAll("button[data-track]")) {
      const active = button.dataset.track === track?.id;
      button.setAttribute("aria-current", String(active));
      button.disabled = !playbackReady || (active && playing) || (isSearch && Boolean(search));
    }
  }
  const queue = tracksInQueue();
  const trackIndex = queue.findIndex((item) => item.id === roomSongTrack?.id);
  for (const button of byId("room-song-dialog").querySelectorAll("button[data-song-action]")) {
    const action = button.dataset.songAction;
    if (action === "moveUp" || action === "moveDown" || action === "remove") {
      button.hidden = !(serverRoom() && trackIndex >= 0);
      button.disabled = !ready || Boolean(pendingRoomQueue) ||
        (action === "moveUp" && trackIndex <= 0) || (action === "moveDown" && trackIndex >= queue.length - 1);
    } else if (action === "select") {
      button.disabled = !playbackReady || Boolean(pendingRoomQueue) || (roomSongTrack?.id === track?.id && playing);
    } else {
      button.disabled = !ready || Boolean(pendingRoomQueue);
    }
  }
  for (const id of ["room-song-close", "room-song-cancel"]) byId(id).disabled = Boolean(pendingRoomQueue);
}

function openRoomQueue(opener, page = "queue") {
  if (!joined) return;
  const dialog = byId("room-browse-dialog");
  roomSearchReturnsToQueue = dialog.open && page === "search" && !byId("queue").hidden;
  byId("queue").hidden = page !== "queue";
  byId("search").hidden = page !== "search";
  dialog.dataset.page = page;
  dialog.setAttribute("aria-labelledby", page + "-heading");
  dialog.querySelector(".room-browse-scroll").scrollTop = 0;
  if (!dialog.open) {
    roomBrowseOpener = opener;
    dialog.dataset.fromShelf = String(recordShelfOpen());
    setQueueFeedback("room-queue-status");
    dialog.showModal();
  }
  byId(page === "search" ? "query" : "queue-heading").focus({ preventScroll: true });
}

function closeRoomBrowse() {
  byId("room-song-dialog").close();
  byId("room-browse-dialog").close();
  roomBrowseOpener?.focus({ preventScroll: true });
  roomBrowseOpener = null;
  roomSearchReturnsToQueue = false;
  roomSongTrack = null;
}

function goBackFromRoomSearch() {
  if (roomSearchReturnsToQueue) openRoomQueue(roomBrowseOpener);
  else closeRoomBrowse();
}

function openRoomSongActions(id) {
  const found = (serverRoom() ? tracksInQueue().find((item) => item.id === id) : null)
    || renderedSearch?.find((item) => item.id === id);
  if (!found || !joined) return;
  roomSongTrack = found;
  makeCover(byId("room-song-cover"), found.cover);
  byId("room-song-title").textContent = found.title || "未命名歌曲";
  byId("room-song-artist").textContent = found.artist || "";
  setQueueFeedback("room-song-status");
  refreshControls();
  byId("room-song-dialog").showModal();
}

async function sendRoomQueueAction(type, id) {
  if (!commandAllowed() || pendingRoomQueue) return;
  const v2 = serverRoom();
  if (!v2 && window.listenQueueEnabled === false) {
    setQueueFeedback("room-song-status", "请房主更新 Pipo 后重新开房，再使用队列安排。", true);
    return;
  }
  const room = session;
  const attempt = {};
  pendingRoomQueue = attempt;
  setQueueFeedback("room-queue-status");
  setQueueFeedback("room-song-status", "正在更新播放队列…");
  refreshControls();
  try {
    if (v2) {
      const queue = tracksInQueue();
      const from = queue.findIndex((item) => item.id === id);
      const move = type === "moveUp" || type === "moveDown";
      const action = move ? "move" : type === "next" ? "playNext" : type;
      const before = move ? queue[from + (type === "moveUp" ? -1 : 2)] : null;
      if (move && (from < 0 || (type === "moveUp" && !before) || (type === "moveDown" && from === queue.length - 1))) {
        setQueueFeedback("room-song-status", "队列已变化，请重新选择。", true);
        return;
      }
      const body = { type: action, id };
      if (before) body.beforeId = before.id;
      const { revision } = await postServerCommand(room, body);
      if (session !== room || pendingRoomQueue !== attempt) return;
      if (!Number.isSafeInteger(revision)) throw new Error("Queue revision missing");
      const message = type === "next" ? "已设为下一首播放。" : type === "enqueue" ? "已加入播放队列。"
        : type === "remove" ? "已移出播放队列。" : "已调整播放顺序。";
      setQueueFeedback("room-queue-status", message);
      byId("room-song-dialog").close();
      schedulePoll(0);
      return;
    }
    const { seq } = await api(room.id, "queue", {
      method: "POST", token: room.token, live: true, body: { type, id, requestId: crypto.randomUUID() }
    });
    if (!Number.isSafeInteger(seq) || seq <= 0) throw new Error("Queue sequence missing");
    const deadline = performance.now() + 18000;
    while (pendingRoomQueue === attempt && performance.now() < deadline) {
      const result = await api(room.id, "queue/status", { token: room.token, live: true, query: "?seq=" + seq });
      if (pendingRoomQueue !== attempt) return;
      if (result.done) {
        if (result.ok) {
          setQueueFeedback("room-queue-status", result.message || (type === "next" ? "已设为下一首播放。" : "已加入播放队列。"));
          byId("room-song-dialog").close();
        } else {
          setQueueFeedback("room-song-status", result.message || "房主未能更新播放队列，请重试。", true);
        }
        schedulePoll(0);
        return;
      }
      await new Promise((resolve) => setTimeout(resolve, 650));
    }
    if (pendingRoomQueue === attempt) setQueueFeedback("room-song-status", "队列同步超时，请打开播放队列查看。", true);
  } catch (error) {
    if (pendingRoomQueue !== attempt) return;
    const message = error.userMessage || (!v2 && error.status === 426
      ? "请房主更新 Pipo 后重新开房，再使用队列安排。"
      : error.status === 429 ? "已有操作正在处理，请稍后重试。" : "暂时无法确认，请打开队列查看。");
    setQueueFeedback("room-song-status", message, true);
  } finally {
    if (pendingRoomQueue === attempt) {
      pendingRoomQueue = null;
      refreshControls();
    }
  }
}

function lyricTextNode(line, index) {
  const text = document.createElement("span");
  text.className = "lyric-text";
  const words = lyricWords[index];
  let offset = 0;
  for (const word of Array.isArray(line.words) ? line.words : []) {
    if (typeof word?.text !== "string" || !word.text || !Number.isFinite(word.ms) ||
        !Number.isFinite(word.endMs) || word.endMs <= word.ms) continue;
    const start = line.text.indexOf(word.text, offset);
    if (start < 0) continue;
    if (start > offset) text.append(line.text.slice(offset, start));
    offset = start + word.text.length;
    const ink = word.text.trim();
    if (!ink) {
      text.append(word.text);
      continue;
    }
    const inkFrom = word.text.indexOf(ink);
    if (inkFrom) text.append(word.text.slice(0, inkFrom));
    const part = document.createElement("span");
    part.className = "lyric-word";
    const units = word.endMs - word.ms >= 1000
      ? (lyricGraphemes ? Array.from(lyricGraphemes.segment(ink), (item) => item.segment) : Array.from(ink))
      : [];
    const slow = units.length > 0 && units.length <= 7;
    const glyphs = [];
    if (slow) {
      for (const unit of units) {
        const glyph = document.createElement("span");
        glyph.className = "lyric-glyph";
        glyph.textContent = unit;
        glyphs.push(glyph);
      }
      part.append(...glyphs);
    } else part.textContent = ink;
    text.append(part);
    text.append(word.text.slice(inkFrom + ink.length));
    words.push({ element: part, start: word.ms, end: word.endMs, glyphs, length: units.length || Array.from(ink).length });
  }
  if (offset < line.text.length) text.append(line.text.slice(offset));
  return text;
}

function renderLyrics(lines = []) {
  stopLyricScroll();
  clearLyricSelection();
  renderedLyrics = lines;
  lyricWords = lines.map(() => []);
  lyricRows = lines.map((line, index) => {
    const row = document.createElement("button");
    row.type = "button";
    row.className = "lyric-line";
    row.dataset.alignment = line.alignment === "end" ? "end" : "start";
    row.append(lyricTextNode(line, index));
    row.dataset.timed = String(Boolean(lyricWords[index].length));
    if (line.translation) {
      const translation = document.createElement("span");
      translation.className = "lyric-translation";
      translation.textContent = line.translation;
      row.append(translation);
    }
    row.addEventListener("click", () => {
      if (!commandAllowed() || control) return;
      clearLyricSelection();
      lyricPendingRow = row;
      row.dataset.pending = "true";
      lyricHoldUntil = performance.now() + commandTimeout;
      stopLyricScroll();
      seek(line.ms);
    });
    return row;
  });
  // Cue times move the viewport ahead of the vocals. The sweep itself only reads media time.
  lyricStarts = lines.map((line) => line.ms);
  lyricEnds = lines.map((line, i) => lyricWords[i].length
    ? Math.max(...lyricWords[i].map((word) => word.end)) : line.ms);
  lyricCues = [];
  lyricInterludes = new Map();
  activeLyricInterlude = null;
  const lyricContent = [];
  lines.forEach((_, i) => {
    const start = lyricStarts[i];
    const previousEnd = i === 0 ? 0 : lyricWords[i - 1].length ? lyricEnds[i - 1] : null;
    const gap = previousEnd === null ? 0 : start - previousEnd;
    const lead = !lyricWords[i].length ? 250 : previousEnd === null ? 500
      : 480 + Math.round((Math.min(750, Math.max(200, gap)) - 200) * 270 / 550);
    const spacing = i ? Math.max(0, Math.min(180, start - lyricStarts[i - 1])) : 0;
    if (gap >= 9000) {
      const element = document.createElement("div");
      element.className = "lyric-intro";
      element.setAttribute("role", "img");
      element.setAttribute("aria-label", i ? "间奏" : "前奏");
      element.append(document.createElement("i"), document.createElement("i"), document.createElement("i"));
      lyricInterludes.set(i, { element, start: previousEnd, end: start });
      lyricContent.push(element);
    }
    lyricCues.push(Math.max(i ? lyricCues[i - 1] + spacing : 0, start - (gap >= 9000 ? 250 : lead)));
    lyricContent.push(lyricRows[i]);
  });
  lyricBands = new WeakMap();
  lyricFocus = -1;
  lyricSinging = -1;
  lyricScrollTarget = -2;
  const viewport = byId("lyric-lines");
  viewport.replaceChildren(...lyricContent);
  viewport.scrollTop = 0;
  viewport.hidden = !lines.length;
  byId("lyric-empty").hidden = Boolean(lines.length);
  const hasTranslation = lines.some((line) => line.translation);
  for (const button of document.querySelectorAll("[data-lyric-translation]")) {
    button.hidden = !hasTranslation;
  }
}

function clearLyricSelection() {
  if (lyricPendingRow) delete lyricPendingRow.dataset.pending;
  lyricPendingRow = null;
  lyricHoldUntil = 0;
}

function formatTime(ms) {
  const seconds = Math.floor(ms / 1000);
  return Math.floor(seconds / 60) + ":" + String(seconds % 60).padStart(2, "0");
}

function lyricProgress(value) {
  return Math.min(1, Math.max(0, value));
}

function latestLyricAt(times, position) {
  let first = 0;
  let last = times.length;
  while (first < last) {
    const middle = (first + last) >> 1;
    if (times[middle] <= position) first = middle + 1;
    else last = middle;
  }
  return first - 1;
}

function bandFront(event, position) {
  return event.from + (event.to - event.from) * lyricProgress((position - event.start) / (event.end - event.start));
}

function lyricSweepPlan(index) {
  const row = lyricRows[index];
  const cached = lyricBands.get(row);
  if (cached) return cached;
  const font = Number.parseFloat(getComputedStyle(row.firstElementChild).fontSize);
  const feather = font * .8;
  const visualRows = new Map();
  for (const word of lyricWords[index]) {
    const left = word.element.offsetLeft;
    const right = left + word.element.offsetWidth;
    if (right <= left) continue;
    const top = word.element.offsetTop;
    if (!visualRows.has(top)) visualRows.set(top, []);
    const glyphs = word.glyphs.map((glyph) => ({
      element: glyph, left: left + glyph.offsetLeft, width: glyph.offsetWidth
    }));
    visualRows.get(top).push({ ...word, left, right, glyphs });
  }
  const bands = [];
  for (const words of visualRows.values()) {
    const left = Math.min(...words.map((word) => word.left));
    const right = Math.max(...words.map((word) => word.right));
    const simultaneous = new Map();
    for (const word of words) {
      const event = simultaneous.get(word.start);
      if (!event) simultaneous.set(word.start, { start: word.start, end: word.end, rightmost: word });
      else {
        event.end = Math.max(event.end, word.end);
        if (word.right > event.rightmost.right) event.rightmost = word;
      }
    }
    const events = [...simultaneous.values()].sort((a, b) => a.start - b.start);
    events.forEach((event, i) => {
      event.from = i ? bandFront(events[i - 1], event.start) : left;
      const overshoot = event.rightmost.length <= 2 ? .5 : .12;
      event.to = Math.max(event.from, i === events.length - 1 ? right + feather : event.rightmost.right + feather * overshoot);
    });
    bands.push({ words, left, events, starts: events.map((event) => event.start) });
  }
  const plan = { feather, font, bands };
  lyricBands.set(row, plan);
  return plan;
}

function paintLyricInk(element, front, feather, width, motion = "", glow = 0) {
  const state = front <= 0 ? "waiting" : front - feather >= width ? "sung" : "sweeping";
  if (element.dataset.sweep !== state) element.dataset.sweep = state;
  if (state === "sweeping") {
    const left = (front - feather).toFixed(2) + "px";
    const size = feather.toFixed(2) + "px";
    if (element.style.getPropertyValue("--sweep-left") !== left) element.style.setProperty("--sweep-left", left);
    if (element.style.getPropertyValue("--sweep-size") !== size) element.style.setProperty("--sweep-size", size);
  }
  if (element.style.getPropertyValue("--word-motion") !== motion) element.style.setProperty("--word-motion", motion);
  const shade = glow ? (glow * 100).toFixed(1) + "%" : "";
  if (element.style.getPropertyValue("--word-glow") !== shade) {
    if (shade) element.style.setProperty("--word-glow", shade);
    else element.style.removeProperty("--word-glow");
  }
}

function paintLyricLine(index, position) {
  if (!lyricWords[index]?.length) return;
  const { feather, font, bands } = lyricSweepPlan(index);
  const move = !reduceMotion.matches;
  for (const band of bands) {
    const eventIndex = latestLyricAt(band.starts, position);
    const front = eventIndex < 0 ? band.left : bandFront(band.events[eventIndex], position);
    for (const word of band.words) {
      const elapsed = position - word.start;
      const span = word.end - word.start;
      if (word.glyphs.length) {
        const step = span * .4 / word.glyphs.length;
        const settle = move ? 2 * lyricProgress(elapsed / 600) : 0;
        word.glyphs.forEach((glyph, i) => {
          const glyphTime = elapsed - step * i;
          const envelope = move ? Math.sin(Math.PI * lyricProgress(glyphTime / span)) : 0;
          const floating = move ? Math.sin(Math.PI * lyricProgress(glyphTime / (span * 1.4))) : 0;
          const scale = 1 + .05 * envelope;
          const x = font * .015 * envelope * (i - (word.glyphs.length - 1) / 2);
          const y = settle + font * (.05 * floating + .0125 * envelope);
          const pivot = glyph.width / 2;
          const localFront = (front - glyph.left - pivot - x) / scale + pivot;
          const motion = move && glyphTime >= 0 ? `translate(${x.toFixed(2)}px,${(-y).toFixed(2)}px) scale(${scale.toFixed(3)})` : "";
          paintLyricInk(glyph.element, localFront, feather / scale, glyph.width, motion, .4 * envelope);
        });
      } else {
        const lift = move ? 2 * (1 - (1 - lyricProgress(elapsed / Math.max(span, 1000))) ** 2) : 0;
        paintLyricInk(word.element, front - word.left, feather, word.right - word.left, lift ? `translateY(${(-lift).toFixed(2)}px)` : "");
      }
    }
  }
}

function updatePosition() {
  if (!joined || !snapshot) return;
  const duration = positiveNumber(snapshot.durationMs);
  const position = displayedRoomPosition();
  const progress = byId("progress");
  const value = scrubValue ?? position;
  progress.max = String(Math.max(1, Math.round(duration)));
  if (scrubValue === null) progress.value = String(Math.round(value));
  progress.style.setProperty("--progress", (duration ? Math.min(100, 100 * value / duration) : 0) + "%");
  const elapsed = formatTime(value);
  if (byId("elapsed").textContent !== elapsed) byId("elapsed").textContent = elapsed;
  const remaining = "-" + formatTime(Math.max(0, duration - value));
  if (byId("duration").textContent !== remaining) byId("duration").textContent = remaining;
  focusLyric(position);
  if (!lyricPaintFrame && lyricCanAnimate()) lyricPaintFrame = requestAnimationFrame(paintLyricFrame);
}

function focusLyric(position) {
  if (!lyricIsVisible()) return;
  const cue = latestLyricAt(lyricCues, position);
  const elapsedLine = latestLyricAt(lyricStarts, position);
  const singing = lyricWords[elapsedLine]?.length && position < lyricEnds[elapsedLine] ? elapsedLine : -1;
  const interlude = lyricInterludes.get(cue + 1);
  const inGap = interlude && position >= interlude.start;
  const index = inGap ? -1 : cue;
  if (index !== lyricFocus) {
    lyricRows[lyricFocus]?.removeAttribute("aria-current");
    lyricFocus = index;
    lyricRows[index]?.setAttribute("aria-current", "true");
  }
  if (singing !== lyricSinging) {
    if (lyricRows[lyricSinging]) delete lyricRows[lyricSinging].dataset.singing;
    lyricSinging = singing;
    if (lyricRows[singing]) lyricRows[singing].dataset.singing = "true";
  }
  paintLyricLine(index, position);
  if (singing !== index) paintLyricLine(singing, position);
  const gap = inGap ? interlude : null;
  if (activeLyricInterlude !== gap) {
    if (activeLyricInterlude) delete activeLyricInterlude.element.dataset.active;
    if (gap) gap.element.dataset.active = "true";
    activeLyricInterlude = gap;
  }
  if (gap) paintLyricInterlude(gap, position);
  const viewport = byId("lyric-lines");
  const browsing = lyricTouch !== null || performance.now() < lyricHoldUntil;
  if (browsing !== lyricBrowsing) {
    lyricBrowsing = browsing;
    viewport.dataset.browsing = String(browsing);
  }
  const target = inGap ? interlude.element : index;
  if (browsing || viewport.hidden || target === lyricScrollTarget) return;
  const lastTarget = lyricScrollTarget;
  lyricScrollTarget = target;
  const anchor = widePlayer.matches ? 8 : 14;
  const top = Math.max(0, ((inGap ? interlude.element : lyricRows[index])?.offsetTop || 0) - anchor);
  moveLyricScroll(top, index, lastTarget);
}

function paintLyricInterlude(gap, position) {
  const { element, start, end } = gap;
  const time = position - start;
  const duration = end - start;
  const pulse = (age) => 1 + .2 * Math.sin(Math.PI * ((age % 5000) / 5000)) ** 2;
  const remaining = end - position;
  let scale = pulse(time);
  if (remaining < 1500) {
    const from = pulse(duration - 1500);
    const ending = 1500 - remaining;
    scale = ending <= 1130
      ? from + (1.4 - from) * (ending / 1130) ** 2
      : 1.4 * (1 - lyricProgress((ending - 1130) / 120)) ** 2;
  }
  element.style.setProperty("--interlude-scale", reduceMotion.matches ? "1" : scale.toFixed(3));
  for (let i = 0; i < element.children.length; i++) {
    const part = duration / 3;
    const reveal = lyricProgress((time - part * i) / part);
    element.children[i].style.setProperty("--dot-opacity", (.3 + .7 * reveal).toFixed(3));
  }
}

function lyricIsVisible() {
  return joined && !document.hidden && lyricRows.length && (immersiveLyrics || widePlayer.matches) &&
    !playerCanvas.inert;
}

function lyricCanAnimate() {
  return lyricIsVisible() && roomClockRunning();
}

function paintLyricFrame(now) {
  lyricPaintFrame = 0;
  if (!lyricCanAnimate()) return;
  if (now - lyricPaintAt >= 32) {
    lyricPaintAt = now;
    focusLyric(displayedRoomPosition());
  }
  lyricPaintFrame = requestAnimationFrame(paintLyricFrame);
}

function stopLyricScroll() {
  cancelAnimationFrame(lyricScrollFrame);
  lyricScrollFrame = 0;
  lyricScrollVelocity = 0;
  for (const row of lyricStaggers) row.style.removeProperty("--stagger-y");
  lyricStaggers = [];
}

function settleProgress(progress, damping) {
  return (1 - (1 + damping * progress) * Math.exp(-damping * progress))
    / (1 - (1 + damping) * Math.exp(-damping));
}

function moveLyricScroll(top, index, previous) {
  const incomingVelocity = lyricScrollVelocity;
  stopLyricScroll();
  const viewport = byId("lyric-lines");
  const start = viewport.scrollTop;
  const distance = top - start;
  if (previous === -2 || Math.abs(distance) > viewport.clientHeight * 2 || reduceMotion.matches) {
    viewport.scrollTop = top;
    return;
  }
  if (Math.abs(distance) < 1) return;
  if (index >= 0 && ((typeof previous === "number" && previous >= -1 && index > previous && index - previous <= 2) ||
      previous instanceof HTMLElement)) lyricStaggers = lyricRows.slice(index + 1, index + 5);
  const delays = [.025, .044, .056, .063];
  const angularFrequency = Math.sqrt(320);
  const springSlope = incomingVelocity - angularFrequency * distance;
  const springPosition = (time) =>
    top + (-distance + springSlope * time) * Math.exp(-angularFrequency * time);
  const started = performance.now();
  const animate = (now) => {
    const time = (now - started) / 1000;
    const current = springPosition(time);
    lyricScrollVelocity = (springSlope - angularFrequency * (-distance + springSlope * time)) *
      Math.exp(-angularFrequency * time);
    const tail = springPosition(Math.max(0, time - .063));
    if (Math.abs(top - tail) < .75 && Math.abs(lyricScrollVelocity) < 8) {
      viewport.scrollTop = top;
      stopLyricScroll();
      return;
    }
    viewport.scrollTop = current;
    lyricStaggers.forEach((row, rank) => {
      const delayed = springPosition(Math.max(0, time - delays[rank]));
      row.style.setProperty("--stagger-y", (current - delayed).toFixed(2) + "px");
    });
    lyricScrollFrame = requestAnimationFrame(animate);
  };
  lyricScrollFrame = requestAnimationFrame(animate);
}

function recordShelfOpen() {
  return Boolean(shelfPresentation && !shelfPresentation.closing);
}

function openRecordShelf(opener = document.activeElement) {
  if (!joined || recordShelfOpen()) return;
  if (shelfPresentation) closeRecordShelf(false);
  cancelShelfFlight();
  const shelf = byId("shelf");
  const playerWindow = document.querySelector(".canvas");
  shelfPresentation = { opener, playerWindow, inert: playerWindow.inert };
  const active = tracksInQueue().findIndex((track) => track.id === snapshot?.track?.id);
  shelfPosition = shelfIndex = Math.max(0, active);
  shelfWindowCenter = -1;
  shelfExpanded = active;
  shelfOpening = active >= 0 ? 1 : 0;
  shelf.hidden = false;
  playerWindow.inert = true;
  fitShelfStage();
  renderShelf();
  refreshControls();
  byId("shelf-close").focus({ preventScroll: true });
  if (shelfLandscape.matches && active >= 0) returnCoverToShelf(active);
}

function closeRecordShelf(restoreFocus = true) {
  const presentation = shelfPresentation;
  if (!presentation) return;
  if (presentation.closing && restoreFocus) return;
  if (shelfFlight?.returning) cancelShelfFlight();
  stopShelfMotion();
  shelfDrag = null;
  if (!restoreFocus || reduceMotion.matches) {
    removeShelfPresentation(presentation, restoreFocus);
    return;
  }
  animateShelfDismissal(presentation, 300, restoreFocus);
}

function removeShelfPresentation(presentation, restoreFocus) {
  if (shelfPresentation !== presentation) return;
  const shelf = byId("shelf");
  presentation.animation?.cancel();
  presentation.backdrop?.cancel();
  shelf.hidden = true;
  delete shelf.dataset.closing;
  shelfPresentation = null;
  presentation.playerWindow.inert = presentation.inert;
  if (restoreFocus && presentation.opener?.isConnected) presentation.opener.focus({ preventScroll: true });
}

function animateShelfDismissal(presentation, duration, restoreFocus, after) {
  const shelf = byId("shelf");
  const panel = byId("shelf-panel");
  const panelStyle = getComputedStyle(panel);
  const backdrop = byId("shelf-backdrop");
  const opacity = getComputedStyle(backdrop).opacity;
  const frames = shelfLandscape.matches ? [{ opacity: panelStyle.opacity }, { opacity: 0 }]
    : [{ transform: panelStyle.transform }, { transform: "translateY(100%)" }];
  presentation.closing = true;
  shelf.dataset.closing = "true";
  const timing = { duration, easing: "cubic-bezier(.18,.82,.22,1)", fill: "both" };
  presentation.backdrop = backdrop.animate([{ opacity }, { opacity: 0 }], timing);
  presentation.animation = panel.animate(frames, timing);
  presentation.animation.addEventListener("finish", () => {
    if (!presentation.retainUntilLanding) removeShelfPresentation(presentation, restoreFocus);
    after?.();
  }, { once: true });
}

function makeShelfCard(track, index) {
  const card = document.createElement("button");
  card.type = "button";
  card.className = "record";
  card.dataset.index = index;
  const title = track.title || "未命名歌曲";
  card.setAttribute("aria-label", [title, track.artist].filter(Boolean).join("，"));
  for (const name of ["front", "spine", "edge", "top", "bottom", "back"]) {
    const face = document.createElement("span");
    face.className = "record-" + name;
    face.setAttribute("aria-hidden", "true");
    if (name === "front" || name === "back") {
      const cover = document.createElement("span");
      cover.className = "cover";
      const label = document.createElement("strong");
      label.textContent = title;
      const artist = document.createElement("small");
      artist.textContent = track.artist || "";
      face.append(cover, label, artist);
      makeCover(cover, track.cover);
      const image = cover.querySelector("img");
      if (image?.complete && image.naturalWidth) face.dataset.artwork = "true";
      else image?.addEventListener("load", () => { face.dataset.artwork = "true"; }, { once: true });
    } else if (name === "spine" || name === "edge") face.textContent = title;
    card.append(face);
  }
  return card;
}

function easeShelfDistance(distance) {
  const fraction = Math.min(1, Math.abs(distance));
  return fraction * fraction * (3 - 2 * fraction);
}

function layoutShelf() {
  const gap = shelfLandscape.matches ? 1.14 : 1.09;
  const rackOpening = shelfOpening * (1 - easeShelfDistance(shelfExpanded - shelfPosition));
  const depthOrder = Math.floor(shelfPosition * 2) / 2 + .25;
  const px = (value) => (value * shelfCaseSize).toFixed(2) + "px";
  for (const [index, card] of shelfCards) {
    const relative = index - shelfPosition;
    const side = relative < 0 ? -1 : 1;
    const eased = easeShelfDistance(relative);
    const open = index === shelfExpanded ? shelfOpening * (1 - eased) : 0;
    const standing = 90 + side * 8 * easeShelfDistance(relative / 3);
    const yaw = standing + (38 - standing) * open;
    const direction = yaw * Math.PI / 180;
    // Match the native pivot. A standing case is anchored on its left spine.
    const pivot = .5 * (1 - open);
    const x = .28 * relative + side * eased * (gap - .28) * rackOpening + pivot * Math.cos(direction);
    card.style.transform = "translate3d(" + px(x) + "," + px(-.05 * open) + "," + px(-pivot * Math.sin(direction)) + ") "
      + "rotateZ(" + (-3.5 * open).toFixed(2) + "deg) rotateY(" + yaw.toFixed(2) + "deg) rotateX(" + (19 * open).toFixed(2) + "deg)";
    const thickness = (.04545 + (.078 - .04545) * open).toFixed(4);
    if (card.style.getPropertyValue("--thickness") !== thickness) card.style.setProperty("--thickness", thickness);
    const shade = (Math.min(3, Math.abs(relative)) * 8.925 / 255).toFixed(2);
    if (card.style.getPropertyValue("--shade") !== shade) card.style.setProperty("--shade", shade);
    const layer = String(200 - Math.round(Math.abs(index - depthOrder) * 2));
    if (card.style.zIndex !== layer) card.style.zIndex = layer;
    card.classList.toggle("record-near", Math.abs(relative) < 1.2);
  }
}

function fitShelfStage() {
  if (!recordShelfOpen()) return;
  const panel = byId("shelf-panel");
  const stage = byId("shelf-stage");
  if (shelfLandscape.matches) {
    const headerTop = Number.parseFloat(getComputedStyle(panel.querySelector(".shelf-toolbar")).marginTop) || 0;
    const footerHeight = panel.querySelector(".shelf-footer").offsetHeight;
    const band = Math.max(44 + headerTop, footerHeight + 8);
    panel.style.setProperty("--shelf-chrome", band + "px");
    const button = byId("shelf-list");
    const windowRect = panel.getBoundingClientRect();
    const entry = shelfPresentation.opener?.getBoundingClientRect();
    const measured = shelfPresentation.opener?.id === "landscape-player-shelf" && entry?.width > 1;
    if (measured) {
      const left = entry.left + entry.width / 2 - windowRect.left - 22;
      const top = entry.top + entry.height / 2 - windowRect.top - 22;
      button.style.setProperty("--shelf-list-left", Math.max(52, Math.min(windowRect.width - 44, left)) + "px");
      button.style.setProperty("--shelf-list-top", Math.max(0, Math.min(band - 44, top)) + "px");
    } else {
      button.style.removeProperty("--shelf-list-left");
      button.style.removeProperty("--shelf-list-top");
    }
  }
  const width = stage.clientWidth;
  const height = stage.clientHeight;
  const edge = Math.min(width * .38, height * .82);
  if (edge < 1) return;
  shelfCaseSize = edge;
  stage.style.setProperty("--shelf-case", edge + "px");
  stage.style.setProperty("--shelf-camera", height / (2 * Math.tan(Math.PI / 12)) + "px");
  const radius = Math.min(24, Math.ceil(width / (edge * .56)) + 4);
  if (shelfRadius !== radius) {
    shelfRadius = radius;
    shelfWindowCenter = -1;
    renderShelf();
  } else layoutShelf();
}

function renderShelf() {
  const tracks = tracksInQueue();
  const stage = byId("shelf-stage");
  const track = tracks[shelfIndex];
  byId("shelf-empty").hidden = Boolean(track);
  byId("shelf-count").textContent = track ? (shelfIndex + 1) + " / " + tracks.length : "0 / 0";
  byId("shelf-title").textContent = track ? track.title || "未命名歌曲" : "暂无歌曲";
  byId("shelf-artist").textContent = track?.artist || "";
  byId("shelf-artist").hidden = !track?.artist;
  if (!shelfDrag && !shelfFrame) makeCover(byId("shelf-ambient"), track?.cover);
  if (!track || shelfWindowCenter < 0 || Math.abs(shelfWindowCenter - shelfIndex) >= 2) {
    shelfWindowCenter = shelfIndex;
    for (const [index, card] of shelfCards) {
      if (track && Math.abs(index - shelfWindowCenter) <= shelfRadius) continue;
      card.remove();
      shelfCards.delete(index);
    }
    const cards = document.createDocumentFragment();
    for (let index = Math.max(0, shelfWindowCenter - shelfRadius); index <= Math.min(tracks.length - 1, shelfWindowCenter + shelfRadius); index++) {
      if (shelfCards.has(index)) continue;
      const card = makeShelfCard(tracks[index], index);
      shelfCards.set(index, card);
      cards.append(card);
    }
    stage.append(cards);
  }
  for (const [index, card] of shelfCards) {
    const pressed = String(index === shelfExpanded);
    const tabIndex = index === shelfIndex ? 0 : -1;
    if (card.getAttribute("aria-pressed") !== pressed) card.setAttribute("aria-pressed", pressed);
    if (card.tabIndex !== tabIndex) card.tabIndex = tabIndex;
  }
  layoutShelf();
}

function refreshShelfPlayback() {
  const queue = tracksInQueue();
  const playing = queue[shelfIndex]?.id === snapshot?.track?.id && roomWantsPlayback();
  const button = byId("shelf-play");
  button.disabled = !commandAllowed() || Boolean(control) || !queue.length;
  button.dataset.action = playing ? "pause" : "play";
  button.setAttribute("aria-label", playing ? "暂停" : "播放这首歌");
}

function drawShelf() {
  const rounded = Math.max(0, Math.min(tracksInQueue().length - 1, Math.round(shelfPosition)));
  if (rounded === shelfIndex) layoutShelf();
  else {
    shelfIndex = rounded;
    renderShelf();
    refreshShelfPlayback();
  }
}

function stopShelfMotion() {
  cancelAnimationFrame(shelfFrame);
  cancelAnimationFrame(shelfDragFrame);
  shelfFrame = 0;
  shelfDragFrame = 0;
  shelfCentering = -1;
  shelfAfterOpen = null;
}

function shelfReleaseSpring(from, target, speed) {
  const distance = target - from;
  const initial = speed * distance > 0 ? Math.sign(speed) * Math.min(Math.abs(speed), Math.abs(distance) * 12) : 0;
  const frequency = Math.sqrt(260);
  const position = (ms) => {
    const t = ms / 1000;
    return target + (-distance + (initial - frequency * distance) * t) * Math.exp(-frequency * t);
  };
  let duration = 1000 / 60;
  while (duration < 750 && Math.abs(position(duration) - target) >= .005) duration += 1000 / 60;
  return { duration, position };
}

function moveShelf(index, { expand = false, focus = false, released = false, speed = 0, after } = {}) {
  if (!tracksInQueue().length) return;
  const target = Math.max(0, Math.min(tracksInQueue().length - 1, index));
  if (expand && shelfFrame && shelfCentering === target) {
    if (after) shelfAfterOpen = after;
    return;
  }
  stopShelfMotion();
  shelfCentering = expand ? target : -1;
  shelfAfterOpen = after;
  const from = shelfPosition;
  const opening = shelfOpening;
  const expanded = shelfExpanded;
  const spring = released && Math.abs(target - from) >= .005 ? shelfReleaseSpring(from, target, speed) : null;
  const motion = Math.abs(target - from) < .005 ? 0
    : spring ? spring.duration : expand ? 320 + 55 * Math.min(6, Math.abs(target - from)) : 480;
  const keepOpen = expand && target === expanded && motion === 0;
  const turn = keepOpen ? 360 * (1 - opening) : expand ? 360 : 260 * opening;
  const duration = reduceMotion.matches ? 0 : expand && !keepOpen ? motion + turn : Math.max(motion, turn);

  const finish = () => {
    const onOpened = shelfAfterOpen;
    shelfFrame = 0;
    shelfCentering = -1;
    shelfAfterOpen = null;
    shelfPosition = target;
    shelfIndex = target;
    shelfExpanded = expand ? target : -1;
    shelfOpening = expand ? 1 : 0;
    renderShelf();
    refreshShelfPlayback();
    if (focus) shelfCards.get(target)?.focus({ preventScroll: true });
    onOpened?.();
  };
  if (!duration) {
    finish();
    return;
  }
  const start = performance.now();
  const animate = (now) => {
    const elapsed = Math.max(0, now - start);
    if (elapsed >= duration) {
      finish();
      return;
    }
    const fraction = motion ? Math.min(1, elapsed / motion) : 1;
    shelfPosition = spring ? (elapsed < motion ? spring.position(elapsed) : target)
      : from + (target - from) * (expand ? easeShelfDistance(fraction) : settleProgress(fraction, 6.5));
    if (expand && elapsed >= motion) {
      shelfExpanded = target;
      const opened = easeShelfDistance((elapsed - motion) / turn);
      shelfOpening = keepOpen ? opening + (1 - opening) * opened : opened;
    } else {
      shelfExpanded = expanded;
      shelfOpening = opening * (1 - easeShelfDistance(elapsed / 260));
    }
    drawShelf();
    shelfFrame = requestAnimationFrame(animate);
  };
  shelfFrame = requestAnimationFrame(animate);
}

function warmAudio() {
  if (audioPermission || audioWanted || playAttempt) return;
  if (!systemAudioInterrupted()) audioInterrupted = false;
  mediaSource = "";
  mediaLive = false;
  audio.src = silentWav;
  playAudio(true);
}

function playAudio(silent = false) {
  if (playAttempt) return;
  const expectedSource = audio.src;
  const attempt = audio.play();
  if (!attempt) return;
  playAttempt = attempt;
  attempt.then(() => {
    if (playAttempt !== attempt || expectedSource !== audio.src) return;
    audioPermission = true;
    if (!silent && !systemAudioInterrupted()) {
      audioInterrupted = false;
      mediaError = "";
    }
  }).catch((error) => {
    if (silent || playAttempt !== attempt || expectedSource !== audio.src || !audioWanted || error.name === "AbortError") return;
    if (error.name === "NotAllowedError") {
      audioInterrupted = true;
      mediaLoading = false;
      mediaWaitingAt = 0;
    } else {
      audioFailed("音频暂时无法播放。");
    }
  }).finally(() => {
    if (playAttempt === attempt) playAttempt = null;
    if (joined) {
      updateMediaSession();
      renderStatus();
    }
  });
}

function audioFailed(message) {
  if (mediaLive) {
    liveFailed = true;
    schedulePoll(0);
  } else if (!mediaError && !mediaRetried) {
    mediaRetryAt = performance.now() + 2500;
  }
  mediaError = message;
  mediaLoading = false;
  mediaWaitingAt = 0;
}

function resetMediaLoad() {
  mediaLoadedWindowMs = positiveNumber(snapshot?.mediaWindowStartMs);
  mediaOriginReadAt = -Infinity;
  measuredEdge = -1;
  edgeDistanceSeconds = null;
  playAttempt = null;
  mediaError = "";
  mediaLoading = false;
  mediaRetryAt = 0;
  mediaSeekAt = -Infinity;
  filePositionPending = false;
  fileResumePosition = null;
  mediaWaitingAt = 0;
  mediaWaitPosition = 0;
}

function pauseAudio() {
  audioWanted = false;
  mediaLoading = false;
  mediaWaitingAt = 0;
  if (mediaSource && !audio.paused) audio.pause();
}

function stopAudio() {
  pauseAudio();
  if (!audio.paused) audio.pause();
  mediaSource = "";
  mediaLive = false;
  mediaTrack = "";
  mediaEpoch = null;
  mediaRetried = false;
  resetMediaLoad();
  audio.removeAttribute("src");
  audio.load();
}

function systemAudioInterrupted() {
  return navigator.audioSession?.state === "interrupted";
}

function updateMediaSession() {
  const systemMedia = navigator.mediaSession;
  if (!systemMedia) return;
  const v2 = serverRoom();
  const track = v2 ? snapshot?.track || null : !mediaSource ? null
    : mediaLive || snapshot?.track?.id === mediaTrack ? snapshot?.track || null : mediaMetadataTrack;
  if (mediaMetadataTrack !== track) {
    mediaMetadataTrack = track;
    if (typeof MediaMetadata === "function") {
      const cover = coverAddress(track?.cover);
      systemMedia.metadata = track ? new MediaMetadata({ title: track.title || "一起听", artist: track.artist || "",
        album: track.album || "", artwork: cover ? [{ src: cover }] : [] }) : null;
    }
  }
  const state = !mediaSource || audio.ended ? "none"
    : !audioWanted || audio.paused || mediaError || systemAudioInterrupted() ? "paused" : "playing";
  if (systemMedia.playbackState !== state) systemMedia.playbackState = state;

  const duration = v2 && track ? positiveNumber(snapshot.durationMs) / 1000 : 0;
  const queue = v2 ? tracksInQueue() : [];
  const current = track ? queue.findIndex((item) => item.id === track.id) : -1;
  const canPrevious = current >= 0;
  const canNext = canPrevious && current < queue.length - 1;
  const key = [canPrevious, canNext, duration > 0].join(":");
  if (mediaActionsKey !== key) {
    mediaActionsKey = key;
    setMediaAction("previoustrack", canPrevious ? () => navigateRoomTrack(-1) : null);
    setMediaAction("nexttrack", canNext ? () => navigateRoomTrack(1) : null);
    setMediaAction("seekto", duration ? ({ seekTime }) => {
      if (Number.isFinite(seekTime)) seek(seekTime * 1000);
    } : null);
    setMediaAction("seekbackward", duration ? ({ seekOffset }) => seek(displayedRoomPosition() - (seekOffset ?? 10) * 1000) : null);
    setMediaAction("seekforward", duration ? ({ seekOffset }) => seek(displayedRoomPosition() + (seekOffset ?? 10) * 1000) : null);
  }
  if (typeof systemMedia.setPositionState === "function") {
    const position = duration ? Math.min(duration, displayedRoomPosition() / 1000) : 0;
    const positionKey = duration ? [track.id, duration, Math.floor(position * 5), state].join(":") : "";
    if (mediaPositionKey !== positionKey) {
      mediaPositionKey = positionKey;
      try {
        if (duration) systemMedia.setPositionState({ duration, position, playbackRate: 1 });
        else systemMedia.setPositionState();
      } catch {
        // WebKit controls which metadata is displayed on the system surface.
      }
    }
  }
}

function pauseLocalAudio() {
  if (!joined || !mediaSource || !snapshot?.playing) return;
  localPaused = true;
  pauseAudio();
  updateMediaSession();
  renderStatus();
}

function setMediaAction(action, handler) {
  try { navigator.mediaSession?.setActionHandler(action, handler); } catch {
    // The browser may expose Media Session without supporting this action.
  }
}

function playFromSystem() {
  if (!serverRoom()) {
    retryAudio();
    return;
  }
  if (systemAudioInterrupted()) return;
  localPaused = false;
  audioInterrupted = false;
  if (control) {
    requestRoomPlay();
    if (roomClockRunning() && mediaSource) retryAudio();
    return;
  }
  if (roomWantsPlayback()) {
    if (roomClockRunning() && mediaSource) retryAudio();
    else if (!audioPermission) warmAudio();
    return;
  }
  requestRoomPlay();
}

function pauseFromSystem() {
  if (serverRoom() && !systemAudioInterrupted()) sendControl({ type: "pause" });
  else pauseLocalAudio();
}

function configureAudioSession() {
  const systemAudio = navigator.audioSession;
  if (systemAudio) {
    systemAudio.type = "playback";
    systemAudio.addEventListener("statechange", () => {
      if (!joined || !mediaSource) return;
      if (audioWanted) {
        if (systemAudioInterrupted()) audioInterrupted = true;
        else if (!audio.paused) audioInterrupted = false;
      }
      updateMediaSession();
      renderStatus();
    });
  }
  setMediaAction("play", playFromSystem);
  setMediaAction("pause", pauseFromSystem);
  setMediaAction("stop", pauseFromSystem);
}

function trustedMediaPath(path) {
  const id = encodeURIComponent(session.id);
  const prefix = serverRoom() ? "/together/v2/rooms/" + id + "/media/" : "/api/rooms/" + id + "/";
  if (typeof path !== "string" || !path.startsWith(prefix)) return "";
  const url = new URL(path, location.origin);
  if (url.origin !== location.origin || !url.pathname.startsWith(prefix)) return "";
  return url.href;
}

function trustedLivePlaylist(id, path) {
  const expected = "/listen-live/rooms/" + encodeURIComponent(id) + "/index.m3u8";
  return path === expected ? new URL(expected, location.origin).href : "";
}

function liveSourceFor(filePath) {
  if (!livePlaylist || (liveFailed && filePath)) return "";
  if (!mediaLive) {
    return !liveUnavailableSince && !liveFailed && snapshot.playing && !hostStale ? livePlaylist : "";
  }
  if (liveUnavailableSince && Date.now() - liveUnavailableSince >= liveUnavailableAfter &&
      (audio.paused || mediaLoading || audio.readyState < 3)) return "";
  return livePlaylist;
}

function reconcileAudio() {
  if (mediaLive && snapshot.playing && !mediaError && audioWanted && !audioInterrupted && !systemAudioInterrupted() &&
      (audio.ended || bufferedPlaybackStalled(performance.now(), liveUnavailableAfter))) {
    audioFailed("直播音频已中断。");
  }
  const v2 = serverRoom();
  const fallback = v2 && !supportsLiveAudio;
  const mediaPath = fallback ? snapshot.fallbackMediaPath ||
    (snapshot.mediaPath?.endsWith("/audio.m4a") ? snapshot.mediaPath : "") : snapshot.mediaPath;
  const filePath = trustedMediaPath(mediaPath);
  const livePath = v2 ? "" : liveSourceFor(filePath);
  const path = livePath || filePath;
  const track = snapshot.track?.id || "";
  if (!path || (!livePath && !track)) {
    if (mediaSource) stopAudio();
    updateMediaSession();
    renderStatus();
    return;
  }
  const epoch = v2 ? snapshot.mediaEpoch : null;
  if (path !== mediaSource || (v2 ? epoch !== mediaEpoch || (fallback && track !== mediaTrack) : !livePath && track !== mediaTrack)) {
    if (hostStale && snapshot.playing) {
      renderStatus();
      return;
    }
    resetMediaLoad();
    const samePath = path === mediaSource;
    mediaSource = path;
    mediaLive = Boolean(livePath);
    mediaEpoch = epoch;
    mediaRetried = false;
    if (!mediaLive) requestFilePosition();
    if (samePath && v2) audio.load();
    else audio.src = path;
  }
  mediaTrack = mediaLive ? "" : track;
  if (!snapshot.playing || localPaused || (v2 && !roomClockRunning())) {
    pauseAudio();
    if (!v2 || snapshot.status === "ready") syncAudio();
  } else if (!hostStale) {
    audioWanted = true;
    syncAudio();
    if (!audioInterrupted && !systemAudioInterrupted()) {
      if (v2 && audio.ended && roomPosition() + 1200 < positiveNumber(snapshot.durationMs) && !mediaError) {
        if (mediaRetried) audioFailed("音频已中断，可重试。");
        else reloadAudio();
      } else if (!mediaLive) recoverFileAudio();
      if (audio.paused && !audio.ended && !mediaError && !playAttempt) {
        mediaLoading = audio.readyState < 2;
        if (mediaLoading) noteAudioBuffering();
        playAudio();
      }
    }
  }
  updateMediaSession();
  renderStatus();
}

function streamTimeOriginMs() {
  const origin = Number(snapshot?.mediaOriginAtMs);
  if (!(origin > 0) || !mediaSource?.endsWith(".m3u8") || mediaEpoch !== snapshot.mediaEpoch) return 0;
  // Safari can rebase currentTime when joining an already sliding HLS playlist.
  const now = performance.now();
  if (audio.readyState >= 2 && now - mediaOriginReadAt >= 1000) {
    mediaOriginReadAt = now;
    const start = audio.getStartDate?.()?.getTime();
    if (Number.isFinite(start)) {
      const actual = start - origin;
      if (Math.abs(actual - mediaLoadedWindowMs) > 250) requestFilePosition();
      mediaLoadedWindowMs = actual;
    }
  }
  return mediaLoadedWindowMs;
}

function displayedRoomPosition() {
  const playingFile = !mediaLive && mediaSource && mediaTrack === snapshot?.track?.id && audioWanted &&
    audio.readyState >= 2 && !audio.paused && !audio.seeking;
  if (serverRoom()) {
    if (!playingFile || mediaEpoch !== snapshot?.mediaEpoch || snapshot.status !== "ready") return roomPosition();
    const audiblePosition = supportsLiveAudio ? Math.max(0, clockPosition + streamTimeOriginMs() + audio.currentTime * 1000 - mediaClockPosition)
      : audio.currentTime * 1000;
    const duration = positiveNumber(snapshot.durationMs);
    return duration ? Math.min(duration, audiblePosition) : audiblePosition;
  }
  if (playingFile) return audio.currentTime * 1000;
  // HLS currentTime is stream-relative. Account for the observable part of live lag
  // when advancing this track's lyrics, without seeking the continuous audio.
  const edgeDistance = mediaLive ? observedLiveDelay() ?? edgeDistanceSeconds ?? 0 : 0;
  return Math.max(0, roomPosition() - edgeDistance * 1000);
}

function observedLiveDelay() {
  if (!mediaLive || !audioWanted || mediaLoading || audio.paused || audio.seeking || audio.readyState < 3) return null;
  const ranges = audio.seekable;
  const last = ranges.length - 1;
  if (last < 0 || audio.currentTime < ranges.start(last)) return null;
  const edge = ranges.end(last);
  if (measuredEdge !== edge) {
    const sample = edge - audio.currentTime;
    if (!Number.isFinite(sample) || sample < 0) return null;
    edgeDistanceSeconds = edgeDistanceSeconds === null || Math.abs(edgeDistanceSeconds - sample) > 2
      ? sample : edgeDistanceSeconds * .75 + sample * .25;
    measuredEdge = edge;
  }
  return edgeDistanceSeconds;
}

function requestFilePosition() {
  if (mediaLive) return;
  filePositionPending = true;
  fileResumePosition = null;
}

function canSeekWithinBuffer(seconds) {
  const from = Math.min(audio.currentTime, seconds);
  const through = Math.max(audio.currentTime, seconds) + .35;
  const ranges = audio.buffered;
  for (let index = 0; index < ranges.length; index++) {
    if (ranges.start(index) <= from && ranges.end(index) >= through) return true;
  }
  return false;
}

function syncAudio() {
  if (!mediaSource || mediaLive || audio.readyState < 1 || audio.seeking || !online || hostStale) return;
  const now = performance.now();
  if (!filePositionPending && (mediaLoading || audio.readyState < 3 || now - mediaSeekAt < 2500)) return;
  const v2 = serverRoom();
  if (v2 && snapshot?.status !== "ready") return;
  if (v2 && snapshot.mediaOriginAtMs > 0 && supportsLiveAudio && audio.readyState < 2) return;
  const desired = fileResumePosition ?? (v2 && supportsLiveAudio ? Math.max(0, roomMediaPosition() - streamTimeOriginMs()) : roomPosition()) / 1000;
  const limit = Number.isFinite(audio.duration) ? audio.duration : desired;
  const seconds = Math.min(limit, desired);
  const forced = filePositionPending;
  if (v2 && audioWanted && Number.isFinite(audio.duration) && desired >= limit) return;
  if (v2 && forced && Math.abs(audio.currentTime - seconds) > .25 && audio.seekable.length && !isMediaPositionSeekable(seconds)) return;
  filePositionPending = false;
  fileResumePosition = null;
  if (audioWanted && Number.isFinite(audio.duration) && seconds >= limit) return;
  const tolerance = forced ? .25 : document.hidden ? 3.5 : 1.5;
  if (Math.abs(audio.currentTime - seconds) > tolerance && (forced || canSeekWithinBuffer(seconds))) {
    mediaSeekAt = now;
    try { audio.currentTime = seconds; } catch {
      if (v2 && forced) filePositionPending = true;
    }
  }
}

function isMediaPositionSeekable(seconds) {
  const ranges = audio.seekable;
  for (let index = 0; index < ranges.length; index++) {
    if (seconds >= ranges.start(index) && seconds <= ranges.end(index)) return true;
  }
  return false;
}

function noteAudioBuffering() {
  if (!audioWanted || audio.readyState >= 3) return;
  mediaLoading = true;
  if (!mediaWaitingAt) {
    mediaWaitingAt = performance.now();
    mediaWaitPosition = audio.currentTime;
  }
}

function bufferedPlaybackStalled(now, stallAfter) {
  if (!mediaWaitingAt) return false;
  if (audio.readyState >= 3) {
    mediaLoading = false;
    mediaWaitingAt = 0;
    return false;
  }
  if (Math.abs(audio.currentTime - mediaWaitPosition) > .2) {
    mediaWaitingAt = now;
    mediaWaitPosition = audio.currentTime;
  }
  return now - mediaWaitingAt >= stallAfter;
}

function recoverFileAudio() {
  const now = performance.now();
  if (mediaError && mediaRetryAt && now >= mediaRetryAt) {
    reloadAudio();
    return;
  }
  if (!bufferedPlaybackStalled(now, fileStallAfter)) return;
  if (mediaRetried) {
    mediaError = "音频缓冲时间较长，可重试。";
    mediaWaitingAt = 0;
  } else {
    reloadAudio();
  }
}

function reloadAudio() {
  const resumePosition = !serverRoom() && !mediaLive && audio.currentTime > 0 ? audio.currentTime : null;
  resetMediaLoad();
  mediaRetried = true;
  if (mediaLive) liveFailed = false;
  else {
    filePositionPending = true;
    fileResumePosition = resumePosition;
  }
  audio.load();
}

function retryAudio() {
  if (!joined || !snapshot?.playing || (serverRoom() && !roomClockRunning()) || !mediaSource || systemAudioInterrupted()) return;
  if (mediaError) reloadAudio();
  localPaused = false;
  audioInterrupted = false;
  audioWanted = true;
  syncAudio();
  if (audio.readyState < 2) noteAudioBuffering();
  playAudio();
  updateMediaSession();
  renderStatus();
  if (document.hidden || !online) resyncRoom();
}

byId("join").addEventListener("click", joinRoom);
byId("standalone-invite")?.addEventListener("submit", (event) => {
  event.preventDefault();
  if (joined || joining) return;
  const input = byId("invite-link");
  let next;
  try {
    const url = new URL(input.value.trim());
    if (url.origin === location.origin && url.pathname === "/" && !url.search && !url.username && !url.password) {
      next = readInvitation(url.hash);
    }
  } catch {}
  if (!next) {
    entryError = "请粘贴房主分享的完整房间邀请链接。";
    showEntry();
    return;
  }
  entryError = "";
  invitationClaim = "";
  invitation = next;
  input.value = "";
  history.replaceState(null, "", "/#" + (next.version === 2 ? "join2" : "join") + "=" + next.id + "." + next.invite);
  joinRoom();
});
byId("retry-audio").addEventListener("click", retryAudio);
byId("retry-connect").addEventListener("click", () => schedulePoll(0));
function requestRoomPlay() {
  if (serverRoom() && !systemAudioInterrupted()) {
    localPaused = false;
    audioInterrupted = false;
  }
  if (!audioPermission) warmAudio();
  sendControl({ type: "play" });
}

function toggleRoomPlayback() {
  if (roomWantsPlayback()) sendControl({ type: "pause" });
  else requestRoomPlay();
}
for (const id of ["toggle", "lyric-toggle"]) byId(id).addEventListener("click", toggleRoomPlayback);
for (const [button, direction] of [["previous", -1], ["next", 1], ["lyric-next", 1]]) {
  byId(button).addEventListener("click", () => navigateRoomTrack(direction));
}
const progressSlider = byId("progress");
const scrubKeys = new Set(["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End", "PageUp", "PageDown"]);

function beginScrub(source, id) {
  if (!serverRoom() || progressSlider.disabled) return;
  if (scrubGesture?.source === source && scrubGesture.id === id) return;
  scrubCancelled = false;
  scrubGesture = { source, id, expected: seekContext() };
}

function finishScrub(source, id) {
  const gesture = scrubGesture;
  if (gesture?.source !== source || gesture.id !== id) return;
  // Give the native range input's final change event the captured context.
  requestAnimationFrame(() => {
    if (scrubGesture !== gesture) return;
    scrubGesture = null;
    scrubValue = null;
    updatePosition();
  });
}

function cancelScrub() {
  scrubGesture = null;
  scrubCancelled = serverRoom();
  scrubValue = null;
  updatePosition();
}

progressSlider.addEventListener("pointerdown", (event) => {
  if (event.isPrimary && event.button === 0) beginScrub("pointer", event.pointerId);
});
window.addEventListener("pointerup", (event) => finishScrub("pointer", event.pointerId));
progressSlider.addEventListener("touchstart", (event) => {
  if (scrubGesture?.source !== "pointer") beginScrub("touch", event.changedTouches[0]?.identifier);
}, { passive: true });
progressSlider.addEventListener("touchend", (event) => {
  for (const touch of event.changedTouches) finishScrub("touch", touch.identifier);
}, { passive: true });
progressSlider.addEventListener("keydown", (event) => {
  if (scrubKeys.has(event.key)) beginScrub("keyboard", event.key);
});
progressSlider.addEventListener("keyup", (event) => finishScrub("keyboard", event.key));
progressSlider.addEventListener("focus", () => { scrubCancelled = false; });
progressSlider.addEventListener("input", (event) => {
  if (serverRoom()) {
    if (scrubCancelled) return;
    if (!scrubGesture) beginScrub("input");
    if (!currentSeekContext(scrubGesture?.expected)) {
      scrubValue = null;
      updatePosition();
      return;
    }
  }
  scrubValue = Number(event.target.value);
  updatePosition();
});
progressSlider.addEventListener("change", (event) => {
  const value = Number(event.target.value);
  const expected = scrubGesture?.expected;
  if (scrubGesture?.source !== "keyboard") scrubGesture = null;
  scrubValue = null;
  if (!serverRoom() || (!scrubCancelled && expected)) seek(value, expected);
  updatePosition();
});
for (const event of ["pointercancel", "touchcancel", "blur"]) {
  progressSlider.addEventListener(event, cancelScrub);
}
function setPlayerLayout() {
  const room = byId("room");
  const landscape = widePlayer.matches;
  const immersive = immersiveLyrics && !landscape;
  room.classList.toggle("immersive-lyrics", immersive);
  room.querySelector(".player-controls").inert = immersive;
  byId("lyrics").inert = !(immersive || landscape);
  const cover = byId("cover");
  cover.tabIndex = landscape ? -1 : 0;
  cover.setAttribute("aria-label", immersive ? "返回播放器" : "打开沉浸歌词");
  cover.disabled = landscape || (!immersive && !renderedLyrics?.length);
}

function animateLyricTransition(opening) {
  for (const animation of lyricAnimations) animation.cancel();
  lyricAnimations = [];
  if (reduceMotion.matches || widePlayer.matches || !joined) return;

  const playerTitle = byId("track-title").parentElement;
  const lyricTitle = byId("lyric-track-title").parentElement;
  const from = playerTitle.getBoundingClientRect();
  const to = lyricTitle.getBoundingClientRect();
  if (!from.width || !to.width) return;
  const scale = Math.min(1.34, Math.max(1, 22 / Number.parseFloat(getComputedStyle(byId("track-title")).fontSize)));
  const moved = "translate(" + (to.left - from.left) + "px," + (to.top - from.top) + "px) scale(" + scale + ")";
  const options = opening
    ? { duration: 620, delay: 90, easing: "cubic-bezier(.2,.9,.15,1)", fill: "backwards" }
    : { duration: 220, direction: "reverse", easing: "cubic-bezier(.4,0,1,1)", fill: "backwards" };
  const animate = (element, frames) => lyricAnimations.push(element.animate(frames, options));
  animate(playerTitle, [
    { opacity: 1, transform: "none" }, { opacity: 1, transform: moved, offset: .62 },
    { opacity: 1, transform: moved, offset: .70 }, { opacity: 0, transform: moved, offset: .86 },
    { opacity: 0, transform: moved }
  ]);
  animate(lyricTitle, [
    { opacity: 0 }, { opacity: 0, offset: .70 }, { opacity: 1, offset: .86 }, { opacity: 1 }
  ]);
  for (const selector of [".progress", ".times", ".transport", ".player-tools"]) {
    animate(byId("room").querySelector(selector), [
      { opacity: 1, transform: "none" }, { opacity: 1, transform: "none", offset: .08 },
      { opacity: 0, transform: "translateY(18px)", offset: .86 }, { opacity: 0, transform: "translateY(18px)" }
    ]);
  }
  for (const [element, delay, delta] of [
    [byId("lyric-heading").querySelector(".lyric-controls"), .88, 8],
    [byId("lyric-lines"), .90, 24]
  ]) {
    animate(element, [
      { opacity: 0, transform: "translateY(" + delta + "px)" },
      { opacity: 0, transform: "translateY(" + delta + "px)", offset: delay },
      { opacity: 1, transform: "none" }
    ]);
  }
}

function openImmersive(opener, addHistory = true) {
  if (!joined || !renderedLyrics?.length || immersiveLyrics || widePlayer.matches) return;
  lyricOpener = opener;
  immersiveLyrics = true;
  setPlayerLayout();
  if (addHistory && history.state?.pipoLyrics !== session.id) {
    try {
      history.pushState({ ...(history.state || {}), pipoLyrics: session.id }, "", location.href);
    } catch { /* Tapping the cover still returns to the player. */ }
  }
  byId("cover").focus({ preventScroll: true });
  lyricHoldUntil = 0;
  lyricScrollTarget = -2;
  updatePosition();
  animateLyricTransition(true);
}

function dismissImmersive(consumeHistory = true) {
  if (!immersiveLyrics) return;
  immersiveLyrics = false;
  setPlayerLayout();
  if (consumeHistory && history.state?.pipoLyrics === session?.id) history.back();
  lyricOpener?.focus({ preventScroll: true });
  lyricOpener = null;
  stopLyricScroll();
  if (joined && consumeHistory) animateLyricTransition(false);
}

byId("cover").addEventListener("click", (event) => {
  if (immersiveLyrics) dismissImmersive();
  else openImmersive(event.currentTarget);
});
byId("open-lyrics").addEventListener("click", (event) => openImmersive(event.currentTarget));
window.addEventListener("popstate", () => {
  if (immersiveLyrics && history.state?.pipoLyrics !== session?.id) dismissImmersive(false);
  else if (!immersiveLyrics && session && history.state?.pipoLyrics === session.id) {
    openImmersive(byId("open-lyrics"), false);
  }
});
document.addEventListener("keydown", (event) => {
  if (event.defaultPrevented || event.key !== "Escape" || !immersiveLyrics ||
      recordShelfOpen() || document.querySelector("dialog[open]")) return;
  event.preventDefault();
  dismissImmersive();
});
widePlayer.addEventListener("change", () => {
  if (!joined) return;
  for (const animation of lyricAnimations) animation.cancel();
  lyricAnimations = [];
  setPlayerLayout();
  refreshRoomPalette();
  lyricScrollTarget = -2;
  updatePosition();
  if (!reduceMotion.matches) {
    byId("room").animate([{ opacity: .5, transform: "scale(.982)" }, { opacity: 1, transform: "none" }], {
      duration: 300, easing: "cubic-bezier(.32,.72,0,1)"
    });
  }
});
const lyricHeading = byId("lyric-track-title").parentElement;
lyricHeading.addEventListener("pointerdown", (event) => {
  if (!immersiveLyrics || !event.isPrimary) return;
  lyricGesture = { id: event.pointerId, x: event.clientX, y: event.clientY };
  lyricHeading.setPointerCapture(event.pointerId);
});
lyricHeading.addEventListener("pointerup", (event) => {
  if (lyricGesture?.id !== event.pointerId) return;
  const dy = event.clientY - lyricGesture.y;
  if (dy > 52 && dy > Math.abs(event.clientX - lyricGesture.x) * 1.5) dismissImmersive();
  lyricGesture = null;
});
lyricHeading.addEventListener("pointercancel", () => { lyricGesture = null; });

for (const id of ["portrait-player-shelf", "landscape-player-shelf"]) {
  byId(id).addEventListener("click", (event) => openRecordShelf(event.currentTarget));
}
const detailsDialog = byId("room-details");
let detailsOpener = null;
const fullscreenButton = byId("room-fullscreen");
const fullscreenHelp = byId("fullscreen-help");
const iosBrowser = /iPad|iPhone|iPod/.test(navigator.userAgent) ||
  (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
function updateFullscreenControl() {
  if (!fullscreenButton) return;
  const standalone = navigator.standalone === true || matchMedia("(display-mode: standalone)").matches;
  fullscreenButton.hidden = standalone || !(document.fullscreenEnabled || iosBrowser);
  fullscreenButton.textContent = document.fullscreenElement ? "退出全屏" : "全屏显示";
}
fullscreenButton?.addEventListener("click", async () => {
  if (document.fullscreenEnabled && document.documentElement.requestFullscreen) {
    try {
      if (document.fullscreenElement) await document.exitFullscreen();
      else await document.documentElement.requestFullscreen();
      detailsDialog.close();
      return;
    } catch {
      // Safari may reserve fullscreen for media even after a user gesture.
    }
  }
  fullscreenHelp.textContent = iosBrowser
    ? "在 Safari 的页面菜单中选「隐藏工具栏」，即可留在这个房间继续听。下次收到新邀请时，也可以先将邀请页添加到主屏幕，再从图标打开并加入。"
    : "可使用浏览器菜单中的全屏功能。";
  fullscreenHelp.hidden = false;
});
document.addEventListener("fullscreenchange", updateFullscreenControl);
for (const button of document.querySelectorAll("[data-room-details]")) {
  button.addEventListener("click", () => {
    detailsOpener = button;
    if (fullscreenHelp) fullscreenHelp.hidden = true;
    updateFullscreenControl();
    const guest = button.dataset.roomDetails === "guest";
    byId("room-details-title").textContent = guest ? "访客资料" : "一起听";
    byId("guest-role").hidden = !guest;
    detailsDialog.returnValue = "";
    detailsDialog.showModal();
  });
}
detailsDialog.addEventListener("click", (event) => {
  if (event.target === detailsDialog) detailsDialog.close();
});
byId("room-find-song").addEventListener("click", () => detailsDialog.close("search"));
detailsDialog.addEventListener("close", () => {
  if (detailsDialog.returnValue === "search") openRoomQueue(detailsOpener, "search");
  else detailsOpener?.focus({ preventScroll: true });
  detailsOpener = null;
});
window.addEventListener("listen-visual-revision", (event) => refreshRoomVisual(event.detail));
for (const button of document.querySelectorAll("[data-lyric-translation]")) {
  button.addEventListener("click", () => {
    showLyricTranslation = !showLyricTranslation;
    byId("lyrics").classList.toggle("show-translation", showLyricTranslation);
    for (const toggle of document.querySelectorAll("[data-lyric-translation]")) {
      toggle.setAttribute("aria-pressed", String(showLyricTranslation));
      toggle.setAttribute("aria-label", showLyricTranslation ? "隐藏翻译" : "显示翻译");
    }
    lyricScrollTarget = -2;
    updatePosition();
  });
}

const roomSearchField = byId("query");
const roomSearchClear = byId("search-clear");
roomSearchField.addEventListener("input", () => { roomSearchClear.hidden = !roomSearchField.value; });
roomSearchClear.addEventListener("click", () => {
  roomSearchField.value = "";
  roomSearchClear.hidden = true;
  roomSearchField.focus({ preventScroll: true });
});
const roomBrowseDialog = byId("room-browse-dialog");
const roomSongDialog = byId("room-song-dialog");
// Search and queue rows are replaced when the host publishes a new catalogue.
// Listen on their stable container and distinguish the two buttons in each row.
roomBrowseDialog.addEventListener("click", (event) => {
  const button = event.target.closest("button");
  if (!button || button.disabled) return;
  if (button.dataset.songMore) {
    openRoomSongActions(button.dataset.songMore);
  } else if (button.dataset.track) {
    selectTrack(button.dataset.track);
  }
});
byId("shelf-list").addEventListener("click", (event) => openRoomQueue(event.currentTarget));
byId("queue-search").addEventListener("click", (event) => openRoomQueue(event.currentTarget, "search"));
byId("queue-close").addEventListener("click", closeRoomBrowse);
byId("search-close").addEventListener("click", goBackFromRoomSearch);
byId("queue-current-toggle").addEventListener("click", toggleRoomPlayback);
byId("queue-shelf").addEventListener("click", () => {
  const opener = roomBrowseOpener;
  closeRoomBrowse();
  if (!recordShelfOpen()) openRecordShelf(opener);
});
for (const dialog of [roomBrowseDialog, roomSongDialog]) {
  dialog.addEventListener("keydown", (event) => {
    if (event.key === "Escape") event.stopPropagation();
  });
  dialog.addEventListener("cancel", (event) => {
    event.preventDefault();
    if (dialog === roomBrowseDialog) goBackFromRoomSearch();
    else if (!pendingRoomQueue) dialog.close();
  });
  dialog.addEventListener("click", (event) => {
    if (event.target !== dialog) return;
    if (dialog === roomBrowseDialog) goBackFromRoomSearch();
    else if (!pendingRoomQueue) dialog.close();
  });
}
for (const id of ["room-song-close", "room-song-cancel"]) {
  byId(id).addEventListener("click", () => roomSongDialog.close());
}
roomSongDialog.addEventListener("close", () => { roomSongTrack = null; });
roomSongDialog.addEventListener("click", (event) => {
  const button = event.target.closest("button[data-song-action]");
  if (!button || !roomSongTrack || pendingRoomQueue) return;
  const id = roomSongTrack.id;
  if (button.dataset.songAction === "select") {
    roomSongDialog.close();
    selectTrack(id);
  } else sendRoomQueueAction(button.dataset.songAction, id);
});
byId("search-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const input = byId("query");
  const query = input.value.trim();
  if (!query || !commandAllowed() || search) return;
  input.blur();
  sendSearch(query);
});
const lyricViewport = byId("lyric-lines");
function holdLyricFollow() {
  stopLyricScroll();
  lyricHoldUntil = Math.max(lyricHoldUntil, performance.now() + 3000);
  lyricScrollTarget = -3;
  if (!lyricBrowsing) {
    lyricBrowsing = true;
    lyricViewport.dataset.browsing = "true";
  }
}
lyricViewport.addEventListener("pointerdown", (event) => {
  if (!event.isPrimary) return;
  lyricTouch = event.pointerId;
  holdLyricFollow();
});
for (const name of ["pointerup", "pointercancel"]) {
  window.addEventListener(name, (event) => {
    if (lyricTouch !== event.pointerId) return;
    lyricTouch = null;
    holdLyricFollow();
  });
}
for (const name of ["wheel", "keydown"]) {
  lyricViewport.addEventListener(name, holdLyricFollow, { passive: true });
}
lyricViewport.addEventListener("scroll", () => {
  if (!lyricScrollFrame && (lyricTouch !== null || performance.now() < lyricHoldUntil)) holdLyricFollow();
}, { passive: true });

if (typeof ResizeObserver !== "undefined") {
  new ResizeObserver(() => {
    if (!lyricViewport.clientHeight || !lyricViewport.clientWidth) return;
    const width = lyricViewport.clientWidth - (widePlayer.matches ? 0 : 48);
    const font = Math.max(28, Math.min(34, width / 10, lyricViewport.clientHeight / 6));
    lyricViewport.style.setProperty("--lyric-font", font * (widePlayer.matches ? .88 : 1) + "px");
    lyricViewport.style.setProperty("--lyric-tail", Math.max(80, lyricViewport.clientHeight - 44) + "px");
    measureLyricLayout();
  }).observe(lyricViewport);
}

function measureLyricLayout() {
  lyricBands = new WeakMap();
  lyricScrollTarget = -2;
  updatePosition();
}
document.fonts?.addEventListener("loadingdone", measureLyricLayout);
reduceMotion.addEventListener("change", () => {
  if (reduceMotion.matches) {
    stopLyricScroll();
    lyricScrollTarget = -2;
  }
  updatePosition();
});

const stage = byId("shelf-stage");
new ResizeObserver(fitShelfStage).observe(stage);
byId("shelf-backdrop").addEventListener("click", () => closeRecordShelf());
byId("shelf-close").addEventListener("click", () => closeRecordShelf());
byId("shelf-handle").addEventListener("click", () => closeRecordShelf());
window.addEventListener("keydown", (event) => {
  const shelf = byId("shelf");
  if (event.key === "Escape" && recordShelfOpen() && !shelf.inert && shelf.contains(document.activeElement)) {
    event.preventDefault();
    closeRecordShelf();
  }
});
function beginShelfDrag(id, x, y, time) {
  if (shelfDrag || !recordShelfOpen() || !tracksInQueue().length) return;
  const interrupted = Boolean(shelfFrame && shelfCentering < 0 && shelfExpanded < 0);
  if (interrupted) stopShelfMotion();
  shelfDrag = { id, x, y, lastX: x, samples: [{ x, time }], active: false, interrupted };
}

function updateShelfDrag(id, x, y, time) {
  const drag = shelfDrag;
  if (!drag || id !== drag.id) return;
  const dx = x - drag.x;
  const last = tracksInQueue().length - 1;
  if (!drag.active) {
    if (Math.abs(dx) <= 10 || Math.abs(dx) <= Math.abs(y - drag.y)) return;
    stopShelfMotion();
    drag.active = true;
    drag.lastX = drag.x + Math.sign(dx) * 10;
    drag.unbounded = shelfPosition < 0 ? -Math.expm1(-shelfPosition / .22)
      : shelfPosition > last ? last + Math.expm1((shelfPosition - last) / .22) : shelfPosition;
    drag.step = Math.max(1, shelfCaseSize * .28);
    drag.initialOpening = shelfOpening;
  }
  const delta = x - drag.lastX;
  drag.lastX = x;
  const opening = Math.min(shelfOpening, drag.initialOpening * (1 - easeShelfDistance((Math.abs(dx) - 10) / (drag.step * 1.2))));
  drag.weight = 1 - .82 * (shelfOpening + opening) / 2;
  shelfOpening = opening;
  drag.unbounded -= delta * drag.weight / drag.step;
  const unbounded = drag.unbounded;
  shelfPosition = unbounded < 0 ? -.22 * Math.log1p(-unbounded)
    : unbounded > last ? last + .22 * Math.log1p(unbounded - last) : unbounded;
  if (drag.samples.length >= 12) drag.samples.shift();
  drag.samples.push({ x, time });
  if (!shelfDragFrame) {
    shelfDragFrame = requestAnimationFrame(() => {
      shelfDragFrame = 0;
      if (shelfDrag?.active) drawShelf();
    });
  }
}

function endShelfDrag(id, x, y, time, cancelled) {
  const drag = shelfDrag;
  if (!drag || id !== drag.id) return;
  if (!cancelled && x !== drag.lastX) updateShelfDrag(id, x, y, time);
  shelfDrag = null;
  if (!drag.active) {
    if (!cancelled && Math.abs(x - drag.x) <= 10 && Math.abs(y - drag.y) <= 10 && tapShelfAt(x, y)) return;
    if (drag.interrupted) moveShelf(Math.round(shelfPosition), { expand: shelfOpening > .4, released: true });
    return;
  }
  const sample = drag.samples.find((entry) => time - entry.time <= 105 && time - entry.time >= 12);
  const speed = !cancelled && sample ? -(x - sample.x) * 1000 * drag.weight / ((time - sample.time) * drag.step) : 0;
  const coast = Math.max(-3, Math.min(3, speed * .12));
  moveShelf(Math.round(shelfPosition + coast), { released: true, speed });
}

function tapShelfAt(x, y) {
  const rack = shelfCards.get(shelfExpanded);
  const front = rack?.querySelector(".record-front").getBoundingClientRect();
  if (shelfOpening > .45 && front && x >= front.left && x <= front.right && y >= front.top && y <= front.bottom) {
    return tapShelfCard(shelfExpanded);
  }
  let index = -1;
  let nearest = Math.max(10, shelfCaseSize * .14);
  for (const [candidate, record] of shelfCards) {
    const spine = record.querySelector(".record-spine").getBoundingClientRect();
    const distance = Math.abs(x - (spine.left + spine.right) / 2);
    if (y < spine.top || y > spine.bottom || distance >= nearest) continue;
    nearest = distance;
    index = candidate;
  }
  return index >= 0 && tapShelfCard(index);
}

function tapShelfCard(index, focus = false) {
  if (index === shelfCentering || (index === shelfExpanded && index === shelfIndex)) playShelfTrack(index);
  else moveShelf(index, { expand: true, focus });
  return true;
}

// Safari sends the full touch sequence to its original target. Claim it on
// touchstart, before a transformed sleeve or browser gesture can take over.
stage.addEventListener("touchstart", (event) => {
  if (event.touches.length !== 1) {
    if (shelfDrag) endShelfDrag(shelfDrag.id, 0, 0, event.timeStamp, true);
    return;
  }
  event.preventDefault();
  const touch = event.changedTouches[0];
  beginShelfDrag(touch.identifier, touch.clientX, touch.clientY, event.timeStamp);
}, { passive: false });
stage.addEventListener("touchmove", (event) => {
  const touch = Array.from(event.changedTouches).find((entry) => entry.identifier === shelfDrag?.id);
  if (!touch) return;
  event.preventDefault();
  updateShelfDrag(touch.identifier, touch.clientX, touch.clientY, event.timeStamp);
}, { passive: false });
for (const name of ["touchend", "touchcancel"]) {
  stage.addEventListener(name, (event) => {
    const touch = Array.from(event.changedTouches).find((entry) => entry.identifier === shelfDrag?.id);
    if (touch) endShelfDrag(touch.identifier, touch.clientX, touch.clientY, event.timeStamp, name === "touchcancel");
  });
}

stage.addEventListener("pointerdown", (event) => {
  if (!event.isPrimary || event.button !== 0 || event.pointerType === "touch") return;
  beginShelfDrag(event.pointerId, event.clientX, event.clientY, event.timeStamp);
  if (shelfDrag?.id === event.pointerId) stage.setPointerCapture(event.pointerId);
});
stage.addEventListener("pointermove", (event) => {
  if (event.pointerType !== "touch") updateShelfDrag(event.pointerId, event.clientX, event.clientY, event.timeStamp);
});
for (const name of ["pointerup", "pointercancel", "lostpointercapture"]) {
  stage.addEventListener(name, (event) => {
    if (event.pointerType !== "touch") endShelfDrag(event.pointerId, event.clientX, event.clientY, event.timeStamp, name !== "pointerup");
  });
}
stage.addEventListener("click", (event) => {
  if (event.detail !== 0) return;
  const card = event.target.closest("button[data-index]");
  if (card) tapShelfCard(Number(card.dataset.index), true);
});
stage.addEventListener("keydown", (event) => {
  if (event.key !== "ArrowLeft" && event.key !== "ArrowRight") return;
  event.preventDefault();
  moveShelf(shelfIndex + (event.key === "ArrowLeft" ? -1 : 1), { focus: true });
});
byId("shelf-play").addEventListener("click", (event) => {
  if (event.currentTarget.dataset.action === "pause") sendControl({ type: "pause" });
  else playShelfTrack(shelfIndex);
});

function playShelfTrack(index) {
  const track = tracksInQueue()[index];
  if (!track || !recordShelfOpen() || byId("shelf-play").disabled) return;
  moveShelf(index, { expand: true, after: () => {
    if (!recordShelfOpen() || tracksInQueue()[index]?.id !== track.id) return;
    flyShelfSelection(index, track);
  } });
}

function clearShelfPreview() {
  if (!shelfPreview) return;
  const preview = shelfPreview;
  shelfPreview = null;
  preview.node.remove();
  if (shelfFlight?.target !== preview.target) preview.target.classList.remove("record-flight-landing");
}

function cancelShelfFlight(clearPreview = false) {
  if (clearPreview) clearShelfPreview();
  if (!shelfFlight) return;
  const flight = shelfFlight;
  shelfFlight = null;
  cancelAnimationFrame(flight.frame);
  flight.motion?.cancel();
  flight.reveal?.cancel();
  flight.crop?.cancel();
  flight.overlay?.remove();
  if (shelfPreview?.target !== flight.target) flight.target?.classList.remove("record-flight-landing");
  if (flight.returning) delete byId("shelf").dataset.return;
  if (flight.dismissal) removeShelfPresentation(flight.dismissal, true);
}

function visibleCoverRect(rect) {
  return rect && rect.width > 16 && rect.height > 16
    && Math.min(innerWidth, rect.right) - Math.max(0, rect.left) > 16
    && Math.min(innerHeight, rect.bottom) - Math.max(0, rect.top) > 16;
}

function flyShelfSelection(index, track) {
  if (!commandAllowed() || control || !recordShelfOpen() || document.hidden) return;
  cancelShelfFlight();
  const presentation = shelfPresentation;
  const source = shelfCards.get(index)?.querySelector(".record-front");
  const image = source?.querySelector("img");
  const address = coverAddress(track.cover);
  const origin = source?.getBoundingClientRect();
  const artwork = image?.naturalWidth && (image.currentSrc || image.src) === address ? image : null;
  const flight = { id: track.id, previousId: snapshot.track?.id || "", roomId: session.id, viewportWidth: innerWidth, dismissal: presentation };
  shelfFlight = flight;
  const commit = () => {
    if (shelfFlight !== flight) return;
    const target = flight.target;
    const valid = joined && session.id === flight.roomId && tracksInQueue().some((item) => item.id === flight.id);
    const changed = snapshot?.track?.id !== flight.id;
    if (valid && commandAllowed() && !control && changed && target && artwork) {
      clearShelfPreview();
      const poster = artwork.cloneNode();
      poster.className = "record-landing-preview";
      poster.loading = "eager";
      poster.alt = "";
      poster.setAttribute("aria-hidden", "true");
      target.prepend(poster);
      shelfPreview = { id: flight.id, source: address, target, node: poster };
    }
    cancelShelfFlight();
    if (!valid) return;
    if (!commandAllowed()) {
      failControl("房间连接已中断，请恢复后再选歌。");
      return;
    }
    selectTrack(flight.id);
  };
  flight.commit = commit;
  if (reduceMotion.matches) { commit(); return; }
  presentation.retainUntilLanding = true;
  flight.frame = requestAnimationFrame(() => {
    if (shelfFlight !== flight) return;
    const target = byId("cover");
    let destination = target.getBoundingClientRect();
    if (!shelfLandscape.matches && !visibleCoverRect(destination)) {
      window.scrollTo(0, 0);
      destination = target.getBoundingClientRect();
    }
    if (!artwork || !visibleCoverRect(origin) || !visibleCoverRect(destination)) {
      animateShelfDismissal(presentation, 420, true, commit);
      return;
    }

    const duration = 770;
    const delay = shelfLandscape.matches ? 520 : 0;
    animateShelfDismissal(presentation, delay || duration, true);
    flight.target = target;
    flight.scrollTop = window.scrollY;
    target.classList.add("record-flight-landing");
    const timing = { duration, delay, fill: "both" };
    animateShelfArtwork(flight, artwork, origin, destination, timing, commit);
    flight.reveal = target.animate([{ opacity: 0 }, { opacity: 0, offset: .75 }, { opacity: 1 }], timing);
  });
}

function returnCoverToShelf(index) {
  if (reduceMotion.matches) return;
  const playerCover = byId("cover");
  const image = playerCover.lastElementChild;
  const track = tracksInQueue()[index];
  const front = shelfCards.get(index)?.querySelector(".record-front");
  const origin = playerCover.getBoundingClientRect();
  const destination = front?.getBoundingClientRect();
  if (!image?.naturalWidth || (image.currentSrc || image.src) !== coverAddress(track?.cover)
      || !visibleCoverRect(origin) || !visibleCoverRect(destination)) return;
  byId("shelf").dataset.return = "flight";
  const flight = { id: track.id, viewportWidth: innerWidth, returning: true, scrollTop: window.scrollY };
  shelfFlight = flight;
  animateShelfArtwork(flight, image, origin, destination, { duration: 770, fill: "both" });
}

function animateShelfArtwork(flight, image, origin, destination, timing, commit) {
  const overlay = document.createElement("div");
  overlay.className = "record-flight";
  overlay.setAttribute("aria-hidden", "true");
  const artwork = image.cloneNode();
  artwork.className = "";
  artwork.loading = "eager";
  overlay.append(artwork);
  document.body.append(overlay);
  flight.overlay = overlay;
  overlay.style.left = destination.left + "px";
  overlay.style.top = destination.top + "px";
  overlay.style.width = destination.width + "px";
  overlay.style.height = destination.height + "px";
  const dx = origin.left + origin.width / 2 - destination.left - destination.width / 2;
  const dy = origin.top + origin.height / 2 - destination.top - destination.height / 2;
  const sx = origin.width / destination.width;
  const sy = origin.height / destination.height;
  const flat = "none";
  const tilted = "perspective(550px) rotateY(11deg) rotateX(6deg) rotateZ(-3.5deg)";
  const easing = "cubic-bezier(.42,0,.48,1)";
  const from = "translate3d(" + dx + "px," + dy + "px,0) scale(" + sx + "," + sy + ")";
  flight.motion = overlay.animate([
    { transform: flight.returning ? from : from + " " + tilted, easing },
    { transform: flight.returning ? tilted : flat }
  ], timing);
  // Counter the initial aspect-ratio stretch without changing the fixed crop box.
  flight.crop = artwork.animate([
    { transform: "scale(" + Math.max(1, sy / sx) + "," + Math.max(1, sx / sy) + ")", easing },
    { transform: "scale(1)" }
  ], timing);
  flight.motion.addEventListener("finish", () => {
    if (shelfFlight !== flight) return;
    if (!flight.returning) { commit(); return; }
    delete byId("shelf").dataset.return;
    flight.reveal = overlay.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 420, fill: "both" });
    flight.reveal.addEventListener("finish", () => {
      if (shelfFlight === flight) cancelShelfFlight();
    }, { once: true });
  }, { once: true });
}

function finishShelfMotionForViewport(clearPreview = false) {
  // A layout change can end the animation early. Preserve the user's actual selection.
  if (shelfFlight?.commit) shelfFlight.commit();
  else cancelShelfFlight(clearPreview);
}
window.addEventListener("pagehide", () => finishShelfMotionForViewport(true));
window.addEventListener("resize", () => {
  if (shelfFlight && innerWidth !== shelfFlight.viewportWidth) finishShelfMotionForViewport();
});
window.addEventListener("scroll", () => {
  if (shelfFlight?.motion && Math.abs(window.scrollY - shelfFlight.scrollTop) > 2) finishShelfMotionForViewport();
}, { passive: true });
document.addEventListener("visibilitychange", () => {
  if (document.hidden) finishShelfMotionForViewport(true);
});
reduceMotion.addEventListener("change", () => {
  if (reduceMotion.matches && shelfFlight) finishShelfMotionForViewport();
});

audio.addEventListener("loadedmetadata", syncAudio);
for (const event of ["waiting", "stalled"]) {
  audio.addEventListener(event, () => {
    noteAudioBuffering();
    renderStatus();
  });
}
audio.addEventListener("playing", () => {
  if (!audioWanted) {
    if (mediaSource && !audio.paused) audio.pause();
    return;
  }
  mediaLoading = false;
  mediaError = "";
  mediaRetryAt = 0;
  mediaWaitingAt = 0;
  if (mediaLive) liveFailed = false;
  if (!systemAudioInterrupted()) audioInterrupted = false;
  syncAudio();
  updateMediaSession();
  renderStatus();
});
audio.addEventListener("pause", () => {
  if (audioWanted && mediaSource && audio.paused && !audio.ended && !audio.error &&
      (systemAudioInterrupted() || (!playAttempt && audio.readyState >= 2))) {
    audioInterrupted = true;
    renderStatus();
  }
  updateMediaSession();
});
audio.addEventListener("ended", () => {
  if (!mediaSource) return;
  mediaLoading = false;
  mediaWaitingAt = 0;
  if (mediaLive && snapshot?.playing) audioFailed("直播音频已中断。");
  updateMediaSession();
  schedulePoll(0);
});
audio.addEventListener("error", () => {
  if (!mediaSource || !audio.error) return;
  audioFailed("音源连接失败。");
  updateMediaSession();
  renderStatus();
});
window.addEventListener("offline", () => {
  if (joined) markDisconnected();
});
window.addEventListener("online", resyncRoom);
window.addEventListener("pageshow", (event) => {
  if (event.persisted) resyncRoom();
});
window.addEventListener("hashchange", () => {
  if (!location.hash) return;
  const nextInvite = readInvitation();
  const nextRoom = nextInvite || roomFromHash();
  if (joined && online && nextRoom && roomStorageId(session) === roomStorageId(nextRoom)) {
    if (nextInvite) clearInvitation(session.id);
  } else {
    location.reload();
  }
});
document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    cancelAnimationFrame(lyricPaintFrame);
    lyricPaintFrame = 0;
    stopLyricScroll();
    lyricScrollTarget = -2;
  } else {
    updatePosition();
    resyncRoom();
  }
});
setInterval(() => {
  if (!document.hidden) updatePosition();
}, 250);

configureAudioSession();
if (session) {
  audioInterrupted = true;
  openRoom();
} else {
  if (!invitation && location.hash) {
    entryError = roomFromHash()
      ? "这个浏览器没有可恢复的加入身份。请房主重新分享二维码。"
      : "邀请链接无效。请房主重新分享二维码。";
  }
  showEntry();
}
