import assert from 'node:assert/strict';
import { test } from 'node:test';
import { readStoredPreference, resolveTheme } from './theme-preference';

test('system preference follows the OS setting', () => {
  assert.equal(resolveTheme('system', true), 'dark');
  assert.equal(resolveTheme('system', false), 'light');
});

test('explicit preferences win over the OS', () => {
  assert.equal(resolveTheme('dark', false), 'dark');
  assert.equal(resolveTheme('light', true), 'light');
});

test('stored values outside the allowed set fall back to system', () => {
  assert.equal(readStoredPreference('light'), 'light');
  assert.equal(readStoredPreference('dark'), 'dark');
  assert.equal(readStoredPreference('system'), 'system');
  assert.equal(readStoredPreference(null), 'system');
  assert.equal(readStoredPreference(undefined), 'system');
  assert.equal(readStoredPreference('blue'), 'system');
  assert.equal(readStoredPreference(''), 'system');
});
