import { describe, expect, it } from "vitest";
import {
  errorDetail,
  errorSummary,
  errorTitle,
  QuickDeployError,
  stageError
} from "../src/errors";

describe("friendly error formatting", () => {
  it("keeps the failed stage, original cause and diagnostic output", () => {
    const cause = new Error("构建命令退出码 1");
    const error = stageError("本地构建", cause, "最近输出:\nTypeScript compilation failed");

    expect(errorTitle(error, "部署失败")).toBe("本地构建失败");
    expect(errorSummary(error)).toBe("本地构建失败：构建命令退出码 1");
    expect(errorDetail(error)).toContain("最近输出");
  });

  it("does not hide an existing staged error", () => {
    const original = new QuickDeployError("缺少 config.js", { stage: "ZIP 打包" });
    expect(stageError("构建发布", original)).toBe(original);
  });
});
