import { CommonModule } from '@angular/common';
import { Component, OnInit, inject } from '@angular/core';
import { ButtonModule } from 'primeng/button';
import { ProgressSpinnerModule } from 'primeng/progressspinner';
import { TagModule } from 'primeng/tag';
import { ApiService } from './api.service';
import { SharedReceipt } from './models';
import { formatMoney } from './money';
import { ThemeToggleComponent } from './theme-toggle.component';

type ShareTab = 'items' | 'people';

function shareTokenFromLocation(): string | null {
  const match = /^\/share\/([^/?#]+)\/?$/.exec(window.location.pathname);
  return match ? decodeURIComponent(match[1]) : null;
}

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [CommonModule, ButtonModule, ProgressSpinnerModule, TagModule, ThemeToggleComponent],
  templateUrl: './share-view.component.html',
  styleUrls: ['./share-view.component.css']
})
export class ShareViewComponent implements OnInit {
  private readonly api = inject(ApiService);

  loading = true;
  notFound = false;
  connectionError = false;
  failed = false;
  receipt: SharedReceipt | null = null;
  token = '';
  tab: ShareTab = 'items';

  readonly formatMoney = formatMoney;

  ngOnInit(): void {
    this.token = shareTokenFromLocation() ?? '';
    if (!this.token) { this.loading = false; this.notFound = true; return; }
    this.api.sharedReceipt(this.token).subscribe({
      next: receipt => { this.receipt = receipt; this.loading = false; },
      error: error => {
        this.loading = false;
        this.notFound = error.status === 404;
        this.connectionError = error.status === 0;
        this.failed = error.status !== 404 && error.status !== 0;
      }
    });
  }

  get fileUrl(): string { return `/api/share/${encodeURIComponent(this.token)}/file`; }

  /** Basis points to a trimmed percent label: 3333 → "33.33%", 3300 → "33%". */
  percentLabel(basisPoints: number): string {
    const text = (basisPoints / 100).toFixed(2).replace(/0+$/, '').replace(/\.$/, '');
    return `${text}%`;
  }

  displayDate(date: string | null): string {
    if (!date) return 'Date not set';
    const dateOnly = date.slice(0, 10);
    const parsed = new Date(`${dateOnly}T00:00:00`);
    return Number.isNaN(parsed.getTime()) ? dateOnly : new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric', year: 'numeric' }).format(parsed);
  }
}
