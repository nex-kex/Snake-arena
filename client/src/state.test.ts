import { describe, expect, it } from "vitest";
import { applyServerMessage, createInitialState, tickTimers } from "./state";
import type { StateUpdateMessage } from "./types";

describe("Snake Arena v1 state", () => {
  it("rejects unsupported protocol version in hello", () => {
    const state = createInitialState();
    applyServerMessage(state, {
      type: "hello",
      protocol_version: 2,
      config: state.config,
    });
    expect(state.compatibilityError).toContain("2");
  });

  it("replaces snapshots completely and decrements timers locally", () => {
    const state = createInitialState();
    const snap: StateUpdateMessage = {
      type: "state_update",
      server_time_ms: 1800000000000,
      tick: 5,
      round: { phase: "playing", remaining_ms: 10000 },
      players: [
        {
          id: "p1",
          name: "Alice",
          kind: "human",
          status: "spawning",
          ready: false,
          spawn_remaining_ms: 5000,
        },
      ],
      snakes: [],
      food: [[1, 1]],
      scores: { p1: 0 },
      self: { player: "p1", join_retry_after_ms: 2000 },
      last_result: null,
    };
    applyServerMessage(state, snap, 100);
    tickTimers(state, 1500);

    expect(state.round.remaining_ms).toBe(8500);
    expect(state.self.join_retry_after_ms).toBe(500);
    expect(state.players[0].spawn_remaining_ms).toBe(3500);
  });
});