import assert from 'node:assert/strict';
import { test } from 'node:test';
import { classifyMember, memberAppearsOn, relatedReceiptCount } from './member-access';
import { Member, Receipt, ReceiptItem } from './models';

const alice: Member = { id: 'a', name: 'Alice' };
const bob: Member = { id: 'b', name: 'Bob' };

const s = (memberId: string, value: number) => ({ memberId, value });

function item(shares: { memberId: string; value: number }[]): ReceiptItem {
  return { description: 'Item', amount: 1000, mode: 'AMOUNT', discount: 0, discountMode: 'PRICE', shares };
}

function receipt(overrides: Partial<Receipt>): Receipt {
  return {
    id: 'r1', groupId: 'g1', status: 'CONFIRMED', store: 'Store', date: '2026-01-01',
    subtotal: 1000, discount: 0, wholeDiscount: 0, discountMode: 'MANUAL', discountShares: [],
    tax: 0, tip: 0, total: 1000, payerId: null, items: [], extractionNote: null, fileName: null, shareToken: null,
    ...overrides
  };
}

test('a member on no receipts is free to delete', () => {
  const receipts = [receipt({ items: [item([s('a', 500), s('b', 500)])] })];
  assert.equal(classifyMember({ id: 'c', name: 'Carol' }, receipts), 'free');
  assert.equal(memberAppearsOn({ id: 'c', name: 'Carol' }, receipts[0]), false);
  assert.equal(relatedReceiptCount({ id: 'c', name: 'Carol' }, receipts), 0);
});

test('being the payer counts as appearing on the receipt', () => {
  const paid = receipt({ payerId: 'b', items: [item([s('a', 1000)])] });
  assert.equal(memberAppearsOn(bob, paid), true);
  assert.equal(classifyMember(bob, [paid]), 'rebalance');
});

test('the whole-receipt discount split counts as appearing on the receipt', () => {
  const withDiscount = receipt({ wholeDiscount: 300, discountMode: 'MANUAL', discountShares: [s('b', 300)] });
  assert.equal(memberAppearsOn(bob, withDiscount), true);
  assert.equal(classifyMember(bob, [withDiscount]), 'rebalance');
});

test('only draft or confirmed receipts allow a rebalance delete', () => {
  const receipts = [
    receipt({ id: 'd', status: 'DRAFT', items: [item([s('b', 1000)])] }),
    receipt({ id: 'c', status: 'CONFIRMED', items: [item([s('a', 500), s('b', 500)])] })
  ];
  assert.equal(classifyMember(bob, receipts), 'rebalance');
  assert.equal(relatedReceiptCount(bob, receipts), 2);
});

test('appearing on any paid receipt locks the member', () => {
  const confirmedOnly = [
    receipt({ id: 'c', status: 'CONFIRMED', items: [item([s('b', 1000)])] }),
    receipt({ id: 'p', status: 'PAID', payerId: 'a', items: [item([s('a', 1000)])] })
  ];
  assert.equal(classifyMember(bob, confirmedOnly), 'rebalance', 'an unrelated paid receipt where they do not appear does not lock them');
  const bobOnPaid = confirmedOnly.concat([receipt({ id: 'p2', status: 'PAID', items: [item([s('b', 1000)])] })]);
  assert.equal(classifyMember(bob, bobOnPaid), 'locked');
});
