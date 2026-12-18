import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { Component, HostListener, OnInit, ViewChild, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ButtonModule } from 'primeng/button';
import { ConfirmDialogModule } from 'primeng/confirmdialog';
import { ConfirmationService, MessageService, MenuItem } from 'primeng/api';
import { ContextMenu, ContextMenuModule } from 'primeng/contextmenu';
import { DialogModule } from 'primeng/dialog';
import { InputTextModule } from 'primeng/inputtext';
import { ProgressSpinnerModule } from 'primeng/progressspinner';
import { TagModule } from 'primeng/tag';
import { ToastModule } from 'primeng/toast';
import { finalize } from 'rxjs';
import { ApiService } from './api.service';
import { Balances, Group, Member, Receipt } from './models';
import { formatMoney, memberName } from './money';
import { classifyMember, MemberAccess, relatedReceiptCount } from './member-access';
import { ReceiptEditorComponent } from './receipt-editor.component';
import { ThemeToggleComponent } from './theme-toggle.component';

type GroupTab = 'receipts' | 'balances' | 'members';

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [CommonModule, FormsModule, ButtonModule, ConfirmDialogModule, ContextMenuModule, DialogModule,
    InputTextModule, ProgressSpinnerModule, TagModule, ToastModule, ReceiptEditorComponent, ThemeToggleComponent],
  providers: [ConfirmationService],
  templateUrl: './app.component.html',
  styleUrls: ['./app.component.css']
})
export class AppComponent implements OnInit {
  private readonly api = inject(ApiService);
  private readonly messages = inject(MessageService);
  private readonly confirmation = inject(ConfirmationService);

  authLoading = true;
  authenticated = false;
  setupRequired = false;
  password = '';
  confirmPassword = '';
  showPassword = false;
  authBusy = false;
  authError = '';

  groups: Group[] = [];
  groupsLoading = false;
  groupsError = '';
  activeGroupId: string | null = null;
  tab: GroupTab = 'receipts';
  receipts: Receipt[] = [];
  receiptsLoading = false;
  receiptsError = '';
  private receiptsRequest = 0;
  balances: Balances | null = null;
  balancesLoading = false;
  private balancesRequest = 0;
  balancesError = '';
  selectedReceiptId: string | null = null;
  @ViewChild('receiptMenu') receiptMenu!: ContextMenu;
  contextReceipt: Receipt | null = null;
  receiptMenuItems: MenuItem[] = [{
    label: 'Delete receipt',
    icon: 'pi pi-trash',
    command: () => {
      if (this.contextReceipt) this.askDeleteReceipt(this.contextReceipt);
      this.contextReceipt = null;
    }
  }];

  groupDialogOpen = false;
  groupName = '';
  groupCurrency = 'USD';
  groupBusy = false;
  groupError = '';
  renamingGroup = false;
  groupNameDraft = '';
  groupRenameBusy = false;
  memberNameInput = '';
  memberBusy = false;
  memberError = '';
  uploadDialogOpen = false;
  selectedFile: File | null = null;
  uploadBusy = false;
  uploadError = '';
  aiAvailable = false;
  aiMode = localStorage.getItem('receipt-share-ai-mode') === 'on';
  markPaidBusy = false;
  loggingOut = false;
  shareLinkDialogOpen = false;
  shareLinkValue = '';
  mobileNavOpen = false;
  showScrollTop = false;
  showScrollBottom = false;

  readonly formatMoney = formatMoney;
  readonly lockedTooltip = 'This person is on a paid receipt and cannot be removed.';

  get activeGroup(): Group | undefined { return this.groups.find(group => group.id === this.activeGroupId); }
  get selectedReceipt(): Receipt | undefined { return this.receipts.find(receipt => receipt.id === this.selectedReceiptId); }
  get confirmedReceipts(): Receipt[] { return this.receipts.filter(receipt => receipt.status === 'CONFIRMED'); }
  get paidReceipts(): Receipt[] { return this.receipts.filter(receipt => receipt.status === 'PAID'); }
  get draftReceipts(): Receipt[] { return this.receipts.filter(receipt => receipt.status === 'DRAFT'); }
  get totalSpent(): number { return this.receipts.filter(receipt => receipt.status !== 'DRAFT').reduce((sum, receipt) => sum + receipt.total, 0); }
  get sortedReceipts(): Receipt[] {
    const priority: Record<Receipt['status'], number> = { DRAFT: 0, CONFIRMED: 1, PAID: 2 };
    return [...this.receipts].sort((a, b) =>
      priority[a.status] - priority[b.status] || (b.date ?? '').localeCompare(a.date ?? ''));
  }

  ngOnInit(): void { this.checkSession(); }

  @HostListener('window:scroll') onWindowScroll(): void { this.updateScrollButtons(); }
  @HostListener('window:resize') onWindowResize(): void { this.updateScrollButtons(); }
  @HostListener('window:popstate', ['$event']) onPopState(event: PopStateEvent): void {
    const id = (event.state as { receiptId?: string } | null)?.receiptId ?? null;
    if (id === this.selectedReceiptId) return;
    if (id && this.authenticated && this.receipts.some(receipt => receipt.id === id)) {
      this.selectedReceiptId = id;
      this.tab = 'receipts';
      this.mobileNavOpen = false;
    } else {
      this.selectedReceiptId = null;
    }
  }

  updateScrollButtons(): void {
    if (!this.authenticated) { this.showScrollTop = false; this.showScrollBottom = false; return; }
    const top = window.scrollY;
    const remaining = document.documentElement.scrollHeight - window.innerHeight - top;
    this.showScrollTop = top > 320;
    this.showScrollBottom = remaining > 320;
  }

  scrollToTop(): void { window.scrollTo({ top: 0, behavior: 'smooth' }); }
  scrollToBottom(): void { window.scrollTo({ top: document.documentElement.scrollHeight, behavior: 'smooth' }); }

  checkSession(): void {
    this.authLoading = true;
    this.authError = '';
    this.api.me().pipe(finalize(() => { this.authLoading = false; })).subscribe({
      next: state => {
        this.authenticated = state.authenticated;
        this.setupRequired = state.setupRequired;
        if (this.authenticated) { this.loadGroups(); this.loadAiStatus(); }
      },
      error: () => { this.authError = 'Unable to connect. Check that the server is running, then try again.'; }
    });
  }

  submitAuth(): void {
    if (this.authBusy) return;
    this.authError = '';
    if (!this.password) { this.authError = 'Enter a password to continue.'; return; }
    if (this.setupRequired && this.password.length < 4) { this.authError = 'Use at least 4 characters for your password.'; return; }
    if (this.setupRequired && this.password !== this.confirmPassword) { this.authError = 'Passwords do not match.'; return; }
    this.authBusy = true;
    (this.setupRequired ? this.api.setup(this.password) : this.api.login(this.password))
      .pipe(finalize(() => { this.authBusy = false; })).subscribe({
        next: state => {
          this.authenticated = state.authenticated;
          this.setupRequired = state.setupRequired;
          this.password = '';
          this.confirmPassword = '';
          if (state.authenticated) { this.loadGroups(); this.loadAiStatus(); }
          else this.authError = 'Authentication did not complete. Please try again.';
        },
        error: error => { this.authError = this.errorText(error, this.setupRequired ? 'Could not finish setup.' : 'Incorrect password or login unavailable.'); }
      });
  }

  logout(): void {
    if (this.loggingOut) return;
    this.loggingOut = true;
    this.api.logout().pipe(finalize(() => { this.loggingOut = false; })).subscribe({
      next: () => {
        this.authenticated = false;
        this.groups = [];
        this.activeGroupId = null;
        this.closeReceipt();
        this.receipts = [];
        this.balances = null;
        this.mobileNavOpen = false;
      },
      error: error => this.showError(this.errorText(error, 'Could not sign out. Please try again.'))
    });
  }

  loadGroups(preferredId?: string): void {
    this.groupsLoading = true;
    this.groupsError = '';
    this.api.groups().pipe(finalize(() => { this.groupsLoading = false; })).subscribe({
      next: groups => {
        this.groups = groups;
        const nextId = preferredId ?? (groups.some(group => group.id === this.activeGroupId) ? this.activeGroupId : groups[0]?.id);
        if (nextId) this.selectGroup(nextId);
        else { this.activeGroupId = null; this.receipts = []; this.balances = null; }
      },
      error: error => this.groupsError = this.errorText(error, 'Unable to load groups. Please retry.')
    });
  }

  selectGroup(id: string): void {
    if (!this.groups.some(group => group.id === id)) return;
    const changed = this.activeGroupId !== id;
    this.activeGroupId = id;
    if (changed) {
      this.tab = 'receipts';
      this.closeReceipt();
      this.receipts = [];
      this.balances = null;
    }
    this.mobileNavOpen = false;
    this.refreshReceipts(id);
    this.refreshBalances(id);
  }

  openReceipt(id: string): void {
    if (!id || this.selectedReceiptId === id) return;
    const wasOpen = this.selectedReceiptId !== null;
    this.selectedReceiptId = id;
    this.tab = 'receipts';
    this.mobileNavOpen = false;
    if (wasOpen) history.replaceState({ receiptId: id }, '');
    else history.pushState({ receiptId: id }, '');
  }

  closeReceipt(): void {
    this.selectedReceiptId = null;
    if (history.state?.receiptId) history.back();
  }

  showTab(tab: GroupTab): void {
    this.closeReceipt();
    this.tab = tab;
    this.mobileNavOpen = false;
    if (tab === 'balances' && this.activeGroupId) this.refreshBalances(this.activeGroupId);
    window.scrollTo({ top: 0 });
    setTimeout(() => this.updateScrollButtons());
  }

  refreshReceipts(id = this.activeGroupId): void {
    if (!id) return;
    const request = ++this.receiptsRequest;
    this.receiptsLoading = true;
    this.receiptsError = '';
    this.api.receipts(id).pipe(finalize(() => {
      if (this.activeGroupId === id && this.receiptsRequest === request) this.receiptsLoading = false;
      setTimeout(() => this.updateScrollButtons());
    })).subscribe({
      next: receipts => { if (this.activeGroupId === id && this.receiptsRequest === request) this.receipts = receipts; },
      error: error => { if (this.activeGroupId === id && this.receiptsRequest === request) this.receiptsError = this.errorText(error, 'Could not load receipts.'); }
    });
  }

  refreshBalances(id = this.activeGroupId): void {
    if (!id) return;
    const request = ++this.balancesRequest;
    this.balancesLoading = true;
    this.balancesError = '';
    this.api.balances(id).pipe(finalize(() => {
      if (this.activeGroupId === id && this.balancesRequest === request) this.balancesLoading = false;
      setTimeout(() => this.updateScrollButtons());
    })).subscribe({
      next: balances => { if (this.activeGroupId === id && this.balancesRequest === request) this.balances = balances; },
      error: error => { if (this.activeGroupId === id && this.balancesRequest === request) this.balancesError = this.errorText(error, 'Could not load balances.'); }
    });
  }

  createGroup(): void {
    if (this.groupBusy) return;
    this.groupError = '';
    const name = this.groupName.trim();
    if (!name) { this.groupError = 'Give this group a name.'; return; }
    this.groupCurrency = this.groupCurrency.trim().toUpperCase();
    if (!/^[A-Z]{3}$/.test(this.groupCurrency)) { this.groupError = 'Enter a three-letter currency code (e.g. USD).'; return; }
    this.groupBusy = true;
    this.api.createGroup(name, this.groupCurrency).pipe(finalize(() => { this.groupBusy = false; })).subscribe({
      next: group => {
        this.groupDialogOpen = false;
        this.groupName = '';
        this.groups = [...this.groups, group];
        this.selectGroup(group.id);
        this.showTab('members');
        this.showSuccess('Group created. Add your people to get started.');
      },
      error: error => this.groupError = this.errorText(error, 'Unable to create group.')
    });
  }

  startGroupRename(): void {
    const group = this.activeGroup;
    if (!group) return;
    this.groupNameDraft = group.name;
    this.renamingGroup = true;
  }

  cancelGroupRename(): void {
    this.renamingGroup = false;
    this.groupNameDraft = '';
  }

  commitGroupRename(): void {
    const group = this.activeGroup;
    if (!group || !this.renamingGroup || this.groupRenameBusy) return;
    const name = this.groupNameDraft.trim();
    this.renamingGroup = false;
    if (!name || name === group.name) return;
    this.groupRenameBusy = true;
    this.api.renameGroup(group.id, name).pipe(finalize(() => { this.groupRenameBusy = false; })).subscribe({
      next: updated => {
        this.groups = this.groups.map(item => item.id === updated.id ? updated : item);
        this.showSuccess('Group renamed.');
      },
      error: error => this.showError(this.errorText(error, 'Could not rename the group.'))
    });
  }

  addMember(): void {
    const group = this.activeGroup;
    if (!group || this.memberBusy) return;
    this.memberError = '';
    const name = this.memberNameInput.trim();
    if (!name) { this.memberError = 'Enter a name.'; return; }
    if (group.members.some(member => member.name.toLowerCase() === name.toLowerCase())) {
      this.memberError = 'This name is already in the group.';
      return;
    }
    this.memberBusy = true;
    this.api.addMember(group.id, name).pipe(finalize(() => { this.memberBusy = false; })).subscribe({
      next: updatedGroup => {
        this.groups = this.groups.map(item => item.id === group.id ? updatedGroup : item);
        this.memberNameInput = '';
        this.refreshBalances(group.id);
        this.showSuccess(`${name} joined ${group.name}.`);
      },
      error: error => this.memberError = this.errorText(error, 'Could not add this person.')
    });
  }

  memberAccess(member: Member): MemberAccess { return classifyMember(member, this.receipts); }

  askRemoveMember(member: Member): void {
    const group = this.activeGroup;
    if (!group || this.memberBusy) return;
    const access = this.memberAccess(member);
    if (access === 'locked') return;
    const receiptsOn = relatedReceiptCount(member, this.receipts);
    const message = access === 'free'
      ? `Remove ${member.name} from ${group.name}? They haven't appeared on any receipt yet.`
      : `${member.name} appears on ${receiptsOn === 1 ? 'a receipt' : receiptsOn + ' receipts'}. They'll be removed from the group and won't appear in the final balance — the other people's shares and balances are adjusted as if you'd removed them from every receipt.`;
    this.confirmation.confirm({
      header: 'Remove person?',
      message,
      icon: 'pi pi-exclamation-triangle',
      acceptLabel: 'Remove person',
      rejectLabel: access === 'free' ? 'Cancel' : 'Keep person',
      acceptButtonStyleClass: 'p-button-danger',
      accept: () => this.removeMember(group.id, member.id)
    });
  }

  private removeMember(groupId: string, memberId: string): void {
    this.memberBusy = true;
    this.memberError = '';
    this.api.removeMember(groupId, memberId).pipe(finalize(() => { this.memberBusy = false; })).subscribe({
      next: () => {
        this.groups = this.groups.map(group => group.id === groupId ? {
          ...group, members: group.members.filter(member => member.id !== memberId)
        } : group);
        this.refreshReceipts(groupId);
        this.refreshBalances(groupId);
        this.showSuccess('Person removed.');
      },
      error: error => this.memberError = this.errorText(error, 'Cannot remove this person. They may be linked to a paid receipt.')
    });
  }

  onFilePicked(event: Event): void {
    const input = event.target as HTMLInputElement;
    this.selectedFile = input.files?.[0] ?? null;
    this.uploadError = '';
    if (this.selectedFile && !(['application/pdf'].includes(this.selectedFile.type) || this.selectedFile.type.startsWith('image/'))) {
      this.uploadError = 'Choose an image or PDF, or continue without a file.';
      this.selectedFile = null;
      input.value = '';
    }
  }

  private loadAiStatus(): void {
    this.api.aiStatus().subscribe({
      next: status => {
        this.aiAvailable = status.configured;
        if (!status.configured) this.aiMode = false;
      },
      error: () => { this.aiAvailable = false; }
    });
  }

  setAiMode(on: boolean): void {
    this.aiMode = on;
    localStorage.setItem('receipt-share-ai-mode', on ? 'on' : 'off');
  }

  createReceipt(): void {
    const group = this.activeGroup;
    if (!group || this.uploadBusy) return;
    this.uploadError = '';
    if (!group.members.length) { this.uploadError = 'Add a person to this group before creating a receipt.'; return; }
    if (this.selectedFile && !(['application/pdf'].includes(this.selectedFile.type) || this.selectedFile.type.startsWith('image/'))) {
      this.uploadError = 'Choose an image or PDF, or continue without a file.';
      return;
    }
    this.uploadBusy = true;
    this.api.createReceipt(group.id, this.selectedFile ?? undefined, this.aiMode).pipe(finalize(() => { this.uploadBusy = false; })).subscribe({
      next: receipt => {
        if (this.activeGroupId === group.id) {
          this.receipts = [receipt, ...this.receipts.filter(item => item.id !== receipt.id)];
          this.openReceipt(receipt.id);
        }
        this.uploadDialogOpen = false;
        this.selectedFile = null;
        this.showSuccess('Draft created. Review and assign its items.');
      },
      error: error => this.uploadError = this.errorText(error, 'Could not create receipt. Please try again.')
    });
  }

  onReceiptChanged(receipt: Receipt): void {
    if (this.activeGroupId !== receipt.groupId) return;
    const previous = this.receipts.find(item => item.id === receipt.id);
    this.receipts = this.receipts.map(item => item.id === receipt.id ? receipt : item);
    if (receipt.status === 'CONFIRMED') {
      if (previous?.status === 'DRAFT') {
        this.closeReceipt();
        this.showSuccess('Receipt confirmed. Use the share icon on its row to send everyone the link.');
      }
      this.refreshBalances(receipt.groupId);
    }
  }

  copyShareLink(receipt: Receipt): void {
    if (!receipt.shareToken) return;
    const link = `${window.location.origin}/share/${encodeURIComponent(receipt.shareToken)}`;
    this.copyText(link).then(copied => {
      if (copied) this.showSuccess('Share link copied — anyone with it can view this receipt.');
      else { this.shareLinkValue = link; this.shareLinkDialogOpen = true; }
    });
  }

  copyShareLinkValue(): void {
    if (!this.shareLinkValue) return;
    this.copyText(this.shareLinkValue).then(copied => {
      if (copied) { this.shareLinkDialogOpen = false; this.showSuccess('Share link copied — anyone with it can view this receipt.'); }
    });
  }

  /** navigator.clipboard only exists in secure contexts (HTTPS or localhost), so plain
   * http:// hosts need the legacy selection copy, and a visible link as the last resort. */
  private async copyText(text: string): Promise<boolean> {
    if (window.isSecureContext && navigator.clipboard?.writeText) {
      try { await navigator.clipboard.writeText(text); return true; } catch { /* fall through */ }
    }
    try {
      const area = document.createElement('textarea');
      area.value = text;
      area.setAttribute('readonly', '');
      area.style.position = 'fixed';
      area.style.top = '0';
      area.style.opacity = '0';
      document.body.appendChild(area);
      area.select();
      area.setSelectionRange(0, text.length);
      const copied = document.execCommand('copy');
      area.remove();
      return copied;
    } catch {
      return false;
    }
  }

  onReceiptContextMenu(event: MouseEvent, receipt: Receipt): void {
    event.preventDefault();
    if (receipt.status === 'PAID') return;
    this.contextReceipt = receipt;
    this.receiptMenu.show(event);
  }

  askDeleteReceipt(receipt: Receipt): void {
    const group = this.activeGroup;
    this.confirmation.confirm({
      header: 'Delete receipt?',
      message: `Delete "${receipt.store || 'Untitled receipt'}" from ${group?.name ?? 'this group'}? This removes its items and any file, and cannot be undone.`,
      icon: 'pi pi-trash',
      acceptLabel: 'Delete receipt',
      rejectLabel: 'Cancel',
      acceptButtonStyleClass: 'p-button-danger',
      accept: () => this.deleteReceipt(receipt)
    });
  }

  private deleteReceipt(receipt: Receipt): void {
    this.api.deleteReceipt(receipt.id).subscribe({
      next: () => {
        if (this.activeGroupId === receipt.groupId) {
          this.receipts = this.receipts.filter(item => item.id !== receipt.id);
          if (this.selectedReceiptId === receipt.id) this.closeReceipt();
        }
        this.refreshBalances(receipt.groupId);
        this.showSuccess('Receipt deleted.');
      },
      error: error => this.showError(this.errorText(error, 'Could not delete the receipt.'))
    });
  }

  askMarkPaid(): void {
    const group = this.activeGroup;
    if (!group || this.markPaidBusy || !this.confirmedReceipts.length) return;
    const count = this.confirmedReceipts.length;
    this.confirmation.confirm({
      header: 'Payments done?',
      message: `Mark ${count} ${count === 1 ? 'confirmed receipt' : 'confirmed receipts'} in ${group.name} as paid? Their balances will be cleared.`,
      icon: 'pi pi-check-circle',
      acceptLabel: 'Mark as paid',
      rejectLabel: 'Not yet',
      accept: () => this.markGroupPaid(group.id)
    });
  }

  private markGroupPaid(groupId: string): void {
    this.markPaidBusy = true;
    this.api.markGroupPaid(groupId).pipe(finalize(() => { this.markPaidBusy = false; })).subscribe({
      next: () => {
        this.refreshReceipts(groupId);
        this.refreshBalances(groupId);
        this.showSuccess('Payments done. The confirmed receipts are now paid and settled.');
      },
      error: error => this.showError(this.errorText(error, 'Could not mark payments as done.'))
    });
  }

  displayDate(date: string | null): string {
    if (!date) return 'Date not set';
    const dateOnly = date.slice(0, 10);
    const parsed = new Date(`${dateOnly}T00:00:00`);
    return Number.isNaN(parsed.getTime()) ? dateOnly : new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric', year: 'numeric' }).format(parsed);
  }

  personName(id: string | null | undefined): string { return memberName(this.activeGroup?.members ?? [], id); }

  showSuccess(detail: string): void { this.messages.add({ severity: 'success', summary: 'Done', detail, life: 4200 }); }
  showError(detail: string): void { this.messages.add({ severity: 'error', summary: 'Something went wrong', detail, life: 6500 }); }

  private errorText(error: HttpErrorResponse, fallback: string): string {
    if (error.status === 0) return 'Cannot reach the server. Check your connection and try again.';
    if (error.status === 401 && this.authenticated) return 'Your session expired. Refresh and sign in again.';
    const message = error.error?.message;
    return typeof message === 'string' && message.length < 300 ? message : fallback;
  }
}
