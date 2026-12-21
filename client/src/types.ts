// Типы сообщений протокола Snake Arena v1 (см. docs/protocol.md).

export type Dir = "up" | "down" | "left" | "right";
export type Point = [number, number];

export type PlayerKind = "human" | "bot";
export type PlayerStatus = "alive" | "dead" | "spawning" | "ready";
export type RoundPhase = "waiting" | "playing" | "intermission";
export type EntryStatus = "alive" | "spawning" | "ready";

export type EventKind = "join" | "spawn" | "respawn" | "death" | "leave";
export type DeathReason =
  | "wall"
  | "head_to_head"
  | "head_swap"
  | "self_body"
  | "other_body";

export interface ProtocolConfig {
  width: number;
  height: number;
  tick_ms: number;
  round_ms: number;
  intermission_ms: number;
  spawn_wait_ms: number;
  join_cooldown_ms: number;
  max_players: number;
  max_name_length: number;
  min_food: number;
  max_queued_turns: number;
}

export interface PlayerInfo {
  id: string;
  name: string;
  kind: PlayerKind;
  status: PlayerStatus;
  ready: boolean;
  spawn_remaining_ms: number | null;
}

export interface Snake {
  id: string;
  name: string;
  body: Point[]; // голова — первый элемент
  dir: Dir;
  alive: boolean;
}

export interface RoundState {
  phase: RoundPhase;
  remaining_ms: number | null;
}

export interface SelfState {
  player: string | null;
  join_retry_after_ms: number;
}

export interface RankingEntry {
  player: string;
  name: string;
  score: number;
  rank: number;
}

export interface RoundResultData {
  completed_at_ms: number;
  ranking: RankingEntry[];
  winners: string[];
}

export interface HelloMessage {
  type: "hello";
  protocol_version: number;
  config: ProtocolConfig;
}

export interface WelcomeMessage {
  type: "welcome";
  protocol_version: number;
  you: string;
  config: ProtocolConfig;
}

export interface EntryResultMessage {
  type: "entry_result";
  player: string;
  status: EntryStatus;
  spawn_remaining_ms: number | null;
}

export interface StateUpdateMessage {
  type: "state_update";
  server_time_ms: number;
  tick: number;
  round: RoundState;
  players: PlayerInfo[];
  snakes: Snake[];
  food: Point[];
  scores: Record<string, number>;
  self: SelfState;
  last_result: RoundResultData | null;
}

export interface RoundResultMessage {
  type: "round_result";
  result: RoundResultData;
}

export interface PlayersMessage {
  type: "players";
  players: PlayerInfo[];
}

export interface ScoresMessage {
  type: "scores";
  scores: Record<string, number>;
  ranking: RankingEntry[];
}

export interface HelpCommandEntry {
  command: string;
  description: string;
}

export interface HelpMessage {
  type: "help";
  commands: HelpCommandEntry[];
}

export interface GameEventMessage {
  type: "event";
  kind: EventKind;
  player: string;
  reason: DeathReason | null;
}

export interface ErrorMessage {
  type: "error";
  code: string;
  message: string;
  retry_after_ms: number;
  disconnect: boolean;
}

export type ServerMessage =
  | HelloMessage
  | WelcomeMessage
  | EntryResultMessage
  | StateUpdateMessage
  | RoundResultMessage
  | PlayersMessage
  | ScoresMessage
  | HelpMessage
  | GameEventMessage
  | ErrorMessage;

export type ClientMessage =
  | { type: "join"; name: string; kind: PlayerKind }
  | { type: "command"; text: string; reason?: string }
  | { type: "leave" };

export interface LogEntry {
  id: number;
  text: string;
}

export interface GameState {
  connected: boolean;
  compatibilityError: string | null;
  config: ProtocolConfig;
  you: string | null;
  serverTimeMs: number;
  tick: number;
  lastTickAtMs: number;
  prevSnakes: Map<string, Snake>;
  round: RoundState;
  players: PlayerInfo[];
  snakes: Snake[];
  food: Point[];
  scores: Record<string, number>;
  bestScore: number;
  self: SelfState;
  lastResult: RoundResultData | null;
  lastDeathReason: DeathReason | null;
  lastError: ErrorMessage | null;
  logs: LogEntry[];
}