export interface AuthState {
  authenticated: boolean;
  setupRequired: boolean;
}

export interface Member {
  id: string;
  name: string;
}

export interface Group {
  id: string;
  name: string;
  currency: string;
  members: Member[];
}

export type ShareMode = 'AMOUNT' | 'PERCENT';
export type DiscountMode = 'PRICE' | 'FINAL';
/** How a discount that applies to the whole receipt is split among people. */
export type ReceiptDiscountMode = 'MANUAL' | 'PRODUCTS';

export interface Share {
  memberId: string;
  /** Cents for AMOUNT, basis points for PERCENT. */
  value: number;
}

export interface ReceiptItem {
  description: string;
  /** Initial (printed) price, always visible; shares add up to the price actually split:
   * amount minus discount, unless the discount is split at the end (then the full amount). */
  amount: number;
  mode: ShareMode;
  shares: Share[];
  /** Marked savings on this item, in cents; never above amount. The actual price is amount minus discount. */
  discount: number;
  /** PRICE folds the saving into the actual price for this item's people; FINAL charges the full initial price and splits the saving equally among everyone on the receipt. */
  discountMode: DiscountMode;
}

export interface Receipt {
  id: string;
  groupId: string;
  status: 'DRAFT' | 'CONFIRMED' | 'PAID';
  store: string;
  date: string | null;
  subtotal: number;
  discount: number;
  /** Saving that applies to the whole receipt (e.g. a Kaufland Card XTRA promo), not one product. */
  wholeDiscount: number;
  /** MANUAL uses discountShares; PRODUCTS prorates the saving across the items. */
  discountMode: ReceiptDiscountMode;
  discountShares: Share[];
  tax: number;
  tip: number;
  total: number;
  payerId: string | null;
  items: ReceiptItem[];
  extractionNote: string | null;
  fileName: string | null;
  /** Public link token, present only once the receipt is confirmed; null while it is a draft. */
  shareToken: string | null;
}

export type ReceiptUpdate = Pick<Receipt,
  'store' | 'date' | 'subtotal' | 'discount' | 'wholeDiscount' | 'discountMode' | 'discountShares'
  | 'tax' | 'tip' | 'total' | 'payerId' | 'items'>;

export interface MemberBalance {
  memberId: string;
  name: string;
  paid: number;
  owed: number;
  balance: number;
}

export interface Settlement {
  fromId: string;
  toId: string;
  amount: number;
}

export interface Balances {
  members: MemberBalance[];
  settlements: Settlement[];
}

export interface SharedItemParticipant {
  name: string;
  /** Money this person pays for the item, in cents. */
  amount: number;
  /** Their raw share in basis points, only when the item is split by PERCENT. */
  shareBp?: number | null;
}

export interface SharedItem {
  description: string;
  amount: number;
  discount: number;
  discountMode: DiscountMode;
  mode: ShareMode;
  participants: SharedItemParticipant[];
}

export interface SharedParticipantItem {
  description: string;
  /** What this person pays for this item, in cents. */
  amount: number;
  /** The item's price being split (the actual price once its discount is folded in). */
  total: number;
  /** amount over total, in basis points. */
  percentBp: number;
}

export interface SharedParticipant {
  name: string;
  /** What this person owes for the whole receipt, in cents. */
  amount: number;
  /** Their share of the receipt total, in basis points. */
  percentBp: number;
  items: SharedParticipantItem[];
  isPayer: boolean;
}

export interface SharedReceipt {
  groupName: string;
  currency: string;
  store: string;
  date: string | null;
  status: 'CONFIRMED' | 'PAID';
  subtotal: number;
  wholeDiscount: number;
  tax: number;
  tip: number;
  total: number;
  payerName: string | null;
  hasFile: boolean;
  items: SharedItem[];
  participants: SharedParticipant[];
}
