/**
 * Production environment (substituted for `environment.ts` by the
 * `production` build configuration's `fileReplacements`).
 *
 * Same-origin HTTP and WebSocket: `apiBaseUrl` and `wsUrl` empty strings
 * select the page origin at runtime (`resolveWebSocketBaseUrl` → `wss` or
 * `ws` + `/ws`, ADR-026) so Traefik host/TLS need no image rebuild
 * (SHIP-003 / SPEC-004). Set non-empty `wsUrl` here only for exceptional
 * split-origin deployments.
 */
export const environment = {
  apiBaseUrl: '',
  wsUrl: '',
  /** AS issuer base URL; empty = same origin (React `VITE_OIDC_ISSUER` default). */
  oidcIssuer: '',
  /** Registered public SPA client id (React `VITE_OIDC_CLIENT_ID` default). */
  oidcClientId: 'yacc-frontend',
} as const;
