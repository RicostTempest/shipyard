import type { Artifact } from "./types";

export function artifactSource(artifact: Pick<Artifact, "gitBranch" | "gitCommit" | "buildSource">) {
  const label = [artifact.gitBranch, artifact.gitCommit?.slice(0, 12)].filter(Boolean).join(" · ");
  if (!label) return "来源未知";
  return artifact.buildSource === "MANUAL" ? label + "（人工填写）" : label;
}
