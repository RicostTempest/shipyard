// @vitest-environment jsdom
import { describe, it, expect, vi, afterEach } from "vitest";
import { api, json, bytes, percent, credentials, auth, ApiError } from "./api";
describe("API transport and metric presentation", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    auth.csrfToken = "";
    credentials.system = "";
    credentials.files = "";
    credentials.runtime = "";
  });
  it("formats unavailable values without inventing zeros", () => {
    expect(bytes(null)).toBe("—");
    expect(percent(null)).toBe("—");
    expect(bytes(0)).toBe("0 B");
    expect(bytes(1024)).toBe("1.0 KB");
    expect(percent(12.34)).toBe("12.3%");
  });
  it("unwraps v2 and sends session CSRF without module tokens", async () => {
    const fetch = vi.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({ code: 0, data: { value: 1 } }),
    });
    vi.stubGlobal("fetch", fetch);
    auth.csrfToken = "session-csrf";
    expect(await api("/system/processes", {}, "system")).toEqual({ value: 1 });
    expect(
      new Headers(fetch.mock.calls[0][1].headers).get("X-CSRF-Token"),
    ).toBe("session-csrf");
    expect(localStorage.length).toBe(0);
  });
  it("rejects structured server failures", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue({
        ok: false,
        status: 401,
        json: async () => ({ code: 401, message: "令牌无效" }),
      }),
    );
    await expect(api("/system/processes")).rejects.toThrow("令牌无效");
  });
  it("rejects invalid proxy HTML instead of treating it as data", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        json: async () => {
          throw new Error("HTML");
        },
      }),
    );
    await expect(api("/files")).rejects.toBeInstanceOf(ApiError);
  });
  it("does not set multipart content-type manually", async () => {
    const fetch = vi.fn().mockResolvedValue({
      ok: true,
      status: 201,
      json: async () => ({ code: 0, data: {} }),
    });
    vi.stubGlobal("fetch", fetch);
    await api("/files", { method: "POST", body: new FormData() }, "files");
    expect(
      new Headers(fetch.mock.calls[0][1].headers).has("Content-Type"),
    ).toBe(false);
  });
  it("constructs explicit JSON requests", () => {
    expect(json("POST", { confirmed: true })).toEqual({
      method: "POST",
      body: '{"confirmed":true}',
    });
    expect(json("DELETE")).toEqual({ method: "DELETE" });
  });
  it("refreshes restored session CSRF once after server restart without asking to login again", async () => {
    auth.authenticated = true;
    auth.csrfToken = "old-csrf";
    const fetch = vi
      .fn()
      .mockResolvedValueOnce({
        ok: false,
        status: 403,
        json: async () => ({ code: 403, message: "会话校验失败，请刷新页面" }),
      })
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: async () => ({
          code: 0,
          data: { authenticated: true, csrfToken: "restored-csrf" },
        }),
      })
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: async () => ({ code: 0, data: { saved: true } }),
      });
    vi.stubGlobal("fetch", fetch);
    expect(
      await api("/project-settings", json("PUT", { javaRoot: "/srv/java" })),
    ).toEqual({ saved: true });
    expect(fetch.mock.calls[1][0]).toBe("/api/v2/auth/session");
    expect(
      new Headers(fetch.mock.calls[2][1].headers).get("X-CSRF-Token"),
    ).toBe("restored-csrf");
    expect(fetch).toHaveBeenCalledTimes(3);
  });
  it("does not retry arbitrary forbidden writes", async () => {
    const fetch = vi
      .fn()
      .mockResolvedValue({
        ok: false,
        status: 403,
        json: async () => ({ code: 403, message: "禁止操作" }),
      });
    vi.stubGlobal("fetch", fetch);
    await expect(api("/project-settings", json("PUT", {}))).rejects.toThrow(
      "禁止操作",
    );
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
