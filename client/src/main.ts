// Сборка приложения: net + state + input + render + ui.
// TODO(У2)

import "./styles.css";
import {
  computePointerCommand,
  KEY_TO_COMMAND,
  normalizeCommandText,
  PointerThrottle,
  swipeToCommand,
} from "./input";
import { ArenaClient } from "./net";
import { renderArena } from "./render";
import { applyServerMessage, createInitialState, tickTimers } from "./state";
import { getUiRefs, renderUi } from "./ui";

const NAME_RE = /^[A-Za-z]{1,16}$/;

const state = createInitialState();
const refs = getUiRefs();
const canvas = document.getElementById("field") as HTMLCanvasElement;
const ctx = canvas.getContext("2d")!;
const pointerThrottle = new PointerThrottle();

let cursorMode = false;
let pointerDown = false;
let lastPointerCell: [number, number] | null = null;
let swipeStart: { x: number; y: number } | null = null;
let lastFrameAt = performance.now();

const client = new ArenaClient({
  onOpen: () => {
    state.connected = true;
    state.compatibilityError = null;
    renderUi(refs, state, cursorMode);
  },
  onClose: (ev) => {
    state.connected = false;
    pointerThrottle.reset();
    if (ev.code === 1008 && !state.compatibilityError) {
      state.compatibilityError = "Сервер принудительно закрыл соединение (код 1008).";
    }
    renderUi(refs, state, cursorMode);
  },
  onMessage: (msg) => {
    applyServerMessage(state, msg, performance.now());
    if (msg.type === "error" && msg.disconnect) {
      state.compatibilityError = `${msg.code}: ${msg.message}`;
      client.disconnect(1008, msg.code);
    }
    renderUi(refs, state, cursorMode);
  },
  onParseError: () => {
    // Некорректный кадр от сервера не роняет клиент
  },
});

function sendCmd(text: string): void {
  const normalized = normalizeCommandText(text);
  if (!normalized) return;
  client.command(normalized);
}

// Вход в раунд
refs.joinForm.addEventListener("submit", (ev) => {
  ev.preventDefault();
  const name = refs.playerName.value.trim();
  if (!NAME_RE.test(name)) {
    refs.joinError.textContent = "Имя должно состоять из 1–16 латинских букв (A–Z, a–z).";
    return;
  }
  const kind = refs.playerKind.value === "bot" ? "bot" : "human";
  refs.joinError.textContent = "";
  client.join(name, kind);
});

refs.leaveBtn.addEventListener("click", () => {
  state.you = null;
  client.leave();
  renderUi(refs, state, cursorMode);
});

refs.respawnBtn.addEventListener("click", () => sendCmd("respawn"));
refs.readyBtn.addEventListener("click", () => sendCmd("respawn"));
refs.reconnectBtn.addEventListener("click", () => {
  state.compatibilityError = null;
  client.connect();
});

// Консоль команд
refs.consoleInput.addEventListener("keydown", (ev) => {
  if (ev.key === "Enter") {
    ev.preventDefault();
    sendCmd(refs.consoleInput.value);
    refs.consoleInput.value = "";
  } else if (ev.key === "Escape") {
    refs.consoleInput.blur();
  }
});

// Клавиатура
window.addEventListener("keydown", (ev) => {
  const activeTag = document.activeElement?.tagName;
  const inInput = activeTag === "INPUT" || activeTag === "SELECT" || activeTag === "TEXTAREA";

  if (ev.key === "/" && !inInput) {
    ev.preventDefault();
    refs.consoleInput.focus();
    return;
  }

  if (inInput) return;

  if (ev.code === "Enter") {
    const me = state.players.find((p) => p.id === state.you);
    if (state.you && state.round.phase === "playing" && me?.status === "dead") {
      ev.preventDefault();
      sendCmd("respawn");
    }
    return;
  }

  const cmd = KEY_TO_COMMAND[ev.code];
  if (cmd) {
    ev.preventDefault();
    sendCmd(cmd);
  }
});

// Мышь / удержание к курсору
function clientToGrid(clientX: number, clientY: number): [number, number] {
  const rect = canvas.getBoundingClientRect();
  const x = ((clientX - rect.left) / rect.width) * state.config.width;
  const y = ((clientY - rect.top) / rect.height) * state.config.height;
  return [x, y];
}

canvas.addEventListener("pointerdown", (ev) => {
  pointerDown = true;
  lastPointerCell = clientToGrid(ev.clientX, ev.clientY);
});

window.addEventListener("pointerup", () => {
  pointerDown = false;
  lastPointerCell = null;
});

canvas.addEventListener("pointermove", (ev) => {
  lastPointerCell = clientToGrid(ev.clientX, ev.clientY);
  if (!cursorMode && !pointerDown) return;
  const mySnake = state.snakes.find((s) => s.id === state.you);
  if (!mySnake || mySnake.body.length === 0) return;
  const cmd = computePointerCommand(mySnake.body[0], mySnake.dir, lastPointerCell);
  pointerThrottle.trySend(cmd, performance.now(), state.config.tick_ms, sendCmd);
});

// Мобильные свайпы и D-pad
const swipePad = document.getElementById("swipe-pad");
swipePad?.addEventListener("touchstart", (ev) => {
  const t = ev.touches[0];
  if (t) swipeStart = { x: t.clientX, y: t.clientY };
});

swipePad?.addEventListener("touchend", (ev) => {
  const t = ev.changedTouches[0];
  if (!t || !swipeStart) return;
  const cmd = swipeToCommand(t.clientX - swipeStart.x, t.clientY - swipeStart.y);
  swipeStart = null;
  if (cmd) sendCmd(cmd);
});

for (const btn of Array.from(
  document.querySelectorAll<HTMLButtonElement>(".dpad-btn[data-cmd]"),
)) {
  btn.addEventListener("click", () => {
    const cmd = btn.dataset.cmd;
    if (cmd) sendCmd(cmd);
  });
}

refs.cursorToggleBtn.addEventListener("click", () => {
  cursorMode = !cursorMode;
  pointerThrottle.reset();
  renderUi(refs, state, cursorMode);
});

// Главный цикл
function frame(nowMs: number): void {
  const delta = nowMs - lastFrameAt;
  lastFrameAt = nowMs;

  tickTimers(state, delta);
  renderArena(ctx, state, nowMs);
  renderUi(refs, state, cursorMode);

  requestAnimationFrame(frame);
}

client.connect();
requestAnimationFrame(frame);
