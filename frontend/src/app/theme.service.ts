import { Injectable, OnDestroy, signal } from '@angular/core';
import {
  DARK_MEDIA_QUERY, ResolvedTheme, THEME_COLOR, THEME_STORAGE_KEY, ThemePreference,
  readStoredPreference, resolveTheme
} from './theme-preference';

export type { ResolvedTheme, ThemePreference } from './theme-preference';

@Injectable({ providedIn: 'root' })
export class ThemeService implements OnDestroy {
  private readonly media = typeof matchMedia === 'function' ? matchMedia(DARK_MEDIA_QUERY) : null;
  readonly preference = signal<ThemePreference>(readStoredPreference(localStorage.getItem(THEME_STORAGE_KEY)));
  readonly resolved = signal<ResolvedTheme>(resolveTheme(this.preference(), this.systemPrefersDark()));

  constructor() {
    this.apply();
    this.media?.addEventListener('change', this.onSystemChange);
  }

  ngOnDestroy(): void {
    this.media?.removeEventListener('change', this.onSystemChange);
  }

  setPreference(preference: ThemePreference): void {
    this.preference.set(preference);
    localStorage.setItem(THEME_STORAGE_KEY, preference);
    this.apply();
  }

  private readonly onSystemChange = (): void => {
    if (this.preference() === 'system') this.apply();
  };

  private apply(): void {
    const theme = resolveTheme(this.preference(), this.systemPrefersDark());
    this.resolved.set(theme);
    document.documentElement.setAttribute('data-theme', theme);
    const meta = document.querySelector('meta[name="theme-color"]');
    meta?.setAttribute('content', THEME_COLOR[theme]);
  }

  private systemPrefersDark(): boolean {
    return this.media?.matches ?? false;
  }
}
