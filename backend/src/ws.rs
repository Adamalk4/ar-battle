//! WebSocket transport layer.
//!
//! Thin on purpose: it owns the socket, splits it into a send/receive half, and routes
//! inbound JSON to [`AppState`]. All game rules live in `state.rs`, so this file never
//! decides damage, score or match outcome.
//!
//! `create_room` and `join_room` are handled here (not in `AppState::handle`) because they
//! need the connection's send channel, which only exists at this layer.

use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::response::Response;
use futures::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::mpsc;

use crate::state::{AppState, ConnContext};

/// `GET /ws` — upgrades the connection and runs the match session.
pub async fn ws_handler(ws: WebSocketUpgrade, State(state): State<AppState>) -> Response {
    ws.on_upgrade(move |socket| handle_socket(socket, state))
}

async fn handle_socket(socket: WebSocket, state: AppState) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = mpsc::unbounded_channel::<String>();

    // Pump everything the room pushes for this player onto the socket.
    let forward = tokio::spawn(async move {
        while let Some(text) = rx.recv().await {
            if sink.send(Message::Text(text.into())).await.is_err() {
                break;
            }
        }
    });

    let mut ctx = ConnContext::default();

    while let Some(Ok(message)) = stream.next().await {
        match message {
            Message::Text(text) => {
                if text.len() > 16_384 {
                    let _ = tx.send(
                        json!({
                            "type": "error",
                            "code": "message_too_large",
                            "message": "Message exceeds the 16 KB limit.",
                        })
                        .to_string(),
                    );
                    continue;
                }
                let value: Value = match serde_json::from_str(&text) {
                    Ok(v) => v,
                    Err(err) => {
                        tracing::debug!(%err, "malformed frame");
                        let _ = tx.send(
                            json!({
                                "type": "error",
                                "code": "bad_message",
                                "message": "Malformed JSON message.",
                            })
                            .to_string(),
                        );
                        continue;
                    }
                };

                let msg_type = value.get("type").and_then(Value::as_str).unwrap_or("");

                // One socket, one room: a second create/join would orphan
                // the first room's slot (leaked room, stranded opponent).
                if (msg_type == "create_room" || msg_type == "join_room")
                    && ctx.room_code.is_some()
                {
                    let _ = tx.send(
                        json!({
                            "type": "error",
                            "code": "already_in_room",
                            "message": "Leave the current room before creating or joining another.",
                        })
                        .to_string(),
                    );
                    continue;
                }

                match msg_type {
                    "create_room" => {
                        let name = value
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("Player")
                            .to_string();
                        // "vs" for Mode VS; anything else (or absent) is FFA.
                        let mode = value
                            .get("mode")
                            .and_then(Value::as_str)
                            .unwrap_or("ffa")
                            .to_string();
                        state.create_room(&mut ctx, name, mode, tx.clone()).await;
                    }

                    "join_room" => {
                        let code = value
                            .get("room")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .trim()
                            .to_uppercase();
                        let name = value
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("Player")
                            .to_string();

                        // Code-guessing cap: 10 failed joins/minute/socket.
                        if ctx.join_fail_window_start.elapsed() > std::time::Duration::from_secs(60) {
                            ctx.join_fail_count = 0;
                            ctx.join_fail_window_start = std::time::Instant::now();
                        }
                        if ctx.join_fail_count >= 10 {
                            let _ = tx.send(
                                json!({
                                    "type": "error",
                                    "code": "rate_limited",
                                    "message": "Too many failed join attempts; wait a minute and retry.",
                                })
                                .to_string(),
                            );
                        } else if code.is_empty() {
                            let _ = tx.send(
                                json!({
                                    "type": "error",
                                    "code": "bad_request",
                                    "message": "missing room code",
                                })
                                .to_string(),
                            );
                        } else {
                            match state.join_room(&mut ctx, code, name, tx.clone()).await {
                                None => ctx.join_fail_count = 0,
                                Some("room_not_found") => ctx.join_fail_count += 1,
                                Some(_) => {}
                            }
                        }
                    }

                    _ => state.handle(&mut ctx, value).await,
                }
            }

            Message::Close(_) => break,
            // Binary frames and keep-alives are not part of the protocol.
            Message::Binary(_) | Message::Ping(_) | Message::Pong(_) => {}
        }
    }

    // Socket closed: free the slot and end any live match fairly.
    state.leave_room(&mut ctx).await;
    forward.abort();
}