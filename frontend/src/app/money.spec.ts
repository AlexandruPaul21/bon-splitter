import assert from 'node:assert/strict';
import { test } from 'node:test';
import { allocateRemaining, equalShares, moneyInput, normalizeDecimal, parseMoney, parsePercent, percentInput } from './money';

test('money inputs convert to integer cents without rounding errors', () => {
  assert.equal(parseMoney('0'), 0);
  assert.equal(parseMoney('12.3'), 1230);
  assert.equal(parseMoney('12.34'), 1234);
  assert.equal(parseMoney('0.01'), 1);
  assert.equal(moneyInput(1234), '12.34');
  for (const invalid of ['-2.00', '1.999', '1e3', 'abc', '', '9007199254740992']) {
    assert.equal(parseMoney(invalid), null, `${invalid} must not be accepted`);
  }
});

test('percent inputs convert to basis points within 0–100%', () => {
  assert.equal(parsePercent('0'), 0);
  assert.equal(parsePercent('33.33%'), 3333);
  assert.equal(parsePercent('100.00'), 10000);
  assert.equal(percentInput(3333), '33.33');
  for (const invalid of ['100.01', '-1', '1.234', '50e0', '']) {
    assert.equal(parsePercent(invalid), null, `${invalid} must not be accepted`);
  }
});

test('mobile commas are accepted as decimal separators and normalized to dots', () => {
  assert.equal(parseMoney('12,3'), 1230);
  assert.equal(parseMoney('12,34'), 1234);
  assert.equal(parseMoney('0,01'), 1);
  assert.equal(parseMoney('1,2.3'), null);
  assert.equal(parseMoney('1..2'), null);
  assert.equal(parsePercent('33,33%'), 3333);
  assert.equal(parsePercent('50,5'), 5050);
  assert.equal(parsePercent('1,2,3'), null);
  assert.equal(normalizeDecimal('12,34'), '12.34');
  assert.equal(normalizeDecimal('12.34'), '12.34');
});

test('equal amount splits allocate every cent once', () => {
  assert.deepEqual(equalShares(['a', 'b', 'c'], 100, 'AMOUNT'), [
    { memberId: 'a', value: 34 }, { memberId: 'b', value: 33 }, { memberId: 'c', value: 33 }
  ]);
  assert.deepEqual(equalShares([], 100, 'AMOUNT'), []);
});

test('equal percentage splits allocate all 10000 basis points', () => {
  const shares = equalShares(['a', 'b', 'c'], 999, 'PERCENT');
  assert.deepEqual(shares.map(share => share.value), [3334, 3333, 3333]);
  assert.equal(shares.reduce((sum, share) => sum + share.value, 0), 10000);
});

test('remaining amount flows to the unlocked members', () => {
  assert.deepEqual(allocateRemaining(['a', 'b', 'c'], new Map([['a', 500]]), 1000), [
    { memberId: 'a', value: 500 }, { memberId: 'b', value: 250 }, { memberId: 'c', value: 250 }
  ]);
  assert.deepEqual(allocateRemaining(['a', 'b', 'c'], new Map([['a', 500], ['b', 300]]), 1000), [
    { memberId: 'a', value: 500 }, { memberId: 'b', value: 300 }, { memberId: 'c', value: 200 }
  ]);
});

test('remaining splits stay cent-exact and keep locked values untouched', () => {
  const shares = allocateRemaining(['a', 'b', 'c'], new Map([['a', 333]]), 1000);
  assert.deepEqual(shares.map(share => share.value), [333, 334, 333]);
  assert.equal(shares.reduce((sum, share) => sum + share.value, 0), 1000);
  assert.deepEqual(allocateRemaining(['a', 'b'], new Map([['a', 400], ['b', 600]]), 1000), [
    { memberId: 'a', value: 400 }, { memberId: 'b', value: 600 }
  ]);
  assert.deepEqual(allocateRemaining(['a', 'b'], new Map(), 101), [
    { memberId: 'a', value: 51 }, { memberId: 'b', value: 50 }
  ]);
  assert.deepEqual(allocateRemaining([], new Map([['a', 100]]), 100), []);
});

test('over-allocating drives the unlocked members to zero instead of going negative', () => {
  const shares = allocateRemaining(['a', 'b', 'c'], new Map([['a', 700], ['b', 500]]), 1000);
  assert.deepEqual(shares.map(share => share.value), [700, 500, 0]);
});

test('remaining percent splits allocate all 10000 basis points around the locked ones', () => {
  const shares = allocateRemaining(['a', 'b', 'c'], new Map([['a', 5000]]), 10000);
  assert.deepEqual(shares.map(share => share.value), [5000, 2500, 2500]);
  const thirds = allocateRemaining(['a', 'b', 'c'], new Map([['a', 3334]]), 10000);
  assert.equal(thirds.reduce((sum, share) => sum + share.value, 0), 10000);
});
