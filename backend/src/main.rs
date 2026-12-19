//! AR Battle — authoritative multiplayer match server.
//!
//! Rust + Axum WebSocket server. It owns match state, validates every shot, enforces
//! cooldowns and the match timer, and pushes authoritative state to connected clients.
//! See `docs/BACKEND.md` for the protocol and deployment notes.
//!
//! Run with:
//! ```text
//! ARBATTLE_PORT=9001 cargo run --release
//! On Render the injected `PORT` env var takes precedence (see docs/RENDER-DEPLOY.md).
//! ```

mod hit;
mod model;
mod state;
mod ws;

use std::net::SocketAddr;

use axum::http::header;
use axum::response::{Html, IntoResponse};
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
        // Web client (iPad Safari / any browser), served by this same process so one
        // port carries the page, the WebSocket and the health probe. Additive only:
        // the Android protocol on /ws is unchanged.
        .route("/", get(web_index))
        .route("/index.html", get(web_index))
        .route("/manifest.webmanifest", get(web_manifest))
        .route("/icon.svg", get(web_icon_svg))
        .route("/apple-touch-icon.png", get(web_icon_png))
        .route("/ws", get(ws::ws_handler))
        .route("/health", get(health))
        .with_state(state);

    // Render injects PORT; local/LAN runs use ARBATTLE_PORT. Default stays 9001 so
    // the Android app's LAN default (ws://<laptop-ip>:9001/ws) keeps working.
    let port: u16 = std::env::var("PORT")
        .ok()
        .and_then(|p| p.parse().ok())
        .or_else(|| {
            std::env::var("ARBATTLE_PORT")
                .ok()
                .and_then(|p| p.parse().ok())
        })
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
/// `GET /` — the single-file web client (see `web/index.html`).
/// `Cache-Control: no-cache` so a stale cached client never runs
/// against a newer server after a deploy (mirrors the Worker).
async fn web_index() -> impl IntoResponse {
    (
        [(header::CACHE_CONTROL, "no-cache")],
        Html(include_str!("../../web/index.html")),
    )
}

/// `GET /manifest.webmanifest` — PWA manifest for Add to Home Screen.
async fn web_manifest() -> impl IntoResponse {
    (
        [(header::CONTENT_TYPE, "application/manifest+json")],
        include_str!("../../web/manifest.webmanifest"),
    )
}

/// `GET /icon.svg` — web client icon.
async fn web_icon_svg() -> impl IntoResponse {
    (
        [(header::CONTENT_TYPE, "image/svg+xml")],
        include_str!("../../web/icon.svg"),
    )
}

/// `GET /apple-touch-icon.png` — iOS home-screen icon.
async fn web_icon_png() -> impl IntoResponse {
    (
        [(header::CONTENT_TYPE, "image/png")],
        include_bytes!("../../web/apple-touch-icon.png").as_slice(),
    )
}
