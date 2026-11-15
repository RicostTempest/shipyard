import { describe, expect, it } from "vitest";
import { normalizeLogMessage } from "../src/logging";

describe("log formatting", () => {
  it("removes terminal color control sequences", () => {
    expect(normalizeLogMessage("\u001b[36mvite\u001b[39m \u001b[32mbuilt\u001b[39m"))
      .toBe("vite built");
  });
});
