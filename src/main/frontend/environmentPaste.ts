import { shallowRef } from "vue";

export const environmentPaste = shallowRef<{
  file: File;
  kind: "zip" | "jar";
}>();

export async function isEnvironmentZip(file: File): Promise<boolean> {
  // The exporter writes the manifest as the first local ZIP entry. Only its header is read.
  const bytes = await file.slice(0, 96).arrayBuffer();
  if (bytes.byteLength < 30) return false;
  const header = new DataView(bytes);
  if (header.getUint32(0, true) !== 0x04034b50) return false;
  const length = header.getUint16(26, true);
  if (length > bytes.byteLength - 30) return false;
  return (
    new TextDecoder().decode(bytes.slice(30, 30 + length)) ===
    "shipyard-environment.json"
  );
}
