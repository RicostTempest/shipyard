// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  loadProjectPreferences,
  saveProjectPreferences,
} from "./project-preferences";
beforeEach(() => localStorage.clear());
afterEach(() => vi.restoreAllMocks());
describe("project display preferences", () => {
  it("defaults to pinned-only with no automatically pinned projects", () => {
    expect(loadProjectPreferences("admin")).toEqual({
      onlyPinned: true,
      pinnedIds: [],
    });
  });
  it("persists per user, scoped naturally to the browser origin", () => {
    expect(
      saveProjectPreferences("admin", { onlyPinned: false, pinnedIds: [2, 1] }),
    ).toBe(true);
    expect(loadProjectPreferences("admin")).toEqual({
      onlyPinned: false,
      pinnedIds: [2, 1],
    });
    expect(loadProjectPreferences("guest")).toEqual({
      onlyPinned: true,
      pinnedIds: [],
    });
  });
  it("drops malformed and duplicate IDs while preserving safe preferences", () => {
    localStorage.setItem(
      "shipyard.projects:admin",
      JSON.stringify({
        onlyPinned: false,
        pinnedIds: [1, 1, "2", null, 0, -2, 1.5, 3],
      }),
    );
    expect(loadProjectPreferences("admin")).toEqual({
      onlyPinned: false,
      pinnedIds: [1, 3],
    });
  });
  it.each(["{broken", "null", "[]", "true", "42"])(
    "recovers from invalid saved data %s",
    (value) => {
      localStorage.setItem("shipyard.projects:admin", value);
      expect(loadProjectPreferences("admin")).toEqual({
        onlyPinned: true,
        pinnedIds: [],
      });
    },
  );
  it("survives denied storage reads and writes", () => {
    vi.spyOn(Storage.prototype, "getItem").mockImplementation(() => {
      throw new Error("denied");
    });
    vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    expect(loadProjectPreferences("admin")).toEqual({
      onlyPinned: true,
      pinnedIds: [],
    });
    expect(
      saveProjectPreferences("admin", { onlyPinned: true, pinnedIds: [1] }),
    ).toBe(false);
  });
});
