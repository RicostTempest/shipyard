export type ProjectPreferences = { onlyPinned: boolean; pinnedIds: number[] };
export function projectPreferencesKey(username: string): string {
  return `shipyard.projects:${encodeURIComponent(username)}`;
}
export function loadProjectPreferences(username: string): ProjectPreferences {
  const defaults: ProjectPreferences = { onlyPinned: true, pinnedIds: [] };
  try {
    const saved = JSON.parse(
      localStorage.getItem(projectPreferencesKey(username)) ?? "null",
    );
    if (!saved || typeof saved !== "object" || Array.isArray(saved))
      return defaults;
    return {
      onlyPinned:
        typeof saved.onlyPinned === "boolean" ? saved.onlyPinned : true,
      pinnedIds: Array.isArray(saved.pinnedIds)
        ? [
            ...new Set<number>(
              saved.pinnedIds.filter(
                (id: unknown): id is number =>
                  typeof id === "number" && Number.isSafeInteger(id) && id > 0,
              ),
            ),
          ]
        : [],
    };
  } catch {
    return defaults;
  }
}
export function saveProjectPreferences(
  username: string,
  value: ProjectPreferences,
): boolean {
  try {
    localStorage.setItem(
      projectPreferencesKey(username),
      JSON.stringify(value),
    );
    return true;
  } catch {
    return false;
  }
}
