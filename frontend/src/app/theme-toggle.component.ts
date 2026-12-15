import { CommonModule } from '@angular/common';
import { Component, HostListener, Input, inject } from '@angular/core';
import { ThemePreference, ThemeService } from './theme.service';

interface ThemeOption {
  value: ThemePreference;
  label: string;
  icon: string;
  hint: string;
}

@Component({
  selector: 'app-theme-toggle',
  standalone: true,
  imports: [CommonModule],
  templateUrl: './theme-toggle.component.html',
  styleUrls: ['./theme-toggle.component.css']
})
export class ThemeToggleComponent {
  readonly theme = inject(ThemeService);
  @Input() appearance: 'plain' | 'card' = 'plain';
  open = false;

  readonly options: ThemeOption[] = [
    { value: 'light', label: 'Light', icon: 'pi pi-sun', hint: 'Always light' },
    { value: 'dark', label: 'Dark', icon: 'pi pi-moon', hint: 'Always dark' },
    { value: 'system', label: 'System', icon: 'pi pi-desktop', hint: 'Follow the device' }
  ];

  get triggerIcon(): string {
    if (this.theme.preference() === 'system') return 'pi pi-desktop';
    return this.theme.resolved() === 'dark' ? 'pi pi-moon' : 'pi pi-sun';
  }

  get triggerLabel(): string {
    return `Change theme, currently ${this.theme.resolved()}${this.theme.preference() === 'system' ? ' (following the system)' : ''}`;
  }

  toggle(): void { this.open = !this.open; }

  select(option: ThemeOption): void {
    this.theme.setPreference(option.value);
    this.open = false;
  }

  @HostListener('document:click', ['$event']) onDocumentClick(event: MouseEvent): void {
    if (this.open && !event.defaultPrevented && !(event.target instanceof Element && event.target.closest('app-theme-toggle'))) {
      this.open = false;
    }
  }

  @HostListener('document:keydown.escape') onEscape(): void {
    if (this.open) { this.open = false; }
  }
}
