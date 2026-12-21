import type {
  GameState,
  ProtocolConfig,
  ServerMessage,
  Snake,
} from "./types";

export const DEFAULT_CONFIG: ProtocolConfig = {
  width: 40,
  height: 30,
  tick_ms: 150,
  round_ms: 180000,
  intermission_ms: 5000,
  spawn_wait_ms: 5000,
  join_cooldown_ms: 5000,
  max_players: 7,
  max_name_length: 16,
  min_food: 5,
  max_queued_turns: 2,
};

let nextLogId = 1;

export function createInitialState(): GameState {
  return {
    connected: false,
    compatibilityError: null,
    config: { ...DEFAULT_CONFIG },
    you: null,
    serverTimeMs: 0,
    tick: 0,
    lastTickAtMs: performance.now(),
    prevSnakes: new Map(),
    round: { phase: "waiting", remaining_ms: null },
    players: [],
    snakes: [],
    food: [],
    scores: {},
    bestScore: 0,
    self: { player: null, join_retry_after_ms: 0 },
    lastResult: null,
    lastDeathReason: null,
    lastError: null,
    logs: [],
  };
}

export function pushLog(state: GameState, text: string): void {
  state.logs.push({ id: nextLogId++, text });
  if (state.logs.length > 80) {
    state.logs.splice(0, state.logs.length - 80);
  }
}

export function tickTimers(state: GameState, deltaMs: number): void {
  if (deltaMs <= 0) return;

  if (typeof state.round.remaining_ms === "number") {
    state.round.remaining_ms = Math.max(0, state.round.remaining_ms - deltaMs);
  }

  if (state.self.join_retry_after_ms > 0) {
    state.self.join_retry_after_ms = Math.max(
      0,
      state.self.join_retry_after_ms - deltaMs,
    );
  }

  for (const p of state.players) {
    if (typeof p.spawn_remaining_ms === "number") {
      p.spawn_remaining_ms = Math.max(0, p.spawn_remaining_ms - deltaMs);
    }
  }
}

function playerName(state: GameState, id: string): string {
  return state.players.find((p) => p.id === id)?.name ?? id;
}

export function applyServerMessage(
  state: GameState,
  msg: ServerMessage,
  nowMs = performance.now(),
): void {
  switch (msg.type) {
    case "hello": {
      if (msg.protocol_version !== 1) {
        state.compatibilityError = `Неподдерживаемая версия протокола: ${msg.protocol_version} (ожидается 1)`;
        return;
      }
      state.compatibilityError = null;
      state.config = { ...msg.config };
      return;
    }

    case "welcome": {
      if (msg.protocol_version !== 1) {
        state.compatibilityError = `Неподдерживаемая версия протокола: ${msg.protocol_version} (ожидается 1)`;
        return;
      }
      state.you = msg.you;
      state.config = { ...msg.config };
      return;
    }

    case "entry_result": {
      state.lastError = null;
      const p = state.players.find((pl) => pl.id === msg.player);
      if (p) {
        p.status = msg.status;
        p.spawn_remaining_ms = msg.spawn_remaining_ms;
      }
      return;
    }

    case "state_update": {
      const prevMap = new Map<string, Snake>();
      for (const s of state.snakes) {
        prevMap.set(s.id, { ...s, body: s.body.map((pt) => [...pt] as [number, number]) });
      }
      state.prevSnakes = prevMap;

      if (msg.tick !== state.tick) {
        state.lastTickAtMs = nowMs;
      }
      state.serverTimeMs = msg.server_time_ms;
      state.tick = msg.tick;
      state.round = { ...msg.round };
      state.players = msg.players.map((p) => ({ ...p }));
      state.snakes = msg.snakes.map((s) => ({
        ...s,
        body: s.body.map((pt) => [...pt] as [number, number]),
      }));
      state.food = msg.food.map((pt) => [...pt] as [number, number]);
      state.scores = { ...msg.scores };
      state.self = { ...msg.self };
      if (msg.self.player) {
        state.you = msg.self.player;
        const myScore = msg.scores[msg.self.player] ?? 0;
        if (myScore > state.bestScore) state.bestScore = myScore;
      }
      state.lastResult = msg.last_result;
      return;
    }

    case "round_result": {
      state.lastResult = msg.result;
      const names = msg.result.winners.map((id) => playerName(state, id));
      pushLog(
        state,
        names.length > 0
          ? `Раунд завершён. Победители: ${names.join(", ")}`
          : "Раунд завершён.",
      );
      return;
    }

    case "players": {
      state.players = msg.players.map((p) => ({ ...p }));
      return;
    }

    case "scores": {
      state.scores = { ...msg.scores };
      const top = msg.ranking
        .slice(0, 3)
        .map((r) => `${r.rank}. ${r.name}: ${r.score}`)
        .join(" · ");
      if (top) pushLog(state, `Счёт: ${top}`);
      return;
    }

    case "help": {
      const cmds = msg.commands.map((c) => c.command).join(", ");
      pushLog(state, `Команды: ${cmds}`);
      return;
    }

    case "event": {
      const who = playerName(state, msg.player);
      switch (msg.kind) {
        case "join":
          pushLog(state, `${who} вошёл в игру`);
          break;
        case "spawn":
          pushLog(state, `${who} появился на арене`);
          break;
        case "respawn":
          pushLog(state, `${who} возродился`);
          break;
        case "death":
          if (msg.player === state.you) {
            state.lastDeathReason = msg.reason;
          }
          pushLog(state, `${who} погиб (${msg.reason ?? "unknown"})`);
          break;
        case "leave":
          pushLog(state, `${who} покинул арену`);
          break;
      }
      return;
    }

    case "error": {
      state.lastError = msg;
      if (msg.retry_after_ms > 0) {
        state.self.join_retry_after_ms = msg.retry_after_ms;
      }
      pushLog(state, `Ошибка [${msg.code}]: ${msg.message}`);
      return;
    }
  }
}