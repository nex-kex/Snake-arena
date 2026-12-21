import type { ClientMessage, PlayerKind, ServerMessage } from "./types";

export interface NetCallbacks {
  onOpen: () => void;
  onClose: (event: CloseEvent) => void;
  onMessage: (msg: ServerMessage) => void;
  onParseError: (raw: string) => void;
}

export function resolveWsUrl(): string {
  const params = new URLSearchParams(window.location.search);
  const fromQuery = params.get("ws");
  if (fromQuery) return fromQuery;

  const fromEnv = (import.meta as unknown as { env?: Record<string, string> })
    .env?.VITE_WS_URL;
  if (fromEnv) return fromEnv;

  const host = window.location.hostname || "localhost";
  return `ws://${host}:8080/`;
}

export class ArenaClient {
  private ws: WebSocket | null = null;
  private readonly url: string;
  private readonly callbacks: NetCallbacks;

  constructor(callbacks: NetCallbacks, url = resolveWsUrl()) {
    this.callbacks = callbacks;
    this.url = url;
  }

  connect(): void {
    this.disconnect(1000, "reconnect");
    const ws = new WebSocket(this.url);
    this.ws = ws;

    ws.addEventListener("open", () => {
      if (this.ws === ws) this.callbacks.onOpen();
    });

    ws.addEventListener("close", (ev) => {
      if (this.ws === ws) {
        this.ws = null;
        this.callbacks.onClose(ev);
      }
    });

    ws.addEventListener("message", (ev) => {
      if (typeof ev.data !== "string") return;
      let parsed: unknown;
      try {
        parsed = JSON.parse(ev.data);
      } catch {
        this.callbacks.onParseError(ev.data);
        return;
      }
      if (!parsed || typeof parsed !== "object" || typeof (parsed as { type?: unknown }).type !== "string") {
        this.callbacks.onParseError(ev.data);
        return;
      }
      this.callbacks.onMessage(parsed as ServerMessage);
    });
  }

  send(msg: ClientMessage): boolean {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return false;
    this.ws.send(JSON.stringify(msg));
    return true;
  }

  join(name: string, kind: PlayerKind): boolean {
    return this.send({ type: "join", name, kind });
  }

  command(text: string, reason?: string): boolean {
    return reason !== undefined
      ? this.send({ type: "command", text, reason })
      : this.send({ type: "command", text });
  }

  leave(): void {
    this.send({ type: "leave" });
    this.disconnect(1000, "leave");
  }

  disconnect(code = 1000, reason = "bye"): void {
    if (!this.ws) return;
    const current = this.ws;
    this.ws = null;
    if (current.readyState === WebSocket.OPEN || current.readyState === WebSocket.CONNECTING) {
      current.close(code, reason);
    }
  }
}