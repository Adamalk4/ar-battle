# AR Battle server — Render (free) deployment.
# Build context MUST be the project root: backend/src/main.rs embeds the web client
# via include_str!("../../web/index.html"), so web/ has to sit next to backend/
# at compile time. See docs/RENDER-DEPLOY.md.

FROM rust:1-slim-bookworm AS builder
WORKDIR /app

# Dependency layer first so source-only changes reuse the cargo cache.
COPY backend/Cargo.toml backend/Cargo.lock ./backend/
RUN mkdir -p backend/src web \
    && echo 'fn main() {}' > backend/src/main.rs \
    && cd backend && cargo build --release --locked \
    && rm -rf src

# Real sources + web assets (embedded into the binary at compile time).
COPY backend/src ./backend/src
COPY web ./web
RUN cd backend && touch src/main.rs && cargo build --release --locked

FROM debian:bookworm-slim AS runtime
RUN useradd --create-home --uid 10001 arbattle
COPY --from=builder /app/backend/target/release/ar-battle-server /usr/local/bin/ar-battle-server
USER arbattle
# Informational only: Render injects PORT at runtime and the server binds it
# (falling back to ARBATTLE_PORT, then 9001 for local/LAN play).
EXPOSE 9001
CMD ["/usr/local/bin/ar-battle-server"]
