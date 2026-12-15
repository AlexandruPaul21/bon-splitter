export type ThemePreference = 'light' | 'dark' | 'system';
export type ResolvedTheme = 'light' | 'dark';

/** Kept free of Angular imports so it can run in plain Node tests. */
export const THEME_STORAGE_KEY = 'receipt-share-theme';
export const THEME_COLOR: Record<ResolvedTheme, string> = { light: '#f8f9f7', dark: '#0e1512' };
export const DARK_MEDIA_QUERY = '(prefers-color-scheme: dark)';

/** Kept pure so the choice can be unit-tested without a DOM. */
export function resolveTheme(preference: ThemePreference, systemPrefersDark: boolean): ResolvedTheme {
  return preference === 'system' ? (systemPrefersDark ? 'dark' : 'light') : preference;
}

/** Anything unrecognized (or the pre-system-sync values) falls back to following the OS. */
export function readStoredPreference(raw: string | null | undefined): ThemePreference {
  return raw === 'light' || raw === 'dark' || raw === 'system' ? raw : 'system';
}
