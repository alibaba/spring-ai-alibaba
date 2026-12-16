FROM node:22-bookworm-slim AS build
RUN npm install -g pnpm@11.22.0
WORKDIR /srv
COPY . .
RUN --mount=type=cache,target=/pnpm/store pnpm install --config.fetch-timeout=300000 --store-dir=/pnpm/store --frozen-lockfile && pnpm run build
FROM node:22-bookworm-slim AS runtime
WORKDIR /srv
COPY --from=build --chown=node:node /srv /srv
USER node
CMD ["node","runtime/server/dist/index.js"]
