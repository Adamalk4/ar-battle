//! AR Battle — authoritative multiplayer match server.
//!
//! Rust + Axum WebSocket server. It owns match state, validates every shot, enforces
//! cooldowns and the match timer, and pushes authoritative state to connected clients.
//! See `docs/BACKEND.md` for the protocol and deployment notes.
//!
//! Run with:
//! ```text
//! ARBATTLE_PORT=9001 cargo run --release
//! ```

mod hit;
mod model;
mod state;
mod ws;

use std::net::SocketAddr;

use axum::routing::get;
use axum::Router;

use crate::model::MatchConfig;
use crate::state::AppState;

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "ar_battle_server=info,tower_http=info".into()),
        )
        .init();

    let config = MatchConfig::default();
    let state = AppState::new(config);

    let app = Router::new()
        .route("/ws", get(ws::ws_handler))
        .route("/health", get(health))
        .with_state(state);

    let port: u16 = std::env::var("ARBATTLE_PORT")
        .ok()
        .and_then(|p| p.parse().ok())
        .unwrap_or(9001);

    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .expect("failed to bind TCP listener");

    tracing::info!(%addr, "AR Battle server listening");
    axum::serve(listener, app).await.expect("server error");
}

/// Liveness probe.
async fn health() -> &'static str {
    "ok"
}