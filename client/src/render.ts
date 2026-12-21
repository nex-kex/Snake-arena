import type { GameState, Point, Snake } from "./types";

const PALETTE = [
  "#22d3ee",
  "#a3e635",
  "#fb923c",
  "#f472b6",
  "#c084fc",
  "#38bdf8",
  "#facc15",
];

export function colorForPlayerId(id: string): string {
  let hash = 0;
  for (let i = 0; i < id.length; i++) {
    hash = (hash * 31 + id.charCodeAt(i)) >>> 0;
  }
  return PALETTE[hash % PALETTE.length];
}

function lerp(a: number, b: number, t: number): number {
  return a + (b - a) * t;
}

export function renderArena(
  ctx: CanvasRenderingContext2D,
  state: GameState,
  nowMs: number,
): void {
  const { width: cols, height: rows, tick_ms } = state.config;
  const w = ctx.canvas.width;
  const h = ctx.canvas.height;
  const cellW = w / cols;
  const cellH = h / rows;

  ctx.fillStyle = "#091020";
  ctx.fillRect(0, 0, w, h);

  // Сетка
  ctx.strokeStyle = "rgba(148, 163, 184, 0.08)";
  ctx.lineWidth = 1;
  ctx.beginPath();
  for (let x = 1; x < cols; x++) {
    ctx.moveTo(x * cellW, 0);
    ctx.lineTo(x * cellW, h);
  }
  for (let y = 1; y < rows; y++) {
    ctx.moveTo(0, y * cellH);
    ctx.lineTo(w, y * cellH);
  }
  ctx.stroke();

  // Еда
  for (const [fx, fy] of state.food) {
    const cx = (fx + 0.5) * cellW;
    const cy = (fy + 0.5) * cellH;
    const r = Math.min(cellW, cellH) * 0.34;
    ctx.fillStyle = "#fb7185";
    ctx.beginPath();
    ctx.arc(cx, cy, r, 0, Math.PI * 2);
    ctx.fill();
  }

  // Плавная интерполяция между серверными тиками
  const alpha =
    state.round.phase === "playing"
      ? Math.max(0, Math.min(1, (nowMs - state.lastTickAtMs) / Math.max(1, tick_ms)))
      : 1;

  for (const snake of state.snakes) {
    const prev = state.prevSnakes.get(snake.id);
    const color = colorForPlayerId(snake.id);
    const playerInfo = state.players.find((p) => p.id === snake.id);
    const isBot = playerInfo?.kind === "bot";

    snake.body.forEach((pt: Point, idx: number) => {
      const prevPt = prev?.body[idx] ?? prev?.body[prev.body.length - 1] ?? pt;
      const ix = lerp(prevPt[0], pt[0], alpha);
      const iy = lerp(prevPt[1], pt[1], alpha);

      const pad = idx === 0 ? 1.5 : 2.5;
      ctx.fillStyle = color;
      ctx.beginPath();
      ctx.roundRect(
        ix * cellW + pad,
        iy * cellH + pad,
        cellW - pad * 2,
        cellH - pad * 2,
        idx === 0 ? 6 : 4,
      );
      ctx.fill();

      if (idx === 0) {
        drawHeadDetails(ctx, ix * cellW, iy * cellH, cellW, cellH, snake, isBot);
      }
    });
  }
}

function drawHeadDetails(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  cellW: number,
  cellH: number,
  snake: Snake,
  isBot: boolean,
): void {
  ctx.fillStyle = "#ffffff";
  const r = Math.max(2, Math.min(cellW, cellH) * 0.13);
  const offsets: Record<Snake["dir"], [[number, number], [number, number]]> = {
    right: [[0.68, 0.3], [0.68, 0.7]],
    left: [[0.32, 0.3], [0.32, 0.7]],
    up: [[0.3, 0.32], [0.7, 0.32]],
    down: [[0.3, 0.68], [0.7, 0.68]],
  };
  for (const [ox, oy] of offsets[snake.dir]) {
    ctx.beginPath();
    ctx.arc(x + ox * cellW, y + oy * cellH, r, 0, Math.PI * 2);
    ctx.fill();
  }

  if (isBot) {
    ctx.fillStyle = "#091020";
    ctx.font = `bold ${Math.max(9, Math.floor(cellH * 0.45))}px sans-serif`;
    ctx.textAlign = "center";
    ctx.fillText("B", x + cellW * 0.5, y - 3);
  }
}