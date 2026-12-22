/** 只检查剪贴板文件的元数据，发布前仍由服务端校验清单和摘要。 */
export function projectText(text: string) {
  if (!text.trimStart().startsWith("{") || text.length > 2 * 1024 * 1024) return;
  try {
    if (JSON.parse(text)?.format === "shipyard-project")
      return new File([text], "project.json", { type: "application/json" });
  } catch { /* 普通文本不拦截 */ }
}

async function read(blob: Blob) {
  if (blob.arrayBuffer) return blob.arrayBuffer();
  return new Promise<ArrayBuffer>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result as ArrayBuffer);
    reader.onerror = () => reject(reader.error);
    reader.readAsArrayBuffer(blob);
  });
}

export async function deliveryKind(file: File) {
  if (/\.json$/i.test(file.name)) {
    if (file.size > 2 * 1024 * 1024 || !projectText(new TextDecoder().decode(await read(file))))
      throw new Error("请选择有效的 Shipyard 项目配置 JSON（最大 2 MiB）");
    return "create";
  }
  if (!/\.zip$/i.test(file.name) || file.size < 22) return "update";
  // 仅读 ZIP 中央目录，避免解压代码包。两个根清单的排列顺序不限。
  const tail = new DataView(await read(file.slice(-65557)));
  for (let i = tail.byteLength - 22; i >= 0; i--) {
    if (tail.getUint32(i, true) !== 0x06054b50 || i + 22 + tail.getUint16(i + 20, true) !== tail.byteLength) continue;
    const offset = tail.getUint32(i + 16, true), size = tail.getUint32(i + 12, true);
    if (size > 8 * 1024 * 1024 || offset + size > file.size) break;
    const dir = new DataView(await read(file.slice(offset, offset + size)));
    const names = new Set<string>();
    for (let at = 0; at + 46 <= size && dir.getUint32(at, true) === 0x02014b50;) {
      const length = dir.getUint16(at + 28, true);
      if (at + 46 + length > size) break;
      if (length <= 32) names.add(new TextDecoder().decode(new Uint8Array(dir.buffer, at + 46, length)));
      at += 46 + length + dir.getUint16(at + 30, true) + dir.getUint16(at + 32, true);
    }
    if (names.has("shipyard-environment.json")) return "environment";
    if (names.has("shipyard-wheels-v1.json")) throw new Error("请到依赖仓库导入 Wheel ZIP");
    if (names.has("manifest.json") && names.has("project.json")) return "release";
    break;
  }
  return "update";
}
