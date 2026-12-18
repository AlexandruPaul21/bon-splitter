import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { AfterViewInit, Component, EventEmitter, Input, OnChanges, OnDestroy, Output, QueryList, SimpleChanges, ViewChildren, inject } from '@angular/core';
import { FormsModule, NgModel } from '@angular/forms';
import { DomSanitizer, SafeResourceUrl } from '@angular/platform-browser';
import { ButtonModule } from 'primeng/button';
import { DialogModule } from 'primeng/dialog';
import { InputTextModule } from 'primeng/inputtext';
import { ProgressSpinnerModule } from 'primeng/progressspinner';
import { TagModule } from 'primeng/tag';
import { Subscription, finalize, of, switchMap } from 'rxjs';
import { ApiService } from './api.service';
import { DiscountMode, Group, Receipt, ReceiptDiscountMode, ReceiptItem, ReceiptUpdate, ShareMode } from './models';
import { allocateRemaining, equalShares, formatMoney, moneyInput, normalizeDecimal, parseMoney, parsePercent, percentInput } from './money';

interface EditableShare { memberId: string; value: string; locked: boolean }
interface EditableItem { description: string; amount: string; mode: ShareMode; discount: string; discountMode: DiscountMode; shares: EditableShare[] }

@Component({
  selector: 'app-receipt-editor',
  standalone: true,
  imports: [CommonModule, FormsModule, ButtonModule, DialogModule, InputTextModule, ProgressSpinnerModule, TagModule],
  templateUrl: './receipt-editor.component.html',
  styleUrls: ['./receipt-editor.component.css']
})
export class ReceiptEditorComponent implements OnChanges, OnDestroy, AfterViewInit {
  @Input({ required: true }) receipt!: Receipt;
  @Input({ required: true }) group!: Group;
  @Output() receiptChanged = new EventEmitter<Receipt>();
  @Output() close = new EventEmitter<void>();
  @Output() notice = new EventEmitter<{ severity: 'success' | 'error'; detail: string }>();

  private readonly api = inject(ApiService);
  private readonly sanitizer = inject(DomSanitizer);
  store = '';
  date = '';
  payerId = '';
  subtotal = '0.00';
  wholeDiscount = '0.00';
  discountMode: ReceiptDiscountMode = 'MANUAL';
  discountShares: EditableShare[] = [];
  tax = '0.00';
  tip = '0.00';
  total = '0.00';
  items: EditableItem[] = [];
  attempted = false;
  busy = false;
  private pendingConfirm = false;
  error = '';
  previewOpen = false;
  previewLoading = false;
  previewError = '';
  previewUrl: string | null = null;
  previewPdf: SafeResourceUrl | null = null;
  previewType: 'image' | 'pdf' | 'other' = 'other';
  private previewRequest = 0;

  @ViewChildren(NgModel) private models!: QueryList<NgModel>;
  autoSaving = false;
  dirty = false;
  private saveTimer: ReturnType<typeof setTimeout> | null = null;
  private queuedAutoSave = false;
  private pendingConfirmAfterSave = false;
  private lastSelfSavedId: string | null = null;
  private editVersion = 0;
  private modelSubs: Subscription[] = [];
  private static readonly AUTOSAVE_DELAY = 900;

  readonly parseMoney = parseMoney;
  readonly formatMoney = formatMoney;
  readonly moneyInput = moneyInput;

  get isDraft(): boolean { return this.receipt.status === 'DRAFT'; }
  get isReadOnly(): boolean { return this.receipt.status === 'PAID'; }

  get saveHint(): string {
    if (this.busy) return 'Confirming your receipt…';
    if (this.autoSaving) return 'Saving your changes…';
    if (this.dirty) {
      if (!this.isDraft && this.validationErrors.length) return 'Waiting for you to fix the highlighted issues — everything saves itself once it adds up.';
      return 'You have fresh edits — they save themselves in a moment.';
    }
    return this.isDraft ? 'Every change saves itself. Confirm when everything looks right.'
      : 'Every change saves itself and updates the balances.';
  }

  get saveHintIcon(): string {
    if (this.busy || this.autoSaving) return 'pi pi-spin pi-spinner';
    return this.dirty ? 'pi pi-clock' : 'pi pi-cloud-done';
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['receipt'] || changes['group']) {
      if (!this.pendingConfirm && this.receipt.id !== this.lastSelfSavedId) this.hydrate();
      this.closePreview();
    }
  }

  ngAfterViewInit(): void {
    this.wireModels();
    this.models.changes.subscribe(() => this.wireModels());
  }

  ngOnDestroy(): void {
    for (const sub of this.modelSubs) sub.unsubscribe();
    this.modelSubs = [];
    this.cancelAutoSave();
    if (this.dirty && !this.busy && !this.autoSaving && !this.pendingConfirm) this.autoSaveNow();
    this.closePreview();
  }

  private wireModels(): void {
    for (const sub of this.modelSubs) sub.unsubscribe();
    this.modelSubs = this.models.reduce<Subscription[]>((subs, model) => {
      const events = model.valueChanges;
      if (events) subs.push(events.subscribe(() => this.markDirty()));
      return subs;
    }, []);
  }

  markDirty(): void {
    if (this.isReadOnly || this.busy || this.pendingConfirm) return;
    this.editVersion++;
    this.dirty = true;
    this.scheduleAutoSave();
  }

  private scheduleAutoSave(delay = ReceiptEditorComponent.AUTOSAVE_DELAY): void {
    this.cancelAutoSave();
    this.saveTimer = setTimeout(() => this.autoSaveNow(), delay);
  }

  private cancelAutoSave(): void {
    if (this.saveTimer) { clearTimeout(this.saveTimer); this.saveTimer = null; }
  }

  private autoSaveNow(): void {
    this.saveTimer = null;
    if (this.busy || this.isReadOnly || this.pendingConfirm || !this.dirty) return;
    if (this.autoSaving) { this.queuedAutoSave = true; return; }
    if (!this.isDraft && this.validationErrors.length) return;
    if (!this.buildPayload()) return;
    this.persist(false, true);
  }

  private hydrate(): void {
    this.store = this.receipt.store ?? '';
    this.date = this.receipt.date?.slice(0, 10) ?? '';
    this.payerId = this.receipt.payerId ?? '';
    this.subtotal = moneyInput(this.receipt.subtotal);
    this.wholeDiscount = moneyInput(this.receipt.wholeDiscount);
    this.discountMode = this.receipt.discountMode ?? 'MANUAL';
    this.discountShares = (this.receipt.discountShares ?? []).map(share => ({
      memberId: share.memberId, value: moneyInput(share.value), locked: false
    }));
    this.tax = moneyInput(this.receipt.tax);
    this.tip = moneyInput(this.receipt.tip);
    this.total = moneyInput(this.receipt.total);
    this.items = (this.receipt.items ?? []).map(item => ({
      description: item.description,
      amount: moneyInput(item.amount),
      mode: item.mode,
      discount: moneyInput(item.discount),
      discountMode: item.discountMode ?? 'PRICE',
      shares: item.shares.map(share => ({
        memberId: share.memberId,
        value: item.mode === 'PERCENT' ? percentInput(share.value) : moneyInput(share.value),
        locked: false
      }))
    }));
    this.ensureDiscountShares();
    this.attempted = false;
    this.error = '';
  }

  get itemSum(): number {
    return this.items.reduce((sum, item) => {
      const amount = parseMoney(item.amount) ?? 0;
      const discount = parseMoney(item.discount) ?? 0;
      return sum + Math.max(amount - discount, 0);
    }, 0);
  }

  initialPrice(item: EditableItem): string {
    return formatMoney(parseMoney(item.amount) ?? 0, this.group.currency);
  }

  /** The price actually split among the item's people: the actual price when the
   * discount is folded in, the full initial price when the saving is split at the end. */
  splitPrice(item: EditableItem): number {
    const amount = parseMoney(item.amount) ?? 0;
    const discount = parseMoney(item.discount) ?? 0;
    return item.discountMode === 'FINAL' ? amount : Math.max(amount - discount, 0);
  }

  effectivePrice(item: EditableItem): string {
    const amount = parseMoney(item.amount) ?? 0;
    const discount = parseMoney(item.discount) ?? 0;
    return formatMoney(Math.max(amount - discount, 0), this.group.currency);
  }

  get discountSum(): number {
    return this.items.reduce((sum, item) => sum + (parseMoney(item.discount) ?? 0), 0);
  }

  get wholeDiscountCents(): number {
    return parseMoney(this.wholeDiscount) ?? 0;
  }

  get discountShareTotal(): number {
    return this.discountShares.reduce((sum, share) => sum + (parseMoney(share.value) ?? 0), 0);
  }

  get summaryExpected(): number | null {
    const values = [this.subtotal, this.wholeDiscount, this.tax, this.tip].map(parseMoney);
    if (values.some(value => value === null)) return null;
    return values[0]! - values[1]! + values[2]! + values[3]!;
  }

  private validDate(value: string): boolean {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
    const parsed = new Date(`${value}T00:00:00Z`);
    return !Number.isNaN(parsed.getTime()) && parsed.toISOString().slice(0, 10) === value;
  }

  get validationErrors(): string[] {
    const issues: string[] = [];
    if (!this.store.trim()) issues.push('Enter the store or a short receipt name.');
    if (!this.validDate(this.date)) issues.push('Choose a valid receipt date.');
    if (!this.group.members.some(member => member.id === this.payerId)) issues.push('Choose who paid.');
    if (this.items.length === 0) issues.push('Add at least one item.');
    for (const [index, item] of this.items.entries()) {
      const label = `Item ${index + 1}`;
      if (!item.description.trim()) issues.push(`${label} needs a description.`);
      const amount = parseMoney(item.amount);
      if (amount === null || amount <= 0) issues.push(`${label} needs an amount greater than zero.`);
      const discount = parseMoney(item.discount);
      if (discount === null || discount < 0) issues.push(`${label} has an invalid discount.`);
      else if (amount !== null && discount > amount) issues.push(`${label}'s discount cannot exceed its price.`);
      if (item.shares.length === 0) issues.push(`${label} needs at least one participant.`);
      const ids = item.shares.map(share => share.memberId);
      if (new Set(ids).size !== ids.length || ids.some(id => !this.group.members.some(member => member.id === id))) {
        issues.push(`${label} contains an invalid participant.`);
      }
      const base = this.splitPrice(item);
      const values = item.shares.map(share => item.mode === 'PERCENT' ? parsePercent(share.value) : parseMoney(share.value));
      if (values.some(value => value === null) || values.reduce<number>((sum, value) => sum + (value ?? 0), 0) !== (item.mode === 'PERCENT' ? 10000 : base)) {
        issues.push(`${label} shares must add up to ${item.mode === 'PERCENT' ? '100%' : `${formatMoney(base, this.group.currency)}${item.discountMode === 'PRICE' ? ' (the actual price after the discount)' : ''}`}.`);
      }
    }
    const subtotal = parseMoney(this.subtotal);
    const wholeDiscount = parseMoney(this.wholeDiscount);
    const total = parseMoney(this.total);
    if (subtotal === null || wholeDiscount === null || total === null || [this.tax, this.tip].some(value => parseMoney(value) === null)) {
      issues.push('Enter valid non-negative amounts (up to two decimal places) for all totals.');
    } else {
      if (subtotal !== this.itemSum || this.items.some(item => parseMoney(item.amount) === null || parseMoney(item.discount) === null)) {
        issues.push('Subtotal must match the sum of item amounts.');
      }
      if (wholeDiscount > subtotal) {
        issues.push('The whole-receipt discount cannot exceed the subtotal.');
      }
      if (this.summaryExpected === null || this.summaryExpected < 0 || total !== this.summaryExpected) {
        issues.push('Total must equal subtotal minus the whole-receipt discount plus tax and tip.');
      }
      if (wholeDiscount > 0 && this.discountMode === 'MANUAL') {
        const ids = this.discountShares.map(share => share.memberId);
        const sharesValid = ids.length > 0
          && new Set(ids).size === ids.length
          && ids.every(id => this.group.members.some(member => member.id === id))
          && this.discountShares.every(share => (parseMoney(share.value) ?? -1) >= 0);
        if (!sharesValid) issues.push('Enter a valid discount amount for each person.');
        if (this.discountShareTotal !== wholeDiscount) {
          issues.push(`The manual discount split must add up to ${formatMoney(wholeDiscount, this.group.currency)}.`);
        }
      }
    }
    return issues;
  }

  addItem(): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const shares = equalShares(this.group.members.map(member => member.id), 0, 'AMOUNT');
    this.items.push({ description: '', amount: '0.00', mode: 'AMOUNT', discount: '0.00', discountMode: 'PRICE', shares: shares.map(share => ({
      memberId: share.memberId, value: moneyInput(share.value), locked: false
    })) });
  }

  removeItem(index: number): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    this.items.splice(index, 1);
    this.recalculateTotals();
  }

  recalculateTotals(): void {
    if (this.isReadOnly || this.busy) return;
    this.subtotal = moneyInput(this.itemSum);
    this.recalculateTotal();
  }

  recalculateTotal(): void {
    if (this.isReadOnly || this.busy) return;
    this.normalizeMoneyFields();
    const expected = this.summaryExpected;
    if (expected !== null && expected >= 0) this.total = moneyInput(expected);
  }

  private normalizeMoneyFields(): void {
    for (const field of ['subtotal', 'wholeDiscount', 'tax', 'tip', 'total'] as const) {
      if (parseMoney(this[field]) !== null) this[field] = normalizeDecimal(this[field]);
    }
  }

  isIncluded(item: EditableItem, memberId: string): boolean {
    return item.shares.some(share => share.memberId === memberId);
  }

  toggleMember(item: EditableItem, memberId: string): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const included = this.isIncluded(item, memberId);
    item.shares = included ? item.shares.filter(share => share.memberId !== memberId) : [...item.shares, { memberId, value: '0.00', locked: false }];
    this.rebalanceShares(item);
  }

  /** Edits a share by hand: the person becomes fixed and everything left over is
   * redistributed among the people who are still auto-assigned. */
  updateShareValue(item: EditableItem, memberId: string, value: string): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const current = this.share(item, memberId);
    if (!current) return;
    current.value = value;
    if ((item.mode === 'PERCENT' ? parsePercent(value) : parseMoney(value)) === null) return;
    const normalized = normalizeDecimal(value);
    current.value = normalized;
    current.locked = true;
    this.rebalanceShares(item, { memberId, value: normalized });
  }

  /** Returns one person's share to the auto pool so they absorb the remainder again. */
  unlockShare(item: EditableItem, memberId: string): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const current = this.share(item, memberId);
    if (!current?.locked) return;
    current.locked = false;
    this.rebalanceShares(item);
  }

  changeMode(item: EditableItem, mode: ShareMode): void {
    if (this.isReadOnly || this.busy || item.mode === mode) return;
    this.markDirty();
    item.mode = mode;
    this.splitEqually(item);
  }

  /** Resets every share to the auto pool and splits the price equally again. */
  splitEqually(item: EditableItem): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const ids = this.group.members.filter(member => this.isIncluded(item, member.id)).map(member => member.id);
    item.shares = equalShares(ids, this.splitPrice(item), item.mode).map(share => ({
      memberId: share.memberId,
      value: item.mode === 'PERCENT' ? percentInput(share.value) : moneyInput(share.value),
      locked: false
    }));
  }

  setItemDiscountMode(item: EditableItem, mode: DiscountMode): void {
    if (this.isReadOnly || this.busy || item.discountMode === mode) return;
    this.markDirty();
    item.discountMode = mode;
    this.rebalanceShares(item);
  }

  onItemPricingChange(item: EditableItem): void {
    if (parseMoney(item.amount) !== null) item.amount = normalizeDecimal(item.amount);
    if (parseMoney(item.discount) !== null) item.discount = normalizeDecimal(item.discount);
    this.recalculateTotals();
    if (this.isReadOnly || this.busy) return;
    this.rebalanceShares(item);
  }

  /** Keeps fixed shares as typed and distributes what is left of the price among the auto ones.
   * `keep` preserves the raw text of the input being typed so rebalancing never rewrites it. */
  private rebalanceShares(item: EditableItem, keep?: { memberId: string; value: string }): void {
    const ids = this.group.members.filter(member => this.isIncluded(item, member.id)).map(member => member.id);
    const lockedValues = new Map<string, number>();
    for (const share of item.shares) {
      if (!share.locked) continue;
      const value = item.mode === 'PERCENT' ? parsePercent(share.value) : parseMoney(share.value);
      if (value !== null) lockedValues.set(share.memberId, value);
    }
    item.shares = allocateRemaining(ids, lockedValues, item.mode === 'PERCENT' ? 10000 : this.splitPrice(item)).map(share => ({
      memberId: share.memberId,
      locked: lockedValues.has(share.memberId),
      value: share.memberId === keep?.memberId ? keep.value : (item.mode === 'PERCENT' ? percentInput(share.value) : moneyInput(share.value))
    }));
  }

  share(item: EditableItem, memberId: string): EditableShare | undefined {
    return item.shares.find(share => share.memberId === memberId);
  }

  discountShare(memberId: string): EditableShare | undefined {
    return this.discountShares.find(share => share.memberId === memberId);
  }

  discountShareFor(memberId: string): EditableShare {
    return this.discountShare(memberId) ?? (() => {
      const created: EditableShare = { memberId, value: '0.00', locked: false };
      this.discountShares = [...this.discountShares, created];
      return created;
    })();
  }

  /** Same fixed/auto semantics as the item shares, for the whole-receipt discount split. */
  updateDiscountShareValue(memberId: string, value: string): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const current = this.discountShareFor(memberId);
    current.value = value;
    if (parseMoney(value) === null) return;
    const normalized = normalizeDecimal(value);
    current.value = normalized;
    current.locked = true;
    this.rebalanceDiscountShares({ memberId, value: normalized });
  }

  unlockDiscountShare(memberId: string): void {
    if (this.isReadOnly || this.busy) return;
    this.markDirty();
    const current = this.discountShare(memberId);
    if (!current?.locked) return;
    current.locked = false;
    this.rebalanceDiscountShares();
  }

  private rebalanceDiscountShares(keep?: { memberId: string; value: string }): void {
    const lockedValues = new Map<string, number>();
    for (const share of this.discountShares) {
      if (!share.locked) continue;
      const value = parseMoney(share.value);
      if (value !== null) lockedValues.set(share.memberId, value);
    }
    this.discountShares = allocateRemaining(this.group.members.map(member => member.id), lockedValues, this.wholeDiscountCents).map(share => ({
      memberId: share.memberId,
      locked: lockedValues.has(share.memberId),
      value: share.memberId === keep?.memberId ? keep.value : moneyInput(share.value)
    }));
  }

  setDiscountMode(mode: ReceiptDiscountMode): void {
    if (this.isReadOnly || this.busy || this.discountMode === mode) return;
    this.markDirty();
    this.discountMode = mode;
    if (mode === 'MANUAL') this.ensureDiscountShares();
  }

  private ensureDiscountShares(): void {
    const existing = new Map(this.discountShares.map(share => [share.memberId, share]));
    this.discountShares = this.group.members.map(member => ({
      memberId: member.id,
      value: existing.get(member.id)?.value ?? '0.00',
      locked: existing.get(member.id)?.locked ?? false
    }));
  }

  /** Resets every discount share to the auto pool and splits the saving equally again. */
  splitDiscountEqually(): void {
    if (this.isReadOnly || this.busy || this.wholeDiscountCents <= 0) return;
    this.markDirty();
    this.discountShares = equalShares(this.group.members.map(member => member.id), this.wholeDiscountCents, 'AMOUNT').map(share => ({
      memberId: share.memberId, value: moneyInput(share.value), locked: false
    }));
  }

  shareTotal(item: EditableItem): string {
    const values = item.shares.map(share => item.mode === 'PERCENT' ? parsePercent(share.value) : parseMoney(share.value));
    if (values.some(value => value === null)) return 'Invalid';
    const sum = values.reduce<number>((acc, value) => acc + value!, 0);
    return item.mode === 'PERCENT' ? `${percentInput(sum)}%` : formatMoney(sum, this.group.currency);
  }

  save(confirm = false): void {
    if (this.busy || this.isReadOnly) return;
    if (this.autoSaving) { if (confirm) this.pendingConfirmAfterSave = true; return; }
    this.cancelAutoSave();
    this.attempted = confirm || !this.isDraft;
    this.error = '';
    if ((confirm || !this.isDraft) && this.validationErrors.length) return;
    this.persist(confirm, false);
  }

  private buildPayload(): ReceiptUpdate | null {
    // Drafts may be unfinished, but all values included in a PUT must still be valid integers.
    const monetaryInputs = [this.subtotal, this.wholeDiscount, this.tax, this.tip, this.total];
    if (monetaryInputs.some(value => parseMoney(value) === null)
      || this.discountShares.some(share => parseMoney(share.value) === null)
      || this.items.some(item => parseMoney(item.amount) === null || parseMoney(item.discount) === null
        || item.shares.some(share => (item.mode === 'PERCENT' ? parsePercent(share.value) : parseMoney(share.value)) === null))) {
      return null;
    }
    return {
      store: this.store.trim(), date: this.date || null,
      payerId: this.payerId || null,
      subtotal: parseMoney(this.subtotal)!, discount: this.discountSum,
      wholeDiscount: parseMoney(this.wholeDiscount)!, discountMode: this.discountMode,
      discountShares: this.discountShares.map(share => ({ memberId: share.memberId, value: parseMoney(share.value)! })),
      tax: parseMoney(this.tax)!, tip: parseMoney(this.tip)!, total: parseMoney(this.total)!,
      items: this.items.map((item): ReceiptItem => ({
        description: item.description.trim(), amount: parseMoney(item.amount)!, mode: item.mode,
        discount: parseMoney(item.discount) ?? 0, discountMode: item.discountMode ?? 'PRICE',
        shares: item.shares.map(share => ({ memberId: share.memberId,
          value: item.mode === 'PERCENT' ? parsePercent(share.value)! : parseMoney(share.value)! }))
      }))
    };
  }

  private draftGuardMessage(): string | null {
    if (this.date && !this.validDate(this.date)) return 'Choose a valid receipt date, or leave the date blank for now.';
    if (this.payerId && !this.group.members.some(member => member.id === this.payerId)) return 'The selected payer is no longer in this group.';
    if (this.items.some(item => {
      const ids = item.shares.map(share => share.memberId);
      return new Set(ids).size !== ids.length || ids.some(id => !this.group.members.some(member => member.id === id));
    })) return 'One of the assigned people is no longer in this group.';
    return null;
  }

  private persist(confirm: boolean, silent: boolean): void {
    const payload = this.buildPayload();
    if (!payload) { this.error = 'Amounts must be non-negative numbers with at most two decimal places before saving.'; return; }
    const guard = this.draftGuardMessage();
    if (guard) { this.error = guard; return; }
    const version = this.editVersion;
    this.busy = confirm;
    this.autoSaving = !confirm;
    this.pendingConfirm = confirm;
    let saved: Receipt | null = null;
    const operation = this.api.updateReceipt(this.receipt.id, payload).pipe(
      switchMap(receipt => {
        saved = receipt;
        return confirm ? this.api.confirmReceipt(receipt.id) : of(receipt);
      }),
      finalize(() => { this.busy = false; this.autoSaving = false; this.pendingConfirm = false; })
    );
    operation.subscribe({
      next: receipt => {
        if (version === this.editVersion) this.dirty = false;
        this.lastSelfSavedId = receipt.id;
        this.receiptChanged.emit(receipt);
        if (!silent) this.notice.emit({ severity: 'success', detail: 'Receipt confirmed and included in balances.' });
        this.afterSave();
      },
      error: (error: HttpErrorResponse) => {
        if (saved) { this.lastSelfSavedId = saved.id; this.receiptChanged.emit(saved); }
        const message = error.error?.message;
        this.error = typeof message === 'string' && message.length < 300
          ? message : (confirm && saved ? 'Draft saved, but confirmation failed. Please review and retry.' : 'Could not save this receipt. Please try again.');
        this.afterSave();
      }
    });
  }

  private afterSave(): void {
    if (this.queuedAutoSave) { this.queuedAutoSave = false; this.scheduleAutoSave(0); }
    if (this.pendingConfirmAfterSave) { this.pendingConfirmAfterSave = false; this.save(true); }
  }

  openPreview(): void {
    if (!this.receipt.fileName || this.previewLoading) return;
    this.closePreview();
    const request = ++this.previewRequest;
    this.previewOpen = true;
    this.previewLoading = true;
    this.api.receiptFile(this.receipt.id).pipe(finalize(() => { if (this.previewRequest === request) this.previewLoading = false; })).subscribe({
      next: blob => {
        if (this.previewRequest !== request || !this.previewOpen) return;
        const extension = this.receipt.fileName?.split('.').pop()?.toLowerCase();
        const pdf = blob.type === 'application/pdf' || extension === 'pdf';
        const image = blob.type.startsWith('image/') || ['jpg', 'jpeg', 'png', 'gif', 'webp', 'heic', 'heif'].includes(extension ?? '');
        const typedBlob = (blob.type && blob.type !== 'application/octet-stream') ? blob : new Blob([blob], { type: pdf ? 'application/pdf' : this.imageType(extension) });
        this.previewUrl = URL.createObjectURL(typedBlob);
        this.previewType = pdf ? 'pdf' : image ? 'image' : 'other';
        if (this.previewType === 'pdf') this.previewPdf = this.sanitizer.bypassSecurityTrustResourceUrl(this.previewUrl);
      },
      error: (error: HttpErrorResponse) => {
        if (this.previewRequest === request && this.previewOpen) {
          const message = error.error?.message;
          this.previewError = typeof message === 'string' && message.length < 300 ? message : 'Could not load the private receipt file.';
        }
      }
    });
  }

  private imageType(extension: string | undefined): string {
    const types: Record<string, string> = { jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', heic: 'image/heic', heif: 'image/heif' };
    return types[extension ?? ''] ?? 'application/octet-stream';
  }

  closePreview(): void {
    ++this.previewRequest;
    this.previewOpen = false;
    this.previewLoading = false;
    if (this.previewUrl) URL.revokeObjectURL(this.previewUrl);
    this.previewUrl = null;
    this.previewPdf = null;
    this.previewError = '';
  }
}
