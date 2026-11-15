import { describe, expect, it, vi } from "vitest";

vi.mock("vscode", () => ({
  Uri: {
    joinPath: vi.fn()
  }
}));

import { QuickDeployViewProvider } from "../src/deployViewProvider";

describe("Shipyard webview", () => {
  it("generates syntactically valid client JavaScript", () => {
    const provider = new QuickDeployViewProvider({} as never, {} as never);
    const html = (provider as unknown as { html(webview: { cspSource: string }): string })
      .html({ cspSource: "vscode-webview:" });
    const script = html.match(/<script nonce="[^"]+">([\s\S]*?)<\/script>/)?.[1];

    expect(script).toBeDefined();
    expect(() => new Function(script ?? "")).not.toThrow();
    expect(html).toContain('id="deploy-artifact"');
    expect(html).toContain('id="platform-select"');
    expect(html).toContain("选择历史 ZIP 部署");
    expect(html).not.toContain('id="tools-title"');
    expect(html).not.toContain('class="brand"');
    expect(html).not.toContain("Frontend delivery workspace");
  });

  it("forwards the selected platform profile to deployment actions", async () => {
    const deploy = vi.fn();
    const provider = new QuickDeployViewProvider({} as never, { deploy } as never);

    await (provider as unknown as {
      handleMessage(message: unknown): Promise<void>;
    }).handleMessage({
      type: "deploy",
      projectKey: "project-1",
      platformProfile: "prod"
    });

    expect(deploy).toHaveBeenCalledWith("project-1", "prod");
  });
});
