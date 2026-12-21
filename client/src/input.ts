import type { Dir, Point } from "./types";

export const KEY_TO_COMMAND: Record<string, string> = {
  ArrowUp: "go up",
  KeyW: "go up",
  ArrowDown: "go down",
  KeyS: "go down",
  ArrowLeft: "go left",
  KeyA: "go left",
  ArrowRight: "go right",
  KeyD: "go right",
  KeyQ: "turn left",
  KeyE: "turn right",
};

const OPPOSITE_DIR: Record<Dir, Dir> = {
  up: "down",
  down: "up",
  left: "right",
  right: "left",
};

const DIR_VEC: Record<Dir, [number, number]> = {
  up: [0, -1],
  down: [0, 1],
  left: [-1, 0],
  right: [1, 0],
};

export function normalizeCommandText(raw: string): string {
  return raw.trim().replace(/\s+/g, " ");
}

export function swipeToCommand(dx: number, dy: number, threshold = 24): string | null {
  if (Math.hypot(dx, dy) < threshold) return null;
  if (Math.abs(dx) > Math.abs(dy)) {
    return dx > 0 ? "go right" : "go left";
  }
  return dy > 0 ? "go down" : "go up";
}

export function computePointerCommand(
  head: Point,
  currentDir: Dir,
  target: Point,
): string | null {
  const vx = target[0] - head[0];
  const vy = target[1] - head[1];
  if (Math.hypot(vx, vy) < 0.25) return null;

  const forbidden = OPPOSITE_DIR[currentDir];
  const candidates: Dir[] = (["up", "down", "left", "right"] as Dir[]).filter(
    (d) => d !== forbidden,
  );

  let bestDir: Dir = currentDir;
  let bestDot = -Infinity;
  const len = Math.hypot(vx, vy);
  const nx = vx / len;
  const ny = vy / len;

  for (const dir of candidates) {
    const [dx, dy] = DIR_VEC[dir];
    const dot = nx * dx + ny * dy;
    if (dot > bestDot) {
      bestDot = dot;
      bestDir = dir;
    }
  }

  if (bestDir === currentDir) return null;
  return `go ${bestDir}`;
}

export class PointerThrottle {
  private lastSentAt = 0;
  private lastDir: string | null = null;

  trySend(
    cmd: string | null,
    nowMs: number,
    tickMs: number,
    send: (text: string) => void,
  ): void {
    if (!cmd) return;
    if (cmd === this.lastDir) return;
    if (nowMs - this.lastSentAt < Math.max(50, tickMs)) return;
    this.lastDir = cmd;
    this.lastSentAt = nowMs;
    send(cmd);
  }

  reset(): void {
    this.lastDir = null;
  }
}