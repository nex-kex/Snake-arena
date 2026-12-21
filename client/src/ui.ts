import type { GameState } from "./types";
import { colorForPlayerId } from "./render";

export interface UiRefs {
  connBadge: HTMLElement;
  phaseBadge: HTMLElement;
  timerBadge: HTMLElement;
  selfStats: HTMLElement;
  leaveBtn: HTMLButtonElement;
  joinOverlay: HTMLElement;
  joinForm: HTMLFormElement;
  playerName: HTMLInputElement;
  playerKind: HTMLSelectElement;
  joinSubmit: HTMLButtonElement;
  joinError: HTMLElement;
  spawnOverlay: HTMLElement;
  spawnTimer: HTMLElement;
  deathOverlay: HTMLElement;
  deathReason: HTMLElement;
  deathStats: HTMLElement;
  deathError: HTMLElement;
  respawnBtn: HTMLButtonElement;
  intermissionOverlay: HTMLElement;
  intermissionTimer: HTMLElement;
  roundRanking: HTMLElement;
  readyBtn: HTMLButtonElement;
  fatalOverlay: HTMLElement;
  fatalMessage: HTMLElement;
  reconnectBtn: HTMLButtonElement;
  playersList: HTMLElement;
  eventLog: HTMLElement;
  consoleInput: HTMLInputElement;
  cursorToggleBtn: HTMLButtonElement;
}

export function getUiRefs(): UiRefs {
  const byId = <T extends HTMLElement>(id: string): T => {
    const el = document.getElementById(id);
    if (!el) throw new Error(`Missing DOM element: #${id}`);
    return el as T;
  };
  return {
    connBadge: byId("conn-badge"),
    phaseBadge: byId("phase-badge"),
    timerBadge: byId("timer-badge"),
    selfStats: byId("self-stats"),
    leaveBtn: byId<HTMLButtonElement>("leave-btn"),
    joinOverlay: byId("join-overlay"),
    joinForm: byId<HTMLFormElement>("join-form"),
    playerName: byId<HTMLInputElement>("player-name"),
    playerKind: byId<HTMLSelectElement>("player-kind"),
    joinSubmit: byId<HTMLButtonElement>("join-submit"),
    joinError: byId("join-error"),
    spawnOverlay: byId("spawn-overlay"),
    spawnTimer: byId("spawn-timer"),
    deathOverlay: byId("death-overlay"),
    deathReason: byId("death-reason"),
    deathStats: byId("death-stats"),
    deathError: byId("death-error"),
    respawnBtn: byId<HTMLButtonElement>("respawn-btn"),
    intermissionOverlay: byId("intermission-overlay"),
    intermissionTimer: byId("intermission-timer"),
    roundRanking: byId("round-ranking"),
    readyBtn: byId<HTMLButtonElement>("ready-btn"),
    fatalOverlay: byId("fatal-overlay"),
    fatalMessage: byId("fatal-message"),
    reconnectBtn: byId<HTMLButtonElement>("reconnect-btn"),
    playersList: byId("players-list"),
    eventLog: byId("event-log"),
    consoleInput: byId<HTMLInputElement>("console-input"),
    cursorToggleBtn: byId<HTMLButtonElement>("cursor-toggle-btn"),
  };
}

export function renderUi(refs: UiRefs, state: GameState, cursorMode: boolean): void {
  refs.connBadge.textContent = state.connected ? "Онлайн" : "Отключено";
  refs.connBadge.className = `badge ${state.connected ? "badge-ok" : "badge-warn"}`;
  refs.phaseBadge.textContent = state.round.phase;

  if (typeof state.round.remaining_ms === "number") {
    refs.timerBadge.textContent = `${(state.round.remaining_ms / 1000).toFixed(1)} с`;
  } else {
    refs.timerBadge.textContent = "∞";
  }

  const me = state.players.find((p) => p.id === state.you);
  const mySnake = state.snakes.find((s) => s.id === state.you);
  const myScore = state.you ? state.scores[state.you] ?? 0 : 0;
  refs.selfStats.innerHTML = `Ваш счёт: <strong>${myScore}</strong> · Длина <strong>${mySnake?.body.length ?? 0}</strong>`;
  refs.leaveBtn.disabled = !state.connected || !state.you;

  // Игроки
  refs.playersList.innerHTML = "";
  for (const p of state.players) {
    const li = document.createElement("li");
    const left = document.createElement("span");
    left.className = "player-left";
    const dot = document.createElement("span");
    dot.className = "color-dot";
    dot.style.background = colorForPlayerId(p.id);
    const botTag = p.kind === "bot" ? " 🤖" : "";
    const youTag = p.id === state.you ? " (вы)" : "";
    const statusTag = p.status !== "alive" ? ` [${p.status}]` : "";
    left.append(dot, document.createTextNode(`${p.name}${botTag}${youTag}${statusTag}`));

    const right = document.createElement("strong");
    right.textContent = String(state.scores[p.id] ?? 0);
    li.append(left, right);
    refs.playersList.append(li);
  }

  // Лог событий (автоскролл к низу)
  const nearBottom =
    refs.eventLog.scrollHeight - refs.eventLog.clientHeight - refs.eventLog.scrollTop < 28;
  refs.eventLog.innerHTML = "";
  for (const item of state.logs) {
    const li = document.createElement("li");
    li.textContent = item.text;
    refs.eventLog.append(li);
  }
  if (nearBottom) {
    refs.eventLog.scrollTop = refs.eventLog.scrollHeight;
  }

  // Оверлеи
  const fatal = Boolean(state.compatibilityError);
  refs.fatalOverlay.classList.toggle("hidden", !fatal);
  if (fatal) {
    refs.fatalMessage.textContent = state.compatibilityError ?? "";
    refs.joinOverlay.classList.add("hidden");
    refs.spawnOverlay.classList.add("hidden");
    refs.deathOverlay.classList.add("hidden");
    refs.intermissionOverlay.classList.add("hidden");
    return;
  }

  const cooldownSec = (state.self.join_retry_after_ms / 1000).toFixed(1);
  const inCooldown = state.self.join_retry_after_ms > 0;

  const showJoin = !state.you && state.round.phase !== "intermission";
  refs.joinOverlay.classList.toggle("hidden", !showJoin);
  refs.joinSubmit.disabled = !state.connected || inCooldown;
  refs.joinSubmit.textContent = inCooldown ? `Повтор через ${cooldownSec} с` : "Войти в раунд";
  refs.joinError.textContent =
    state.lastError && !state.you ? state.lastError.message : "";

  const isSpawning = me?.status === "spawning";
  refs.spawnOverlay.classList.toggle("hidden", !isSpawning);
  if (isSpawning) {
    const leftMs = me?.spawn_remaining_ms ?? 0;
    refs.spawnTimer.textContent = `Осталось: ${(leftMs / 1000).toFixed(1)} с`;
  }

  const showIntermission = state.round.phase === "intermission";
  refs.intermissionOverlay.classList.toggle("hidden", !showIntermission);
  if (showIntermission) {
    const rem = ((state.round.remaining_ms ?? 0) / 1000).toFixed(1);
    refs.intermissionTimer.textContent = `Следующий раунд через ${rem} с`;
    refs.roundRanking.innerHTML = "";
    const ranking = state.lastResult?.ranking ?? [];
    for (const r of ranking) {
      const row = document.createElement("div");
      row.textContent = `#${r.rank} ${r.name} — ${r.score}`;
      refs.roundRanking.append(row);
    }
    const needsReady = Boolean(state.you) && me?.status === "dead" && !me.ready;
    refs.readyBtn.classList.toggle("hidden", !needsReady);
    refs.readyBtn.disabled = inCooldown;
  }

  const isDeadInPlaying =
    Boolean(state.you) &&
    state.round.phase === "playing" &&
    me?.status === "dead";
  refs.deathOverlay.classList.toggle("hidden", !isDeadInPlaying);
  if (isDeadInPlaying) {
    refs.deathReason.textContent = `Причина: ${state.lastDeathReason ?? "—"}`;
    refs.deathStats.textContent = `Счёт: ${myScore} · Лучший: ${state.bestScore}`;
    refs.respawnBtn.disabled = inCooldown;
    refs.respawnBtn.textContent = inCooldown
      ? `Кулдаун ${cooldownSec} с`
      : "Enter — возродиться";
    refs.deathError.textContent = state.lastError?.message ?? "";
  }

  refs.cursorToggleBtn.style.borderColor = cursorMode ? "#34d399" : "";
  refs.cursorToggleBtn.style.color = cursorMode ? "#34d399" : "";
}