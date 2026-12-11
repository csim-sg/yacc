import { WS_ENDPOINT_PATH } from '../contracts/ws/connection';

/**
 * Resolve the raw-WebSocket upgrade base URL (includes `/ws`, no query).
 *
 * An empty `configured` value selects same-origin `ws`/`wss` from
 * `window.location`, so Compose/Traefik host and TLS need no image rebuild
 * (SHIP-003 / SPEC-004 AC-06). Non-empty values are used verbatim (local dev
 * default in `environment.ts`).
 */
export function resolveWebSocketBaseUrl(configured: string): string {
  const trimmed = configured.trim();
  if (trimmed.length > 0) {
    return trimmed;
  }

  const loc = globalThis.location;
  if (!loc?.host) {
    throw new Error(
      'environment.wsUrl is empty and window.location is unavailable — cannot open WebSocket',
    );
  }

  const wsProtocol = loc.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${wsProtocol}//${loc.host}${WS_ENDPOINT_PATH}`;
}