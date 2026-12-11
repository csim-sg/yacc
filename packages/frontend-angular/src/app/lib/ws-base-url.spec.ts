import { afterEach, describe, expect, it, vi } from 'vitest';

import { resolveWebSocketBaseUrl } from './ws-base-url';

describe('resolveWebSocketBaseUrl', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('returns a non-empty configured URL unchanged', () => {
    expect(resolveWebSocketBaseUrl('ws://localhost:8080/ws')).toBe('ws://localhost:8080/ws');
  });

  it('derives wss same-origin when configured is empty and page is https', () => {
    vi.stubGlobal('location', {
      protocol: 'https:',
      host: 'yacc.example.test',
    } as Location);

    expect(resolveWebSocketBaseUrl('')).toBe('wss://yacc.example.test/ws');
  });

  it('derives ws same-origin when configured is empty and page is http', () => {
    vi.stubGlobal('location', {
      protocol: 'http:',
      host: 'localhost:4200',
    } as Location);

    expect(resolveWebSocketBaseUrl('  ')).toBe('ws://localhost:4200/ws');
  });
});