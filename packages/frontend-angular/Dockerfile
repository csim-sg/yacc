# SHIP-003 — Angular static site for Compose/Traefik (SPEC-004 AC-01).
#
# Build context: repository root (npm workspaces).
#   docker build -f packages/frontend-angular/Dockerfile -t yacc-frontend-angular .
#
# Serves hashed assets from dist/ via nginx (non-root, port 8080).

# ---------------------------------------------------------------------------
# Build stage
# ---------------------------------------------------------------------------
FROM node:24-bookworm-slim AS build
WORKDIR /workspace

COPY package.json package-lock.json ./
COPY packages/common/package.json packages/common/
COPY packages/backend/package.json packages/backend/
COPY packages/frontend/package.json packages/frontend/
COPY packages/frontend-angular/package.json packages/frontend-angular/

RUN npm ci --workspace @yacc/frontend-angular --include-workspace-root

COPY packages/frontend-angular packages/frontend-angular

RUN npm run build --workspace @yacc/frontend-angular

# ---------------------------------------------------------------------------
# Runtime stage
# ---------------------------------------------------------------------------
FROM nginxinc/nginx-unprivileged:alpine AS runtime

COPY packages/frontend-angular/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /workspace/packages/frontend-angular/dist/frontend-angular/browser /usr/share/nginx/html

EXPOSE 8080