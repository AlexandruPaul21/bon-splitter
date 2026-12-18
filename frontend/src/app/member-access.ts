import { Member, Receipt } from './models';

/** How removing a group member behaves, derived purely from the receipts:
 * - free: they appear on no receipt, so they are deleted right away.
 * - rebalance: they only appear on draft/confirmed receipts, so they are removed and the
 *   remaining shares and balances adapt as if you unchecked their box everywhere.
 * - locked: they appear on a paid receipt, so they cannot be removed. */
export type MemberAccess = 'free' | 'rebalance' | 'locked';

/** A person is "on" a receipt when they paid it, share one of its items, or take part in the
 * whole-receipt manual discount split. */
export function memberAppearsOn(member: Member, receipt: Receipt): boolean {
  return receipt.payerId === member.id
    || receipt.items.some(item => item.shares.some(share => share.memberId === member.id))
    || receipt.discountShares.some(share => share.memberId === member.id);
}

export function relatedReceiptCount(member: Member, receipts: Receipt[]): number {
  return receipts.reduce((count, receipt) => count + (memberAppearsOn(member, receipt) ? 1 : 0), 0);
}

export function classifyMember(member: Member, receipts: Receipt[]): MemberAccess {
  const related = receipts.filter(receipt => memberAppearsOn(member, receipt));
  if (related.length === 0) return 'free';
  if (related.some(receipt => receipt.status === 'PAID')) return 'locked';
  return 'rebalance';
}
